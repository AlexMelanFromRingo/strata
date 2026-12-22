package org.alex_melan.strata.paper.v26_1_2;

import static org.alex_melan.strata.paper.v26_1_2.TestWorld.glob;
import static org.alex_melan.strata.paper.v26_1_2.TestWorld.nbtBytes;
import static org.alex_melan.strata.paper.v26_1_2.TestWorld.sampleChunkTag;
import static org.alex_melan.strata.paper.v26_1_2.TestWorld.sampleEntityTag;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ca.spottedleaf.moonrise.patches.chunk_system.io.MoonriseRegionFileIO.RegionDataController.ReadData;
import ca.spottedleaf.moonrise.patches.chunk_system.io.MoonriseRegionFileIO.RegionDataController.WriteData;
import ca.spottedleaf.moonrise.patches.chunk_system.io.datacontroller.EntityDataController;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.visitors.CollectFields;
import net.minecraft.nbt.visitors.FieldSelector;
import net.minecraft.util.datafix.DataFixTypes;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.storage.RegionFile;
import net.minecraft.world.level.chunk.storage.RegionFileStorage;
import net.minecraft.world.level.chunk.storage.RegionFileVersion;
import net.minecraft.world.level.chunk.storage.RegionStorageInfo;
import org.alex_melan.strata.format.StorageType;
import org.alex_melan.strata.format.anvil.AnvilRegionWriter;
import org.alex_melan.strata.format.codec.CodecId;
import org.alex_melan.strata.format.codec.EncodedChunk;
import org.alex_melan.strata.format.container.ChunkEntry;
import org.alex_melan.strata.format.container.RegionContainer;
import org.alex_melan.strata.plugin.ChunkEncoder;
import org.alex_melan.strata.plugin.Mode;
import org.alex_melan.strata.plugin.PaperAdapter;
import org.alex_melan.strata.plugin.RegionBridge;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.config.Configurator;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The adapter driven through Paper's real {@code RegionFileStorage} code paths (the Moonrise read/write steps and the
 * legacy ones), without a server.
 */
class PaperIoPathTest {

    @TempDir
    Path root;

    private TestWorld world;
    private Path dir;
    private RegionFileStorage storage;
    private final List<RegionFileStorage> extra = new ArrayList<>();

    @BeforeAll
    static void bootstrap() {
        TestWorld.bootstrap();
    }

    @BeforeEach
    void setUp() throws IOException {
        world = new TestWorld(root, Mode.LAZY);
        dir = root.resolve("region");
        storage = world.storage("region", "chunk", false);
        new Adapter().install(storage, StorageType.CHUNK, world.world);
    }

    @AfterEach
    void tearDown() throws IOException {
        if (storage == null) {
            return; // setUp failed; that is the error to see
        }
        world.failLogging.set(null);
        storage.close();
        for (RegionFileStorage s : extra) {
            s.close();
        }
        // Every region file Paper closed gave its bridge back exactly once (a second release would have thrown), and
        // every temporary reference was given back.
        assertThat(world.world.openRegions()).isZero();
        assertThat(world.shutdowns).isEmpty();
    }

    private RegionFileStorage installed(String folder, String type, StorageType storageType, boolean sync) {
        RegionFileStorage s = world.storage(folder, type, sync);
        extra.add(s);
        new Adapter().install(s, storageType, world.world);
        return s;
    }

    /** A new storage over the same folder, as after a restart (the old one is closed). */
    private void reopen() throws IOException {
        storage.close();
        storage = world.storage("region", "chunk", false);
        new Adapter().install(storage, StorageType.CHUNK, world.world);
    }

    private void moonriseWrite(RegionFileStorage s, int x, int z, CompoundTag tag) throws IOException {
        WriteData wd = s.moonrise$startWrite(x, z, tag);
        s.moonrise$finishWrite(x, z, wd);
    }

    private CompoundTag moonriseRead(RegionFileStorage s, int x, int z) throws IOException {
        ReadData rd = s.moonrise$readData(x, z);
        if (rd.result() == ReadData.ReadResult.NO_DATA) {
            return null;
        }
        assertThat(rd.result()).isEqualTo(ReadData.ReadResult.HAS_DATA);
        return s.moonrise$finishRead(x, z, rd);
    }

    // --- the brief's cases -----------------------------------------------------------------------------------------

    @Test
    void moonriseWriteThenReadRoundTrip() throws IOException {
        CompoundTag tag = sampleChunkTag(3, -7); // xPos=3, zPos=-7, some sections
        WriteData wd = storage.moonrise$startWrite(3, -7, tag); // runs our encoder (compression pool in Paper)
        assertThat(wd.result()).isEqualTo(WriteData.WriteResult.WRITE);
        storage.moonrise$finishWrite(3, -7, wd); // IO thread step
        ReadData rd = storage.moonrise$readData(3, -7);
        assertThat(rd.result()).isEqualTo(ReadData.ReadResult.HAS_DATA);
        assertThat(storage.moonrise$finishRead(3, -7, rd)).isEqualTo(tag);
        assertThat(glob(dir, "*.mca")).isEmpty();
        assertThat(dir.resolve("r.0.-1.strata")).exists();

        // Stored as Strata's own encoding of exactly the bytes Paper serialized (lossless, spec 6.4)
        storage.close();
        try (RegionContainer c = RegionContainer.openReadOnly(dir.resolve("r.0.-1.strata"), 0, -1)) {
            EncodedChunk stored = c.read(3, 32 - 7);
            assertThat(stored).isNotNull();
            assertThat(stored.codec()).isEqualTo(CodecId.ZSTD);
            assertThat(stored.rawLength()).isEqualTo(nbtBytes(tag).length);
        }
        reopen();
        assertThat(moonriseRead(storage, 3, -7)).isEqualTo(tag);
    }

