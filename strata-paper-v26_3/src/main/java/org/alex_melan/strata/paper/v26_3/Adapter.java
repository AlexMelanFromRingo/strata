package org.alex_melan.strata.paper.v26_3;

import ca.spottedleaf.moonrise.patches.chunk_system.io.MoonriseRegionFileIO;
import ca.spottedleaf.moonrise.patches.chunk_system.io.MoonriseRegionFileIO.RegionFileType;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.storage.RegionFile;
import net.minecraft.world.level.chunk.storage.RegionFileStorage;
import net.minecraft.world.level.chunk.storage.RegionFileVersion;
import net.minecraft.world.level.chunk.storage.RegionStorageInfo;
import org.alex_melan.strata.format.StorageType;
import org.alex_melan.strata.plugin.AgentMode;
import org.alex_melan.strata.plugin.PaperAdapter;
import org.alex_melan.strata.plugin.StrataBackend;
import org.alex_melan.strata.plugin.WorldBackend;
import org.bukkit.World;
import org.bukkit.craftbukkit.CraftWorld;
import org.jspecify.annotations.Nullable;

/**
 * Strata for Paper 26.3: in each of a world's three region storages (chunks, entities, poi:
 * {@code MoonriseRegionFileIO.getControllerFor(level, type).getCache()}) the region cache is replaced, through
 * reflection, by a {@link StrataRegionCache}, whose region files ({@link StrataRegionFile}) delegate all I/O to
 * Strata's {@code RegionBridge}. Paper's own code paths (Moonrise's chunk I/O and the legacy ones) stay as they are.
 *
 * <p>The field is final. In mode A the reflection overrides that, which a JVM may warn about or refuse (JEP 500); in
 * mode B the Strata agent has taken {@code final} off it while Paper's class was loaded ({@link AgentMode}).
 *
 * <p>The private members this needs are resolved once, when the adapter is created (so a Paper build without them
 * fails at startup, naming the member); see {@link StrataRegionFileVersion} for {@code RegionFileVersion}'s.
 *
 * <p>A world's storages are installed all together or not at all: every check runs for every storage before any of
 * them is changed, while holding all their monitors (Paper opens region files only under a storage's monitor), and a
 * failure in between is undone ({@link PaperAdapter.PartialInstallException} if even that fails).
 */
public final class Adapter implements PaperAdapter {

    private static final String STORAGE = "net.minecraft.world.level.chunk.storage.RegionFileStorage";
    private static final String CACHE_TYPE = "Long2ObjectLinkedOpenHashMap<Optional<RegionFile>>";

    /** Writes a field of a region storage; replaced by tests to make a write fail. */
    static class FieldWriter {
        void set(Field field, Object target, Object value) throws IllegalAccessException {
            field.set(target, value);
        }
    }

    private final FieldWriter writer;
    private final Field regionCache;
    private final Field folder;
    private final Field sync;

    /**
     * Resolves {@code RegionFileStorage.regionCache} (private final, a {@code Long2ObjectLinkedOpenHashMap} of
     * {@code Optional<RegionFile>}), {@code folder} and {@code sync} (private), and {@code RegionFileVersion}'s private
     * members.
     *
     * @throws IllegalStateException naming the member this Paper build does not have as expected
     */
    public Adapter() {
        this(new FieldWriter());
    }

    Adapter(FieldWriter writer) {
        this.writer = writer;
        this.regionCache = field("regionCache", Long2ObjectLinkedOpenHashMap.class);
        if (!Modifier.isFinal(regionCache.getModifiers()) && !AgentMode.regionCacheIsReplaceable()) {
            throw new IllegalStateException(STORAGE + ".regionCache is expected to be final in Paper 26.3; this is"
                    + " another build: update Strata");
        }
        Type declared = regionCache.getGenericType();
        if (!holdsOptionalRegionFiles(declared)) {
            throw new IllegalStateException(STORAGE + ".regionCache is declared as " + declared.getTypeName()
                    + ", but the Strata adapter for Paper 26.3 needs a " + CACHE_TYPE + "; this is another build:"
                    + " update Strata");
        }
        this.folder = field("folder", Path.class);
        this.sync = field("sync", boolean.class);
        StrataRegionFileVersion.resolve();
    }

