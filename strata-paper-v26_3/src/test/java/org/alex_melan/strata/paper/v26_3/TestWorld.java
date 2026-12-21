package org.alex_melan.strata.paper.v26_3;

import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.stream.Stream;
import net.minecraft.SharedConstants;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntArrayTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.storage.RegionFile;
import net.minecraft.world.level.chunk.storage.RegionFileStorage;
import net.minecraft.world.level.chunk.storage.RegionStorageInfo;
import org.alex_melan.strata.plugin.Compatibility;
import org.alex_melan.strata.plugin.CorruptChunkPolicy;
import org.alex_melan.strata.plugin.Mode;
import org.alex_melan.strata.plugin.StrataBackend;
import org.alex_melan.strata.plugin.StrataConfig;
import org.alex_melan.strata.plugin.WorldBackend;

/** A Strata backend for one temporary world, Paper region storages in it, and sample NBT; no server. */
final class TestWorld {

    /**
     * Minecraft's bootstrap (registries). The storage layer itself needs it: {@code ChunkPos}'s static initializer
     * reaches the built-in registries. Idempotent; call it from {@code @BeforeAll}.
     */
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    final Path root;
    final List<String> shutdowns = new CopyOnWriteArrayList<>();
    final List<LogRecord> log = new CopyOnWriteArrayList<>();
    /** When set, Strata's logger throws this after recording a message (to inject an Error into Strata's code). */
    final AtomicReference<Error> failLogging = new AtomicReference<>();
    final StrataBackend backend;
    final WorldBackend world;

    TestWorld(Path root, Mode mode) throws IOException {
        this.root = root;
        Logger logger = Logger.getAnonymousLogger();
        logger.setUseParentHandlers(false); // keeps the test output clean; records are kept for assertions
        logger.setLevel(java.util.logging.Level.ALL);
        logger.addHandler(new Handler() {
            @Override
            public void publish(LogRecord record) {
                log.add(record);
                Error error = failLogging.get();
                if (error != null) {
                    throw error;
                }
            }

            @Override
            public void flush() {}

            @Override
            public void close() {}
        });
        StrataConfig config = new StrataConfig(mode, 3, true, 256, 0.25, 262_144, List.of("*"),
                Compatibility.FINGERPRINT, CorruptChunkPolicy.QUARANTINE);
        this.backend = new StrataBackend(config, logger, shutdowns::add);
        this.world = backend.world(root);
    }

    /** A vanilla region storage over {@code <root>/<folder>}, of the given {@code RegionStorageInfo} type. */
    RegionFileStorage storage(String folder, String type, boolean sync) {
        RegionStorageInfo info = new RegionStorageInfo("test", Level.OVERWORLD, type);
        return new RegionFileStorage(info, root.resolve(folder), sync);
    }

    /** {@code RegionFileStorage.regionCache} (private in Paper 26.3). */
    @SuppressWarnings("unchecked")
    static Long2ObjectLinkedOpenHashMap<Optional<RegionFile>> regionCache(RegionFileStorage storage) {
        try {
            return (Long2ObjectLinkedOpenHashMap<Optional<RegionFile>>) regionCacheField().get(storage);
        } catch (IllegalAccessException e) {
            throw new AssertionError(e);
        }
    }

    /** Replaces {@code RegionFileStorage.regionCache}, as another plugin could. */
    static void setRegionCache(RegionFileStorage storage, Long2ObjectLinkedOpenHashMap<Optional<RegionFile>> cache) {
        try {
            regionCacheField().set(storage, cache);
        } catch (IllegalAccessException e) {
            throw new AssertionError(e);
        }
    }

    private static Field regionCacheField() {
        try {
            Field f = RegionFileStorage.class.getDeclaredField("regionCache");
            f.setAccessible(true);
            return f;
        } catch (NoSuchFieldException e) {
            throw new AssertionError(e);
        }
    }

    /** Chunk NBT as the server would save it (enough of it for the storage layer, which does not parse it). */
    static CompoundTag sampleChunkTag(int chunkX, int chunkZ) {
        CompoundTag tag = new CompoundTag();
        tag.putInt("DataVersion", 4671);
        tag.putInt("xPos", chunkX);
        tag.putInt("zPos", chunkZ);
        tag.putInt("yPos", -4);
        tag.putString("Status", "minecraft:full");
        tag.putLong("LastUpdate", 123_456L + chunkX);
        ListTag sections = new ListTag();
        for (int y = -4; y < 4; y++) {
            CompoundTag section = new CompoundTag();
            section.putByte("Y", (byte) y);
            CompoundTag states = new CompoundTag();
            ListTag palette = new ListTag();
            CompoundTag stone = new CompoundTag();
            stone.putString("Name", y < 0 ? "minecraft:deepslate" : "minecraft:stone");
            palette.add(stone);
            CompoundTag air = new CompoundTag();
            air.putString("Name", "minecraft:air");
            palette.add(air);
            states.put("palette", palette);
            long[] data = new long[256];
            for (int i = 0; i < data.length; i++) {
                data[i] = (long) (i * 31 + y) * (chunkX ^ chunkZ) + i;
            }
            states.putLongArray("data", data);
            section.put("block_states", states);
            sections.add(section);
        }
        tag.put("sections", sections);
        return tag;
    }

    /** Entity chunk NBT, with the {@code Position} that Paper's entity storage checks. */
    static CompoundTag sampleEntityTag(int chunkX, int chunkZ) {
        CompoundTag tag = new CompoundTag();
        tag.putInt("DataVersion", 4671);
        tag.put("Position", new IntArrayTag(new int[] {chunkX, chunkZ}));
        ListTag entities = new ListTag();
        for (int i = 0; i < 3; i++) {
            CompoundTag entity = new CompoundTag();
            entity.putString("id", "minecraft:sheep");
            entity.putIntArray("UUID", new int[] {i, chunkX, chunkZ, 7});
            entity.putFloat("Health", 8.0f);
            entities.add(entity);
        }
        tag.put("Entities", entities);
        return tag;
    }

    static byte[] nbtBytes(CompoundTag tag) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            NbtIo.write(tag, out);
        }
        return bytes.toByteArray();
    }

    static List<Path> glob(Path dir, String glob) throws IOException {
        if (Files.notExists(dir)) {
            return List.of();
        }
        try (Stream<Path> files = Files.list(dir)) {
            return files.filter(p -> p.getFileSystem().getPathMatcher("glob:" + glob).matches(p.getFileName()))
                    .sorted()
                    .toList();
        }
    }
}