    @Test
    void legacyWritePathUsedByEntityStorage() throws IOException {
        RegionFileStorage entities = new EntityDataController.EntityRegionFileStorage(
                new RegionStorageInfo("test", Level.OVERWORLD, "entities"), root.resolve("entities"), false);
        extra.add(entities);
        new Adapter().install(entities, StorageType.ENTITIES, world.world);
        ChunkPos pos = new ChunkPos(-33, 40);
        CompoundTag tag = sampleEntityTag(-33, 40);

        entities.write(pos, tag);

        assertThat(entities.read(pos)).isEqualTo(tag);
        assertThat(root.resolve("entities").resolve("r.-2.1.strata")).exists();
        assertThat(glob(root.resolve("entities"), "*.mca")).isEmpty();
        entities.write(pos, null); // the legacy delete
        assertThat(entities.read(pos)).isNull();
    }

    @Test
    void scanChunkSeesData() throws IOException {
        ChunkPos pos = new ChunkPos(40, 2);
        moonriseWrite(storage, 40, 2, sampleChunkTag(40, 2));

        CollectFields visitor = new CollectFields(new FieldSelector(StringTag.TYPE, "Status"));
        storage.scanChunk(pos, visitor);

        assertThat(visitor.getResult()).isInstanceOf(CompoundTag.class);
        assertThat(((CompoundTag) visitor.getResult()).getStringOr("Status", "")).isEqualTo("minecraft:full");

        CollectFields nothing = new CollectFields(new FieldSelector(StringTag.TYPE, "Status"));
        storage.scanChunk(new ChunkPos(41, 2), nothing);
        assertThat(nothing.getResult()).isNull();
    }

    @Test
    void deleteViaFinishWrite() throws IOException {
        moonriseWrite(storage, 3, -7, sampleChunkTag(3, -7));

        WriteData delete = storage.moonrise$startWrite(3, -7, null);
        assertThat(delete.result()).isEqualTo(WriteData.WriteResult.DELETE);
        storage.moonrise$finishWrite(3, -7, delete);

        assertThat(storage.moonrise$readData(3, -7).result()).isEqualTo(ReadData.ReadResult.NO_DATA);
        reopen();
        assertThat(storage.moonrise$readData(3, -7).result()).isEqualTo(ReadData.ReadResult.NO_DATA);
    }

    @Test
    void deletingWhatDoesNotExistWritesNothing() throws IOException {
        storage.moonrise$finishWrite(100, 100, storage.moonrise$startWrite(100, 100, null));

        assertThat(storage.moonrise$readData(100, 100).result()).isEqualTo(ReadData.ReadResult.NO_DATA);
        storage.close();
        assertThat(glob(dir, "r.*")).isEmpty(); // like vanilla: no region file for a delete of nothing
    }

    @Test
    void corruptRecordSurfacesAsIOException() throws IOException {
        moonriseWrite(storage, 5, 6, sampleChunkTag(5, 6));
        moonriseWrite(storage, 7, 6, sampleChunkTag(7, 6)); // an intact record follows the damaged one
        storage.close();
        Path strata = dir.resolve("r.0.0.strata");
        ChunkEntry entry;
        try (RegionContainer c = RegionContainer.openReadOnly(strata, 0, 0)) {
            entry = c.entry(5, 6).orElseThrow();
        }
        byte[] file = Files.readAllBytes(strata);
        file[Math.toIntExact(entry.offset()) + 32 + entry.bodyLength() / 2] ^= 0x5A; // body checksum now fails
        Files.write(strata, file);
        reopen();

        // Paper logs this and never sees "no chunk"
        assertThatThrownBy(() -> storage.moonrise$finishRead(5, 6, storage.moonrise$readData(5, 6)))
                .isInstanceOf(IOException.class);
        assertThatThrownBy(() -> storage.read(new ChunkPos(5, 6))).isInstanceOf(IOException.class);
        assertThat(moonriseRead(storage, 7, 6)).isEqualTo(sampleChunkTag(7, 6));
    }

    @Test
    void undecodableRecordFailsInFinishRead() throws IOException {
        RegionBridge bridge = world.world.acquire(StorageType.CHUNK, dir, 0, 0, false);
        try {
            byte[] notZstd = "this is not a zstd frame at all".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
            bridge.write(5, 6, new EncodedChunk(CodecId.ZSTD, 0, 77, notZstd));
        } finally {
            world.world.release(bridge);
        }

        ReadData rd = storage.moonrise$readData(5, 6); // reading the record works (I/O thread)...
        assertThat(rd.result()).isEqualTo(ReadData.ReadResult.HAS_DATA);
        assertThatThrownBy(() -> storage.moonrise$finishRead(5, 6, rd)) // ...decoding it fails (compression pool)
                .isInstanceOf(IOException.class)
                .hasMessageContaining("does not decode");
    }

    @Test
    void lazyReadsExistingMca() throws IOException {
        Files.createDirectories(dir);
        CompoundTag tag = sampleChunkTag(1, 1);
        AnvilRegionWriter writer = AnvilRegionWriter.create(dir.resolve("r.0.0.mca"));
        try {
            writer.write(1, 1, nbtBytes(tag), 1_700_000_000);
            writer.close();
        } catch (Throwable t) {
            writer.abort();
            throw t;
        }

        ReadData rd = storage.moonrise$readData(1, 1);

        assertThat(rd.result()).isEqualTo(ReadData.ReadResult.HAS_DATA);
        assertThat(storage.moonrise$finishRead(1, 1, rd)).isEqualTo(tag);
        assertThat(storage.read(new ChunkPos(1, 1))).isEqualTo(tag);
        assertThat(dir.resolve("r.0.0.strata")).doesNotExist(); // reading never creates the container
        assertThat(moonriseRead(storage, 2, 1)).isNull();
    }

