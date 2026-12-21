package org.alex_melan.strata.paper.v26_1_2;

import ca.spottedleaf.moonrise.patches.chunk_system.io.MoonriseRegionFileIO;
import ca.spottedleaf.moonrise.patches.chunk_system.io.MoonriseRegionFileIO.RegionFileType;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.file.Path;
import java.util.Map;
import java.util.Objects;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.storage.RegionFileStorage;
import net.minecraft.world.level.chunk.storage.RegionFileVersion;
import org.alex_melan.strata.format.StorageType;
import org.alex_melan.strata.plugin.PaperAdapter;
import org.alex_melan.strata.plugin.StrataBackend;
import org.alex_melan.strata.plugin.WorldBackend;
import org.bukkit.World;
import org.bukkit.craftbukkit.CraftWorld;

/**
 * Strata for Paper 26.1.2, mode A (no JVM flag): in each of a world's three region storages (chunks, entities, poi:
 * {@code MoonriseRegionFileIO.getControllerFor(level, type).getCache()}) the region cache is replaced, through
 * reflection, by a {@link StrataRegionCache}, whose region files ({@link StrataRegionFile}) delegate all I/O to
 * Strata's {@code RegionBridge}. Paper's own code paths (Moonrise's chunk I/O and the legacy ones) stay as they are.
 *
 * <p>The private members this needs are resolved once, when the adapter is created (so a Paper build without them
 * fails at startup, naming the member); see {@link StrataRegionFileVersion} for {@code RegionFileVersion}'s.
 */
public final class Adapter implements PaperAdapter {

    private static final String STORAGE = "net.minecraft.world.level.chunk.storage.RegionFileStorage";

    private final Field regionCache;
    private final Field folder;
    private final Field sync;

    /**
     * Resolves {@code RegionFileStorage.regionCache} (public final), {@code folder} and {@code sync} (private), and
     * {@code RegionFileVersion}'s private members.
     *
     * @throws IllegalStateException naming the member this Paper build does not have as expected
     */
    public Adapter() {
        this.regionCache = field("regionCache", Long2ObjectLinkedOpenHashMap.class);
        if (!Modifier.isFinal(regionCache.getModifiers())) {
            throw new IllegalStateException(STORAGE + ".regionCache is expected to be final in Paper 26.1.2; this is"
                    + " another build: update Strata");
        }
        this.folder = field("folder", Path.class);
        this.sync = field("sync", boolean.class);
        StrataRegionFileVersion.resolve();
    }

    private static Field field(String name, Class<?> type) {
        Field f;
        try {
            f = RegionFileStorage.class.getDeclaredField(name);
        } catch (NoSuchFieldException e) {
            throw new IllegalStateException("This Paper build has no field " + STORAGE + "." + name + ", which the"
                    + " Strata adapter for Paper 26.1.2 needs; update Strata", e);
        }
        if (f.getType() != type || Modifier.isStatic(f.getModifiers())) {
            throw new IllegalStateException("Field " + STORAGE + "." + name + " is " + f + ", expected an instance"
                    + " field of type " + type.getName() + "; update Strata");
        }
        try {
            f.setAccessible(true);
        } catch (RuntimeException e) { // InaccessibleObjectException, SecurityException
            throw new IllegalStateException("Cannot access field " + STORAGE + "." + name + ": " + e, e);
        }
        return f;
    }

    @Override
    public void install(World world, StrataBackend backend) throws Exception {
        if (!(world instanceof CraftWorld craftWorld)) {
            throw new IllegalStateException("World '" + world.getName() + "' is a " + world.getClass().getName()
                    + ", not a CraftWorld");
        }
        ServerLevel level = craftWorld.getHandle();
        WorldBackend worldBackend = backend.world(world);
        Map<StorageType, RegionFileStorage> storages = Map.of(
                StorageType.CHUNK, storage(world, level, RegionFileType.CHUNK_DATA),
                StorageType.POI, storage(world, level, RegionFileType.POI_DATA),
                StorageType.ENTITIES, storage(world, level, RegionFileType.ENTITY_DATA));
        // Check all three first, so that a refusal leaves the world untouched
        for (RegionFileStorage storage : storages.values()) {
            synchronized (storage) {
                checkUnused(storage);
            }
        }
        for (StorageType type : StorageType.values()) {
            install(Objects.requireNonNull(storages.get(type)), type, worldBackend);
        }
    }

    private static RegionFileStorage storage(World world, ServerLevel level, RegionFileType type) {
        RegionFileStorage storage = MoonriseRegionFileIO.getControllerFor(level, type).getCache();
        if (storage == null) {
            throw new IllegalStateException("World '" + world.getName() + "' has no " + type + " region storage yet");
        }
        return storage;
    }

    /**
     * Installs Strata into one region storage: checks that Paper has not used it yet, reads its folder and
     * {@code sync-chunk-writes}, and replaces its region cache with a {@link StrataRegionCache}, under the storage's
     * monitor. The world's region files must be stored in a folder named after {@code type}.
     *
     * @throws IllegalStateException if the storage was already used, Strata is already installed in it, its folder does
     *     not belong to {@code type}, or the JVM refuses to replace the final field (then mode B is needed)
     */
    void install(RegionFileStorage storage, StorageType type, WorldBackend world) {
        synchronized (storage) {
            Path dir = checkUnused(storage);
            Path name = dir.getFileName();
            if (name == null || !name.toString().equals(type.dirName())) {
                throw new IllegalStateException("Region storage " + dir + " is not a '" + type.dirName() + "' folder,"
                        + " but Paper gave it for " + type + " data; Strata does not know how this Paper build stores"
                        + " its worlds: update Strata");
            }
            boolean syncWrites = getBoolean(sync, storage);
            RegionFileVersion version = StrataRegionFileVersion.create(world.encoder(type));
            StrataRegionCache cache = new StrataRegionCache(storage, storage.info(), dir, syncWrites, version, world,
                    type);
            try {
                regionCache.set(storage, cache);
            } catch (IllegalAccessException | RuntimeException e) {
                throw new IllegalStateException("This JVM refuses to replace the final field " + STORAGE
                        + ".regionCache (" + e + "). Strata's mode A cannot run here; it needs mode B (the Strata"
                        + " javaagent)", e);
            }
            if (get(regionCache, storage) != cache) {
                throw new IllegalStateException("Replacing " + STORAGE + ".regionCache had no effect; Strata's mode A"
                        + " cannot run on this JVM, it needs mode B (the Strata javaagent)");
            }
        }
    }

    /** The storage's folder, after checking that Paper has not opened a region of it and Strata is not installed. */
    private Path checkUnused(RegionFileStorage storage) {
        Path dir = (Path) Objects.requireNonNull(get(folder, storage), "RegionFileStorage.folder");
        Object cache = get(regionCache, storage);
        if (cache instanceof StrataRegionCache) {
            throw new IllegalStateException("Strata is already installed in region storage " + dir);
        }
        if (!((Long2ObjectLinkedOpenHashMap<?>) Objects.requireNonNull(cache, "RegionFileStorage.regionCache"))
                .isEmpty()) {
            throw new IllegalStateException("region storage already in use: " + dir);
        }
        return dir;
    }

    private static Object get(Field field, Object target) {
        try {
            return field.get(target);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException("Cannot read field " + STORAGE + "." + field.getName() + ": " + e, e);
        }
    }

    private static boolean getBoolean(Field field, Object target) {
        try {
            return field.getBoolean(target);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException("Cannot read field " + STORAGE + "." + field.getName() + ": " + e, e);
        }
    }
}