    /** Whether {@code type} is {@code Long2ObjectLinkedOpenHashMap<Optional<RegionFile>>}. */
    private static boolean holdsOptionalRegionFiles(Type type) {
        if (!(type instanceof ParameterizedType map) || map.getRawType() != Long2ObjectLinkedOpenHashMap.class
                || map.getActualTypeArguments().length != 1) {
            return false;
        }
        return map.getActualTypeArguments()[0] instanceof ParameterizedType value
                && value.getRawType() == Optional.class
                && value.getActualTypeArguments().length == 1
                && value.getActualTypeArguments()[0] == RegionFile.class;
    }

    private static Field field(String name, Class<?> type) {
        Field f;
        try {
            f = RegionFileStorage.class.getDeclaredField(name);
        } catch (NoSuchFieldException e) {
            throw new IllegalStateException("This Paper build has no field " + STORAGE + "." + name + ", which the"
                    + " Strata adapter for Paper 26.3 needs; update Strata", e);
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
        Map<StorageType, RegionFileStorage> storages = new EnumMap<>(StorageType.class);
        storages.put(StorageType.CHUNK, storage(world, level, RegionFileType.CHUNK_DATA));
        storages.put(StorageType.ENTITIES, storage(world, level, RegionFileType.ENTITY_DATA));
        storages.put(StorageType.POI, storage(world, level, RegionFileType.POI_DATA));
        install(storages, worldBackend);
    }

    private static RegionFileStorage storage(World world, ServerLevel level, RegionFileType type) {
        RegionFileStorage storage = MoonriseRegionFileIO.getControllerFor(level, type).getCache();
        if (storage == null) {
            throw new IllegalStateException("World '" + world.getName() + "' has no " + type + " region storage yet");
        }
        return storage;
    }

    /** Installs Strata into one region storage; see {@link #install(Map, WorldBackend)}. */
    void install(RegionFileStorage storage, StorageType type, WorldBackend world) {
        install(Map.of(type, storage), world);
    }

    /**
     * Installs Strata into region storages, all of them or none: under all their monitors, checks every one (Paper has
     * not opened a region of it, Strata is not installed in it, its region cache is Paper's own, its folder is named
     * after its type), reads its folder and {@code sync-chunk-writes} and prepares its {@link StrataRegionCache}; only
     * then replaces their region caches. If a replacement fails, whatever the failure, those already made are undone.
     *
     * @throws IllegalStateException if a check fails (nothing is changed), or the JVM refuses to replace the final field
     *     (then mode B is needed)
     * @throws PartialInstallException if undoing fails: some of the storages are Strata's, some are not
     */
    void install(Map<StorageType, RegionFileStorage> storages, WorldBackend world) {
        Objects.requireNonNull(world, "world");
        Map<StorageType, RegionFileStorage> ordered = new EnumMap<>(StorageType.class); // a fixed order: CHUNK, ...
        ordered.putAll(storages);
        List<StorageType> types = new ArrayList<>(ordered.keySet());
        List<RegionFileStorage> targets = new ArrayList<>(types.size());
        for (StorageType type : types) {
            targets.add(Objects.requireNonNull(ordered.get(type), "storage"));
        }
        installLocked(types, targets, 0, world);
    }

    /** Takes the monitors of {@code targets[locked..]}, then installs (no lambdas: see StrataRegionFileVersion). */
    private void installLocked(List<StorageType> types, List<RegionFileStorage> targets, int locked,
            WorldBackend world) {
        if (locked < targets.size()) {
            synchronized (targets.get(locked)) {
                installLocked(types, targets, locked + 1, world);
            }
            return;
        }
        // Every monitor is held: no region of these storages can be opened until the end
        List<Object> originals = new ArrayList<>(targets.size());
        List<StrataRegionCache> caches = new ArrayList<>(targets.size());
        for (int i = 0; i < targets.size(); i++) {
            RegionFileStorage storage = targets.get(i);
            originals.add(checkUnused(storage));
            caches.add(prepare(storage, types.get(i), world));
        }
        int touched = 0;
        try {
            for (int i = 0; i < targets.size(); i++) {
                touched = i + 1; // the one that fails may have been written, too
                replace(targets.get(i), caches.get(i));
            }
        } catch (Throwable t) { // an Error as well (a stack overflow, a linkage error): never leave half a world
            Throwable undo = restore(targets.subList(0, touched), originals);
            if (undo != null) {
                t.addSuppressed(undo);
                throw new PartialInstallException("Strata could not be installed (" + t + ") and could not be removed"
                        + " again (" + undo + "): some region storages of the world are Strata's and some are Paper's",
                        t);
            }
            throw t;
        }
    }

    /** Puts the original region caches back; returns what went wrong, null if all of them are back. */
    private @Nullable Throwable restore(List<RegionFileStorage> storages, List<Object> originals) {
        Throwable failure = null;
        for (int i = 0; i < storages.size(); i++) {
            try {
                if (get(regionCache, storages.get(i)) == originals.get(i)) {
                    continue;
                }
                writer.set(regionCache, storages.get(i), originals.get(i));
                if (get(regionCache, storages.get(i)) != originals.get(i)) {
                    throw new IllegalStateException("putting " + STORAGE + ".regionCache back had no effect");
                }
            } catch (Throwable t) {
                if (failure == null) {
                    failure = t;
                } else {
                    failure.addSuppressed(t);
                }
            }
        }
        return failure;
    }

    /**
     * The storage's current region cache, after checking that it is Paper's own map, empty (Paper has not opened a
     * region yet), and not Strata's.
     */
    private Object checkUnused(RegionFileStorage storage) {
        Path dir = folder(storage);
        Object cache = Objects.requireNonNull(get(regionCache, storage), "RegionFileStorage.regionCache");
        if (cache instanceof StrataRegionCache) {
            throw new IllegalStateException("Strata is already installed in region storage " + dir);
        }
        if (cache.getClass() != Long2ObjectLinkedOpenHashMap.class) {
            throw new IllegalStateException("The region cache of " + dir + " is a " + cache.getClass().getName()
                    + ", not Paper's own " + CACHE_TYPE + ": another plugin replaced it, and Strata cannot be installed"
                    + " together with it");
        }
        if (!((Long2ObjectLinkedOpenHashMap<?>) cache).isEmpty()) {
            throw new IllegalStateException("region storage already in use: " + dir);
        }
        return cache;
    }

    /** Checks the storage's folder, reads its settings and builds its cache; changes nothing. */
    private StrataRegionCache prepare(RegionFileStorage storage, StorageType type, WorldBackend world) {
        Path dir = folder(storage);
        Path name = dir.getFileName();
        if (name == null || !name.toString().equals(type.dirName())) {
            throw new IllegalStateException("Region storage " + dir + " is not a '" + type.dirName() + "' folder,"
                    + " but Paper gave it for " + type + " data; Strata does not know how this Paper build stores"
                    + " its worlds: update Strata");
        }
        RegionStorageInfo info = Objects.requireNonNull(storage.info(), "RegionFileStorage.info()");
        boolean syncWrites = getBoolean(sync, storage);
        RegionFileVersion version = StrataRegionFileVersion.create(world.encoder(type));
        return new StrataRegionCache(storage, info, dir, syncWrites, version, world, type);
    }

    /** Writes the cache into the final field, and checks that it took effect. */
    private void replace(RegionFileStorage storage, StrataRegionCache cache) {
        try {
            writer.set(regionCache, storage, cache);
        } catch (IllegalAccessException | RuntimeException e) {
            throw new IllegalStateException("This JVM refuses to replace the final field " + STORAGE
                    + ".regionCache (" + e + "). Strata's mode A cannot run here; start the server with the Strata"
                    + " agent (mode B): java -javaagent:plugins/<the Strata jar> -jar paper.jar", e);
        }
        if (get(regionCache, storage) != cache) {
            throw new IllegalStateException("Replacing " + STORAGE + ".regionCache had no effect; Strata's mode A"
                    + " cannot run on this JVM; start the server with the Strata agent (mode B):"
                    + " java -javaagent:plugins/<the Strata jar> -jar paper.jar");
        }
    }

    private Path folder(RegionFileStorage storage) {
        return (Path) Objects.requireNonNull(get(folder, storage), "RegionFileStorage.folder");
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