    @Test
    void strataOnlyDeleteHidesTheMcaCopyAfterSwitchingToLazy() throws IOException {
        // R11, through Paper's delete path: the region's .mca has the chunk; STRATA_ONLY serves such a region like
        // LAZY (R26), and the delete's tombstone keeps hiding the .mca copy in either mode
        Path other = root.resolve("switched");
        Path region = Files.createDirectories(other.resolve("region"));
        AnvilRegionWriter writer = AnvilRegionWriter.create(region.resolve("r.0.0.mca"));
        try {
            writer.write(1, 1, nbtBytes(sampleChunkTag(1, 1)), 1_700_000_000);
            writer.close();
        } catch (Throwable t) {
            writer.abort();
            throw t;
        }
        TestWorld strataOnly = new TestWorld(other, Mode.STRATA_ONLY);
        RegionFileStorage before = strataOnly.storage("region", "chunk", false);
        new Adapter().install(before, StorageType.CHUNK, strataOnly.world);
        try {
            assertThat(moonriseRead(before, 1, 1)).isEqualTo(sampleChunkTag(1, 1)); // not regenerated (R26)
            before.moonrise$finishWrite(1, 1, before.moonrise$startWrite(1, 1, null));
            assertThat(moonriseRead(before, 1, 1)).isNull();
        } finally {
            before.close();
        }

        TestWorld lazy = new TestWorld(other, Mode.LAZY);
        RegionFileStorage after = lazy.storage("region", "chunk", false);
        new Adapter().install(after, StorageType.CHUNK, lazy.world);
        try {
            assertThat(moonriseRead(after, 1, 1)).isNull();
            assertThat(after.read(new ChunkPos(1, 1))).isNull();
        } finally {
            after.close();
        }
    }

    @Test
    void evictionDuringConcurrentWritesLosesNothing() throws Exception {
        // GlobalConfiguration absent -> cache size 256; 300 distinct regions from 4 threads, every chunk written twice.
        // As in Paper's ChunkIOTask: startWrite on the compression pool, then finishWrite on an I/O thread WITHOUT the
        // storage lock: moonrise$finishWrite only locks inside getRegionFile, write.run(region) runs outside it, so the
        // region file can be evicted (closed) in between. With flush-regions-on-save the region is then looked up again
        // (moonrise$getRegionFileIfLoaded) and flushed, also unlocked. A write that fails so does with an IOException,
        // which Moonrise keeps (failedWrite) and writes again; nothing else may go wrong, and every chunk ends at its
        // last version.
        int regions = 300;
        AtomicInteger retries = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            List<Future<?>> done = new ArrayList<>();
            for (int i = 0; i < regions; i++) {
                int x = chunkX(i);
                int z = chunkZ(i);
                boolean flushOnSave = i % 2 == 0;
                done.add(pool.submit(() -> {
                    for (int version = 0; version < 2; version++) {
                        WriteData wd = storage.moonrise$startWrite(x, z, versioned(x, z, version)); // compression pool
                        runWriteIoLikeMoonrise(x, z, wd, flushOnSave, retries); // I/O thread
                    }
                    return null;
                }));
            }
            for (Future<?> f : done) {
                f.get(60, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(storage.regionCache.size()).isEqualTo(256);
        assertThat(world.world.openRegions()).isEqualTo(256);
        for (int i = 0; i < regions; i++) {
            assertThat(moonriseRead(storage, chunkX(i), chunkZ(i))).isEqualTo(versioned(chunkX(i), chunkZ(i), 1));
        }
        assertThat(glob(dir, "*.strata")).hasSize(regions);
        assertThat(glob(dir, "*.mca")).isEmpty();
        assertThat(retries.get()).isLessThan(regions); // a race, not the rule
    }

    /**
     * {@code ChunkIOTask.runWriteIO}: finishWrite (and, with flush-regions-on-save, a flush of the loaded region file)
     * with no lock held; a failed write (IOException) is kept and written again.
     */
    private void runWriteIoLikeMoonrise(int x, int z, WriteData wd, boolean flushOnSave, AtomicInteger retries)
            throws IOException {
        for (int attempt = 1; ; attempt++) {
            try {
                storage.moonrise$finishWrite(x, z, wd);
                if (flushOnSave) {
                    RegionFile region = storage.moonrise$getRegionFileIfLoaded(x, z);
                    if (region != null) {
                        region.flush();
                    }
                }
                return;
            } catch (IOException e) {
                if (attempt == 50 || !String.valueOf(e.getMessage()).contains("region closed")) {
                    throw e; // only the eviction race is expected here
                }
                retries.incrementAndGet();
            }
        }
    }

    private static CompoundTag versioned(int x, int z, int version) {
        CompoundTag tag = sampleChunkTag(x, z);
        tag.putInt("TestVersion", version);
        return tag;
    }

    private static int chunkX(int i) {
        return i * 32 + i % 32;
    }

    private static int chunkZ(int i) {
        return -(i % 5) * 32 + 3;
    }

    @Test
    void installRefusesStorageInUse() throws IOException {
        Path poi = Files.createDirectories(root.resolve("poi"));
        RegionFileStorage used = world.storage("poi", "poi", false);
        extra.add(used);
        RegionFile vanilla = new RegionFile(used.info(), poi.resolve("r.0.0.mca"), poi, false);
        used.regionCache.putAndMoveToFirst(ChunkPos.pack(0, 0), vanilla);

        assertThatThrownBy(() -> new Adapter().install(used, StorageType.POI, world.world))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("region storage already in use: " + poi);
        assertThat(used.regionCache).isNotInstanceOf(StrataRegionCache.class);
    }

    // --- further cases ---------------------------------------------------------------------------------------------

    @Test
    void installRefusesSecondInstall() {
        assertThatThrownBy(() -> new Adapter().install(storage, StorageType.CHUNK, world.world))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("already installed");
    }

    @Test
    void installRefusesFolderOfAnotherType() {
        RegionFileStorage entities = world.storage("entities", "entities", false);
        assertThatThrownBy(() -> new Adapter().install(entities, StorageType.POI, world.world))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("entities")
                .hasMessageContaining("poi");
        assertThat(entities.regionCache).isNotInstanceOf(StrataRegionCache.class);
    }

    @Test
    void installChecksEveryStorageBeforeChangingAny() throws IOException {
        // R14: a world's three storages are installed together, or none is. The one that fails comes last in
        // StorageType order (CHUNK, ENTITIES, POI), so a check made only just before its own swap would come too late.
        Map<StorageType, RegionFileStorage> storages = new EnumMap<>(StorageType.class);
        storages.put(StorageType.CHUNK, track(world.storage("dimensions/a/region", "chunk", false)));
        storages.put(StorageType.ENTITIES, track(world.storage("dimensions/a/entities", "entities", false)));

        // the poi storage is in use: Paper opened a region of it
        Path poiDir = Files.createDirectories(root.resolve("dimensions/a/poi"));
        RegionFileStorage usedPoi = track(world.storage("dimensions/a/poi", "poi", false));
        usedPoi.regionCache.putAndMoveToFirst(ChunkPos.pack(0, 0),
                new RegionFile(usedPoi.info(), poiDir.resolve("r.0.0.mca"), poiDir, false));
        storages.put(StorageType.POI, usedPoi);
        assertRefusedAndUntouched(storages, IllegalStateException.class, "region storage already in use: " + poiDir);

        // Strata is already installed in it
        storages.put(StorageType.POI, installed("dimensions/b/poi", "poi", StorageType.POI, false));
        assertRefusedAndUntouched(storages, IllegalStateException.class, "already installed");

        // it has no folder
        storages.put(StorageType.POI, track(new RegionFileStorage(new RegionStorageInfo("test", Level.OVERWORLD,
                "poi"), null, false) {}));
        assertRefusedAndUntouched(storages, NullPointerException.class, "RegionFileStorage.folder");

        // its folder is not a poi folder
        storages.put(StorageType.POI, track(world.storage("dimensions/a/not-poi", "poi", false)));
        assertRefusedAndUntouched(storages, IllegalStateException.class, "is not a 'poi' folder");

        // once every storage passes, all three are installed
        storages.put(StorageType.POI, track(world.storage("dimensions/c/poi", "poi", true)));
        new Adapter().install(storages, world.world);
        assertThat(storages.values()).allSatisfy(s -> assertThat(s.regionCache).isInstanceOf(StrataRegionCache.class));
        StrataRegionCache poi = (StrataRegionCache) storages.get(StorageType.POI).regionCache;
        assertThat(poi.type()).isEqualTo(StorageType.POI);
        assertThat(poi.sync()).isTrue();
    }

    /** Installing {@code storages} is refused, and every one of them keeps the region cache it had. */
    private void assertRefusedAndUntouched(Map<StorageType, RegionFileStorage> storages,
            Class<? extends Throwable> refusal, String message) {
        Map<StorageType, Object> before = new EnumMap<>(StorageType.class);
        storages.forEach((type, s) -> before.put(type, s.regionCache));

        assertThatThrownBy(() -> new Adapter().install(storages, world.world))
                .isInstanceOf(refusal)
                .hasMessageContaining(message);
        storages.forEach((type, s) -> assertThat(s.regionCache).as(type + " region cache").isSameAs(before.get(type)));
    }

    private RegionFileStorage track(RegionFileStorage s) {
        extra.add(s);
        return s;
    }

    @Test
    void installRefusesRegionCacheReplacedByAnotherPlugin() {
        RegionFileStorage poi = world.storage("poi", "poi", false);
        Long2ObjectLinkedOpenHashMap<RegionFile> foreign = new Long2ObjectLinkedOpenHashMap<>() {};
        TestWorld.setRegionCache(poi, foreign);

        assertThatThrownBy(() -> new Adapter().install(poi, StorageType.POI, world.world))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("not Paper's own")
                .hasMessageContaining(foreign.getClass().getName());
        assertThat(poi.regionCache).isSameAs(foreign);
    }

    @Test
    void anyFailureWhileInstallingLeavesEveryStorageAsItWas() {
        // An Error as well (a stack overflow, a linkage error), and thrown after the field was written: the storage that
        // failed is put back like the ones before it.
        Map<StorageType, RegionFileStorage> storages = threeStorages();
        Map<StorageType, Object> before = new EnumMap<>(StorageType.class);
        storages.forEach((type, s) -> before.put(type, s.regionCache));
        for (int failing = 1; failing <= 3; failing++) {
            FailingWriter writer = new FailingWriter(failing);

            assertThatThrownBy(() -> new Adapter(writer).install(storages, world.world)).isSameAs(writer.failure);

            storages.forEach((type, s) -> assertThat(s.regionCache).as("region cache of " + type)
                    .isSameAs(before.get(type)));
        }
        new Adapter().install(storages, world.world); // nothing was left behind
    }

    @Test
    void aFailedUndoIsReportedAsAPartialInstall() {
        Map<StorageType, RegionFileStorage> storages = threeStorages();
        FailingWriter writer = new FailingWriter(2, 3); // the second storage's write, then putting the first one back

        assertThatThrownBy(() -> new Adapter(writer).install(storages, world.world))
                .isInstanceOf(PaperAdapter.PartialInstallException.class)
                .hasCause(writer.failure);

        assertThat(storages.get(StorageType.ENTITIES).regionCache).as("undone even though the other undo failed")
                .isNotInstanceOf(StrataRegionCache.class);
        assertThat(storages.get(StorageType.POI).regionCache).isNotInstanceOf(StrataRegionCache.class);
    }

    private Map<StorageType, RegionFileStorage> threeStorages() {
        Map<StorageType, RegionFileStorage> storages = new EnumMap<>(StorageType.class);
        storages.put(StorageType.CHUNK, track(world.storage("dimensions/x/region", "chunk", false)));
        storages.put(StorageType.ENTITIES, track(world.storage("dimensions/x/entities", "entities", false)));
        storages.put(StorageType.POI, track(world.storage("dimensions/x/poi", "poi", false)));
        return storages;
    }

    /** Fails some of the writes: the first of them after writing, the others (which undo it) before. */
    private static final class FailingWriter extends Adapter.FieldWriter {
        final Error failure = new StackOverflowError("injected by the test");
        private final List<Integer> failing;
        private int writes;

        FailingWriter(Integer... failing) {
            this.failing = List.of(failing);
        }

        @Override
        void set(Field field, Object target, Object value) throws IllegalAccessException {
            writes++;
            int index = failing.indexOf(writes);
            if (index > 0) {
                throw new InternalError("undo refused by the test");
            }
            super.set(field, target, value);
            if (index == 0) {
                throw failure;
            }
        }
    }

    @Test
    void syncFlagIsReadFromStorage() {
        RegionFileStorage synced = installed("entities", "entities", StorageType.ENTITIES, true);
        RegionFileStorage unsynced = installed("poi", "poi", StorageType.POI, false);

        assertThat(((StrataRegionCache) synced.regionCache).sync()).isTrue();
        assertThat(((StrataRegionCache) unsynced.regionCache).sync()).isFalse();
    }

    @Test
    void regionFilesAreStrataBacked() throws IOException {
        moonriseWrite(storage, 3, -7, sampleChunkTag(3, -7));
        ChunkPos pos = new ChunkPos(3, -7);

        RegionFile region = storage.getRegionFile(pos);

        assertThat(region).isInstanceOf(StrataRegionFile.class);
        assertThat(region.getPath()).isEqualTo(dir.toAbsolutePath().normalize().resolve("r.0.-1.strata"));
        assertThat(region.hasChunk(pos)).isTrue();
        assertThat(region.doesChunkExist(pos)).isTrue();
        assertThat(region.hasChunk(new ChunkPos(4, -7))).isFalse();
        assertThat(region.doesChunkExist(new ChunkPos(4, -7))).isFalse();
        assertThat(region.getRecalculateCount()).isZero();
        // Strata's RegionFileVersion is private to the adapter: never registered with Paper
        assertThat(RegionFileVersion.isValidVersion(StrataRegionFileVersion.ID)).isFalse();
        assertThat(RegionFileVersion.fromId(StrataRegionFileVersion.ID)).isNull();
        region.flush();
    }

    @Test
    void stubStaysEmptyAndIsResetIfWritten() throws IOException {
        moonriseWrite(storage, 0, 0, sampleChunkTag(0, 0));
        Path stub = dir.resolve(".strata-stub");
        assertThat(stub).isEmptyFile();

        Files.write(stub, new byte[] {1, 2, 3, 4, 5, 6, 7, 8});
        Path oversizedMeta = dir.resolve(".strata-stub.oversized.nbt");
        Files.write(oversizedMeta, new byte[1024]);
        moonriseWrite(storage, 5 * 32, 5 * 32, sampleChunkTag(5 * 32, 5 * 32)); // opens another region file

        assertThat(stub).isEmptyFile();
        assertThat(oversizedMeta).doesNotExist();
        assertThat(moonriseRead(storage, 5 * 32, 5 * 32)).isEqualTo(sampleChunkTag(5 * 32, 5 * 32));
        assertThat(glob(dir, "*.mca")).isEmpty();
    }

    @Test
    void writeRefusesBuffersNotEncodedByStrata() throws IOException {
        ChunkPos pos = new ChunkPos(3, -7);
        StrataRegionFile region = (StrataRegionFile) storage.getRegionFile(pos);
        ByteBuffer deflate = ByteBuffer.allocate(16).putInt(12).put((byte) 2).put(new byte[11]).flip();

        assertThatThrownBy(() -> region.write(pos, deflate))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("compression");
        ByteBuffer wrongRegion = ByteBuffer.allocate(16).putInt(12).put((byte) StrataRegionFileVersion.ID).flip();
        assertThatThrownBy(() -> region.write(new ChunkPos(40, 40), wrongRegion))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("40, 40")
                .hasMessageContaining("not in region (0, -1)");
        assertThat(moonriseRead(storage, 3, -7)).isNull();
    }

    @Test
    void closedRegionFileRefusesWritesButStillReads() throws IOException {
        ChunkPos pos = new ChunkPos(3, -7);
        moonriseWrite(storage, 3, -7, sampleChunkTag(3, -7));
        RegionFile region = storage.getRegionFile(pos);
        CompoundTag newer = sampleChunkTag(3, -7);
        newer.putString("Status", "minecraft:features");
        WriteData pending = storage.moonrise$startWrite(3, -7, newer); // encoded before the region goes away
        DataOutputStream legacy = region.getChunkDataOutputStream(pos);
        NbtIo.write(newer, legacy);
        int open = world.world.openRegions();

        evict(region, 0, -1);
        region.close(); // idempotent: the bridge is released exactly once

        assertThat(world.world.openRegions()).isEqualTo(open - 1);
        // Writes are refused: Paper keeps a failed write and retries it (on a fresh region file)
        assertRegionClosed(() -> region.getChunkDataOutputStream(pos));
        assertRegionClosed(() -> pending.write().run(region));
        assertRegionClosed(() -> region.clear(pos));
        assertRegionClosed(legacy::close);
        region.flush(); // nothing of it is lost or unforced
        // Reads are served (R12): Paper would not retry a failed read, it would regenerate the chunk
        assertThat(region.hasChunk(pos)).isTrue();
        assertThat(region.doesChunkExist(pos)).isTrue();
        assertThat(region.hasChunk(new ChunkPos(4, -7))).isFalse();
        assertThat(NbtIo.read(region.getChunkDataInputStream(pos))).isEqualTo(sampleChunkTag(3, -7));
        assertThat(world.world.openRegions()).isEqualTo(open - 1); // the temporary references were given back
        assertThat(region.getPath()).isEqualTo(dir.toAbsolutePath().normalize().resolve("r.0.-1.strata"));

        // Paper retries the failed write later: it lands in a fresh region file; the old data stayed intact meanwhile
        assertThat(moonriseRead(storage, 3, -7)).isEqualTo(sampleChunkTag(3, -7));
        storage.moonrise$finishWrite(3, -7, pending);
        assertThat(moonriseRead(storage, 3, -7)).isEqualTo(newer);
    }

    /** What Paper's eviction does to a region file ({@code removeLast().close()}), for a chosen region. */
    private void evict(RegionFile region, int regionX, int regionZ) throws IOException {
        synchronized (storage) {
            assertThat(storage.regionCache.remove(ChunkPos.pack(regionX, regionZ))).isSameAs(region);
        }
        region.close();
    }

    @Test
    void readSurvivesEvictionBetweenLookupAndRead() throws IOException {
        // moonrise$readData looks the region file up under the storage lock and reads it without: evicted in between
        CompoundTag tag = sampleChunkTag(3, -7);
        moonriseWrite(storage, 3, -7, tag);
        RegionFile region = storage.moonrise$getRegionFileIfExists(3, -7); // readData's lookup
        evict(region, 0, -1);
        int open = world.world.openRegions();

        DataInputStream input = region.getChunkDataInputStream(new ChunkPos(3, -7)); // readData's read

        assertThat(input).isNotNull();
        assertThat(world.world.openRegions()).isEqualTo(open); // the temporary reference is given back
        ReadData rd = new ReadData(ReadData.ReadResult.HAS_DATA, input, null, region.getRecalculateCount());
        assertThat(storage.moonrise$finishRead(3, -7, rd)).isEqualTo(tag); // decoded after the release
        assertThat(region.getChunkDataInputStream(new ChunkPos(4, -7))).isNull();
    }

    @Test
    void readAfterEvictionSharesTheBridgeOfTheReopenedRegion() throws IOException {
        CompoundTag tag = sampleChunkTag(3, -7);
        moonriseWrite(storage, 3, -7, tag);
        RegionFile region = storage.moonrise$getRegionFileIfExists(3, -7);
        evict(region, 0, -1);
        RegionFile reopened = storage.getRegionFile(new ChunkPos(3, -7)); // the cache opened the region again
        int open = world.world.openRegions();

        assertThat(NbtIo.read(region.getChunkDataInputStream(new ChunkPos(3, -7)))).isEqualTo(tag);

        assertThat(world.world.openRegions()).isEqualTo(open);
        assertThat(reopened.hasChunk(new ChunkPos(3, -7))).isTrue(); // releasing the extra reference closed nothing
        moonriseWrite(storage, 3, -7, versioned(3, -7, 2));
        assertThat(moonriseRead(storage, 3, -7)).isEqualTo(versioned(3, -7, 2));
    }

    @Test
    void undecodableChunkReadAfterEvictionIsStillQuarantined() throws IOException {
        // The failure must reach Strata even though the read went through a temporary reference: otherwise the record
        // would be overwritten without being quarantined first
        RegionBridge bridge = world.world.acquire(StorageType.CHUNK, dir, 0, 0, false);
        try {
            byte[] notZstd = "this is not a zstd frame at all".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
            bridge.write(5, 6, new EncodedChunk(CodecId.ZSTD, 0, 77, notZstd));
        } finally {
            world.world.release(bridge);
        }
        RegionFile region = storage.moonrise$getRegionFileIfExists(5, 6);
        evict(region, 0, 0);
        int open = world.world.openRegions();

        DataInputStream input = region.getChunkDataInputStream(new ChunkPos(5, 6));
        assertThat(world.world.openRegions()).isEqualTo(open);
        assertThatThrownBy(() -> NbtIo.read(input)).isInstanceOf(IOException.class).hasMessageContaining("does not decode");

        moonriseWrite(storage, 5, 6, sampleChunkTag(5, 6)); // Paper regenerated the chunk and saves it
        assertThat(glob(root.resolve("strata").resolve("quarantine"), "region-r.0.0-*.rec")).hasSize(1);
        assertThat(moonriseRead(storage, 5, 6)).isEqualTo(sampleChunkTag(5, 6));
    }

    @Test
    void errorDuringReadAfterEvictionStillGivesBackTheTemporaryReference() throws IOException {
        // R12 with try/finally (R14): even an Error thrown inside the bridge must not leak the temporary reference (the
        // region would stay open, its file locked, until the server stops). The Error is injected through Strata's
        // logger, which reports the damaged record while the bridge reads it.
        moonriseWrite(storage, 5, 6, sampleChunkTag(5, 6));
        storage.close();
        corruptBody(5, 6, dir.resolve("r.0.0.strata"));
        reopen();
        RegionFile region = storage.moonrise$getRegionFileIfExists(5, 6);
        evict(region, 0, 0);
        assertThat(world.world.openRegions()).isZero();
        InjectedError injected = new InjectedError();
        world.failLogging.set(injected);

        try {
            assertThatThrownBy(() -> region.getChunkDataInputStream(new ChunkPos(5, 6))).isSameAs(injected);
        } finally {
            world.failLogging.set(null);
        }

        assertThat(world.world.openRegions()).isZero();
        assertThatThrownBy(() -> region.getChunkDataInputStream(new ChunkPos(5, 6))).isInstanceOf(IOException.class);
        assertThat(world.world.openRegions()).isZero();
    }

    /** Thrown from inside Strata's code by the test (see {@link TestWorld#failLogging}). */
    private static final class InjectedError extends Error {
        InjectedError() {
            super("injected by the test");
        }
    }

    /** Flips a byte in the body of a chunk's record, so that its checksum fails (the file must be closed). */
    private static void corruptBody(int localX, int localZ, Path strata) throws IOException {
        ChunkEntry entry;
        try (RegionContainer c = RegionContainer.openReadOnly(strata, 0, 0)) {
            entry = c.entry(localX, localZ).orElseThrow();
        }
        byte[] file = Files.readAllBytes(strata);
        file[Math.toIntExact(entry.offset()) + 32 + entry.bodyLength() / 2] ^= 0x5A;
        Files.write(strata, file);
    }

    private static void assertRegionClosed(ThrowingCallable call) {
        assertThatThrownBy(call).isInstanceOf(IOException.class).hasMessageContaining("region closed");
    }

    @Test
    void uncheckedBridgeFailuresSurfaceAsIOExceptionAndFlushGoesOn() throws Exception {
        for (int i = 1; i <= 3; i++) {
            moonriseWrite(storage, i * 32, 0, sampleChunkTag(i * 32, 0));
        }
        moonriseWrite(storage, 0, 0, sampleChunkTag(0, 0)); // region (0, 0) is now first in Paper's flush loop
        RegionBridge broken = world.world.acquire(StorageType.CHUNK, dir, 0, 0, false);
        java.lang.reflect.Method close = RegionBridge.class.getDeclaredMethod("close");
        close.setAccessible(true);
        close.invoke(broken); // its methods now throw IllegalStateException
        RegionFile region = storage.getRegionFile(new ChunkPos(0, 0));
        long[] before = new long[4];
        for (int i = 1; i <= 3; i++) {
            before[i] = Files.size(dir.resolve("r." + i + ".0.strata"));
        }

        try {
            assertThatThrownBy(storage::flush)
                    .isInstanceOf(IOException.class)
                    .hasRootCauseInstanceOf(IllegalStateException.class);
            for (int i = 1; i <= 3; i++) { // the other regions were flushed all the same (a checkpoint was appended)
                assertThat(Files.size(dir.resolve("r." + i + ".0.strata"))).isGreaterThan(before[i]);
            }
            assertThatThrownBy(() -> region.getChunkDataInputStream(new ChunkPos(0, 0)))
                    .isInstanceOf(IOException.class)
                    .hasRootCauseInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> region.hasChunk(new ChunkPos(0, 0))).isInstanceOf(IOException.class);
            assertThatThrownBy(() -> region.doesChunkExist(new ChunkPos(0, 0))).isInstanceOf(IOException.class);
        } finally {
            world.world.release(broken);
        }
    }

    // --- P-C1: closing the evicted region must not fail the lookup of another region -------------------------------

    @Test
    void aFailedCloseOfTheEvictedRegionIsLoggedAndTheRequestedRegionStillOpens() throws IOException {
        CompoundTag tag = sampleChunkTag(0, 0);
        moonriseWrite(storage, 0, 0, tag); // region (0, 0): the least recently used one from here on
        RegionBridge bridge = world.world.acquire(StorageType.CHUNK, dir, 0, 0, false);
        world.world.release(bridge);
        world.world.release(bridge); // the region file's own reference too: its close() will now fail
        for (int i = 1; i < 256; i++) {
            storage.moonrise$getRegionFileIfExists(i * 32, 0);
        }
        assertThat(storage.regionCache.size()).isEqualTo(256);

        RegionFile requested;
        try (PaperLog log = PaperLog.capture(StrataRegionCache.class)) {
            requested = storage.moonrise$getRegionFileIfExists(256 * 32, 0); // evicts region (0, 0)

            assertThat(log.messages()).anySatisfy(m -> assertThat(m).startsWith("ERROR").contains("r.0.0.strata"));
        }
        assertThat(requested).isNotNull();
        assertThat(requested.getPath().getFileName().toString()).isEqualTo("r.256.0.strata");
        moonriseWrite(storage, 256 * 32, 0, sampleChunkTag(256 * 32, 0));
        assertThat(moonriseRead(storage, 256 * 32, 0)).isEqualTo(sampleChunkTag(256 * 32, 0));
        assertThat(moonriseRead(storage, 0, 0)).as("the evicted region's data").isEqualTo(tag);
    }

    @Test
    void anUncheckedFailureToAcquireTheBridgeIsAnIOException() throws IOException {
        // The same file is open as another storage type: the world backend refuses (IllegalArgumentException)
        RegionBridge other = world.world.acquire(StorageType.POI, dir, 5, 0, false);
        try {
            assertThatThrownBy(() -> storage.moonrise$getRegionFileIfExists(5 * 32, 0))
                    .isInstanceOf(IOException.class)
                    .hasCauseInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> moonriseWrite(storage, 5 * 32, 0, sampleChunkTag(5 * 32, 0)))
                    .as("a save fails as an I/O error, which Paper keeps and retries")
                    .isInstanceOf(IOException.class);
        } finally {
            world.world.release(other);
        }
    }

    // --- flush-regions-on-save: moonrise$getRegionFileIfLoaded, then flush ----------------------------------------

    @Test
    void flushOnSaveForcesTheRegionEvenIfItWasEvictedSinceTheWrite() throws IOException {
        Path strata = dir.resolve("r.0.-1.strata");
        CompoundTag tag = sampleChunkTag(3, -7);
        moonriseWrite(storage, 3, -7, tag);
        long written = Files.size(strata);

        RegionFile region = storage.moonrise$getRegionFileIfLoaded(3, -7);
        assertThat(region).isNotNull();
        region.flush();

        long flushed = Files.size(strata);
        assertThat(flushed).as("a checkpoint was written").isGreaterThan(written);

        // Evicted before the lookup: the region is opened again, and has nothing left to write
        evict(region, 0, -1);
        RegionFile again = storage.moonrise$getRegionFileIfLoaded(3, -7);
        assertThat(again).isNotNull().isNotSameAs(region);
        again.flush();
        assertThat(Files.size(strata)).isEqualTo(flushed);
        assertThat(moonriseRead(storage, 3, -7)).isEqualTo(tag);
    }

    @Test
    void flushOfAnEvictedRegionFileForcesWhatAnotherHolderKeepsOpen() throws IOException {
        // Evicted between the lookup and the flush, while someone else (a read, /strata verify) holds the same bridge:
        // closing the region file forced nothing, so its flush must.
        moonriseWrite(storage, 3, -7, sampleChunkTag(3, -7));
        RegionFile region = storage.moonrise$getRegionFileIfLoaded(3, -7);
        RegionBridge holder = world.world.acquire(StorageType.CHUNK, dir, 0, -1, false);
        try {
            evict(region, 0, -1);
            long before = Files.size(dir.resolve("r.0.-1.strata"));

            region.flush();

            assertThat(Files.size(dir.resolve("r.0.-1.strata"))).as("a checkpoint was written").isGreaterThan(before);
            assertThat(world.world.openRegions()).isEqualTo(1); // the temporary reference was given back
        } finally {
            world.world.release(holder);
        }
    }

    @Test
    void flushOfARegionFileThatFailedToCloseFails() throws IOException {
        // Its writes may not be on disk: the save must count as failed, so that Paper writes the chunk again
        moonriseWrite(storage, 0, 0, sampleChunkTag(0, 0));
        RegionFile region = storage.moonrise$getRegionFileIfLoaded(0, 0);
        RegionBridge bridge = world.world.acquire(StorageType.CHUNK, dir, 0, 0, false);
        world.world.release(bridge);
        world.world.release(bridge); // the region file's own reference too: its close() will now fail

        assertThatThrownBy(() -> evict(region, 0, 0)).isInstanceOf(IOException.class);

        assertThatThrownBy(region::flush).isInstanceOf(IOException.class).hasMessageContaining("closing it failed");
    }

    @Test
    void storageCloseClosesEveryRegion() throws IOException {
        for (int i = 0; i < 5; i++) {
            moonriseWrite(storage, i * 32, 0, sampleChunkTag(i * 32, 0));
        }
        assertThat(world.world.openRegions()).isEqualTo(5);

        storage.close();

        assertThat(world.world.openRegions()).isZero();
        reopen();
        for (int i = 0; i < 5; i++) {
            assertThat(moonriseRead(storage, i * 32, 0)).isEqualTo(sampleChunkTag(i * 32, 0));
        }
    }

    @Test
    void chunkStorageChecksPositionsLikePaper() throws IOException {
        // Real chunk storage: finishRead parses the position and compares recalculate counts (isChunkData)
        RegionStorageInfo info = new RegionStorageInfo("test", Level.OVERWORLD, "chunk",
                new DataFixTypes[] {DataFixTypes.CHUNK});
        RegionFileStorage chunks = new RegionFileStorage(info, root.resolve("dimensions/x/region"), false) {};
        extra.add(chunks);
        new Adapter().install(chunks, StorageType.CHUNK, world.world);

        moonriseWrite(chunks, 3, -7, sampleChunkTag(3, -7));

        assertThat(moonriseRead(chunks, 3, -7)).isEqualTo(sampleChunkTag(3, -7));
        assertThat(chunks.read(new ChunkPos(3, -7))).isEqualTo(sampleChunkTag(3, -7));
    }

    @Test
    void packagePrivateRegionFileMethodsAreHarmlessOnTheStub() throws Exception {
        // RegionFileStorage calls these on cached region files; being package-private, they cannot be overridden
        moonriseWrite(storage, 3, -7, sampleChunkTag(3, -7));
        RegionFile region = storage.getRegionFile(new ChunkPos(3, -7));
        Path stub = dir.resolve(".strata-stub");
        List<Path> before = glob(dir, "*");

        assertThat(invoke(region, "isOversized", new Class<?>[] {int.class, int.class}, 3, -7)).isEqualTo(false);
        invoke(region, "setOversized", new Class<?>[] {int.class, int.class, boolean.class}, 3, -7, false);
        String logger = RegionFile.class.getName();
        org.apache.logging.log4j.Level level = LogManager.getLogger(logger).getLevel();
        Configurator.setLevel(logger, org.apache.logging.log4j.Level.OFF); // it logs that it cannot recalculate
        try {
            assertThat(invoke(region, "recalculateHeader", new Class<?>[0])).isEqualTo(false);
        } finally {
            Configurator.setLevel(logger, level);
        }

        assertThat(region.getRecalculateCount()).isZero();
        assertThat(stub).isEmptyFile();
        assertThat(glob(dir, "*")).isEqualTo(before);
        assertThat(moonriseRead(storage, 3, -7)).isEqualTo(sampleChunkTag(3, -7));
    }

    private static Object invoke(RegionFile region, String name, Class<?>[] types, Object... args) throws Exception {
        java.lang.reflect.Method method = RegionFile.class.getDeclaredMethod(name, types);
        method.setAccessible(true);
        try {
            return method.invoke(region, args);
        } catch (java.lang.reflect.InvocationTargetException e) {
            throw e.getCause() instanceof Exception cause ? cause : e;
        }
    }

    @Test
    void oversizedChunkIsRefusedAndKeepsPreviousVersion() throws IOException {
        // Paper itself would delete such a chunk from disk (RegionFileSizeException); Strata fails the save instead
        moonriseWrite(storage, 3, -7, sampleChunkTag(3, -7));
        CompoundTag huge = sampleChunkTag(3, -7);
        huge.putByteArray("junk", new byte[ChunkEncoder.MAX_RAW_BYTES]); // refused before it is copied anywhere

        assertThatThrownBy(() -> storage.moonrise$startWrite(3, -7, huge))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("500 MiB");
        assertThat(moonriseRead(storage, 3, -7)).isEqualTo(sampleChunkTag(3, -7));
    }

    @Test
    void chunkBufferOverflowFailsTheSaveInsteadOfDeletingTheChunk() throws IOException {
        // R14: Paper's chunk buffer throws RegionFileSizeException (unchecked) past 500 MiB of encoded data, and
        // moonrise$startWrite answers that by DELETING the chunk from disk. Raw NBT up to 500 MiB that does not compress
        // could encode to more than that; Strata's output wrapper turns it into an IOException, so the save fails and the
        // region keeps the previous version. Simulated with a smaller limit: a 500 MiB incompressible chunk does not fit
        // the test heap.
        LimitedChunkBuffer chunkBuffer = new LimitedChunkBuffer(64);
        RegionFileVersion version = StrataRegionFileVersion.create(world.world.encoder(StorageType.CHUNK));
        DataOutputStream out = new DataOutputStream(version.wrap(chunkBuffer)); // as RegionFile.moonrise$startWrite
        NbtIo.write(sampleChunkTag(3, -7), out); // buffered: nothing reaches the chunk buffer before close

        assertThatThrownBy(out::close)
                .isInstanceOf(IOException.class)
                .hasMessageContaining("exceeds the buffer's own limit")
                .hasCauseInstanceOf(RegionFileStorage.RegionFileSizeException.class);
    }

    /**
     * {@code RegionFile.ChunkBuffer} (private): its 5-byte header, then the same size check, which throws Paper's own
     * {@code RegionFileSizeException}, but at {@code limit} bytes instead of 500 MiB.
     */
    private static final class LimitedChunkBuffer extends ByteArrayOutputStream {
        private final int limit;

        LimitedChunkBuffer(int limit) {
            this.limit = limit;
            super.write(new byte[5], 0, 5);
        }

        @Override
        public void write(int b) {
            if (count > limit) {
                throw new RegionFileStorage.RegionFileSizeException("Region file too large: " + count);
            }
            super.write(b);
        }

        @Override
        public void write(byte[] b, int off, int len) {
            if (count + len > limit) {
                throw new RegionFileStorage.RegionFileSizeException("Region file too large: " + (count + len));
            }
            super.write(b, off, len);
        }
    }
}
