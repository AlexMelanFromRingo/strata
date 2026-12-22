package org.alex_melan.strata.paper.v26_3;

import static org.alex_melan.strata.paper.v26_3.TestWorld.glob;
import static org.alex_melan.strata.paper.v26_3.TestWorld.nbtBytes;
import static org.alex_melan.strata.paper.v26_3.TestWorld.regionCache;
import static org.alex_melan.strata.paper.v26_3.TestWorld.sampleChunkTag;
import static org.alex_melan.strata.paper.v26_3.TestWorld.sampleEntityTag;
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
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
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
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The adapter driven through Paper 26.3's real {@code RegionFileStorage} code paths (the Moonrise read/write steps and
 * the legacy ones), without a server.
 *
 * <p>The main storage's {@code RegionStorageInfo} type is {@code "chunk"}, so Paper treats it as chunk storage
 * ({@code RegionFileRecovery.isChunkStorage}): every read checks the chunk position stored in the NBT, as on a server.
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

    private static void moonriseWrite(RegionFileStorage s, int x, int z, CompoundTag tag) throws IOException {
        WriteData wd = s.moonrise$startWrite(x, z, tag);
        s.moonrise$finishWrite(x, z, wd);
    }

    private static CompoundTag moonriseRead(RegionFileStorage s, int x, int z) throws IOException {
        ReadData rd = s.moonrise$readData(x, z);
        if (rd.result() == ReadData.ReadResult.NO_DATA) {
            return null;
        }
        assertThat(rd.result()).isEqualTo(ReadData.ReadResult.HAS_DATA);
        return s.moonrise$finishRead(x, z, rd);
    }

    /** What Paper's eviction does to a region file ({@code removeLast()}, then {@code close()}), for a chosen region. */
    private void evict(RegionFile region, int regionX, int regionZ) throws IOException {
        synchronized (storage) {
            Optional<RegionFile> removed = regionCache(storage).remove(ChunkPos.pack(regionX, regionZ));
            assertThat(removed).isNotNull();
            assertThat(removed.orElseThrow()).isSameAs(region);
        }
        region.close();
    }

    private void corruptBody(int localX, int localZ, Path strata) throws IOException {
        ChunkEntry entry;
        try (RegionContainer c = RegionContainer.openReadOnly(strata, 0, 0)) {
            entry = c.entry(localX, localZ).orElseThrow();
        }
        byte[] file = Files.readAllBytes(strata);
        file[Math.toIntExact(entry.offset()) + 32 + entry.bodyLength() / 2] ^= 0x5A; // body checksum now fails
        Files.write(strata, file);
    }

    private static void assertRegionClosed(ThrowingCallable call) {
        assertThatThrownBy(call).isInstanceOf(IOException.class).hasMessageContaining("region closed");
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
    void corruptRecordSurfacesAsIOException() throws IOException {
        moonriseWrite(storage, 5, 6, sampleChunkTag(5, 6));
        moonriseWrite(storage, 7, 6, sampleChunkTag(7, 6)); // an intact record follows the damaged one
        storage.close();
        corruptBody(5, 6, dir.resolve("r.0.0.strata"));
        reopen();

        // Paper logs this and never sees "no chunk"
        assertThatThrownBy(() -> storage.moonrise$finishRead(5, 6, storage.moonrise$readData(5, 6)))
                .isInstanceOf(IOException.class);
        assertThatThrownBy(() -> storage.read(new ChunkPos(5, 6))).isInstanceOf(IOException.class);
        assertThat(moonriseRead(storage, 7, 6)).isEqualTo(sampleChunkTag(7, 6));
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
    void evictionDuringConcurrentWritesLosesNothing() throws Exception {
        // GlobalConfiguration absent -> cache size 256; 300 distinct regions from 4 threads, every chunk written twice.
        // As in Paper 26.3's ChunkIOTask: startWrite on the compression pool, then runWriteIO on an I/O thread with NO
        // storage lock: moonrise$finishWrite locks only inside getRegionFile(pos, true), and write.run(region) runs
        // outside it, so the region file can be evicted (closed) in between; with flush-regions-on-save the region is
        // then looked up again (moonrise$getRegionFileIfLoaded) and flushed, also unlocked. A failure there is an
        // IOException, which Moonrise keeps (failedWrite) and writes again; nothing else may go wrong, and every chunk
        // ends at its last version. (Paper's AreaDependentQueue would also serialize nearby regions; not doing so here
        // only makes the race more likely.)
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

        assertThat(regionCache(storage).size()).isEqualTo(256);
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
        regionCache(used).putAndMoveToFirst(ChunkPos.pack(0, 0), Optional.of(vanilla));

        assertThatThrownBy(() -> new Adapter().install(used, StorageType.POI, world.world))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("region storage already in use: " + poi);
        assertThat(regionCache(used)).isNotInstanceOf(StrataRegionCache.class);
    }

    // --- further cases ---------------------------------------------------------------------------------------------

    @Test
    void deletingWhatDoesNotExistWritesNothing() throws IOException {
        storage.moonrise$finishWrite(100, 100, storage.moonrise$startWrite(100, 100, null));

        assertThat(storage.moonrise$readData(100, 100).result()).isEqualTo(ReadData.ReadResult.NO_DATA);
        storage.close();
        assertThat(glob(dir, "r.*")).isEmpty(); // like vanilla: no region file for a delete of nothing
    }

    @Test
    void undecodableRecordFailsInFinishRead() throws IOException {
        writeUndecodableRecord(5, 6);

        ReadData rd = storage.moonrise$readData(5, 6); // reading the record works (I/O thread)...
        assertThat(rd.result()).isEqualTo(ReadData.ReadResult.HAS_DATA);
        assertThatThrownBy(() -> storage.moonrise$finishRead(5, 6, rd)) // ...decoding it fails (compression pool)
                .isInstanceOf(IOException.class)
                .hasMessageContaining("does not decode");
    }

    /** An intact record (its checksums hold) whose body is not zstd, for chunk (x, z) of region (0, 0). */
    private void writeUndecodableRecord(int x, int z) throws IOException {
        RegionBridge bridge = world.world.acquire(StorageType.CHUNK, dir, 0, 0, false);
        try {
            byte[] notZstd = "this is not a zstd frame at all".getBytes(StandardCharsets.US_ASCII);
            bridge.write(x, z, new EncodedChunk(CodecId.ZSTD, 0, 77, notZstd));
        } finally {
            world.world.release(bridge);
        }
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
        assertThat(strataOnly.world.openRegions()).isZero();
        assertThat(lazy.world.openRegions()).isZero();
    }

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
        assertThat(regionCache(entities)).isNotInstanceOf(StrataRegionCache.class);
    }

    @Test
    void installRefusesRegionCacheReplacedByAnotherPlugin() {
        RegionFileStorage poi = world.storage("poi", "poi", false);
        Long2ObjectLinkedOpenHashMap<Optional<RegionFile>> foreign = new Long2ObjectLinkedOpenHashMap<>() {};
        TestWorld.setRegionCache(poi, foreign);

        assertThatThrownBy(() -> new Adapter().install(poi, StorageType.POI, world.world))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("not Paper's own")
                .hasMessageContaining(foreign.getClass().getName());
        assertThat(regionCache(poi)).isSameAs(foreign);
    }

    @Test
    void installChecksEveryStorageBeforeChangingAny() throws IOException {
        // All three storages of a world are installed together, or none is: the one that fails comes last in
        // StorageType order (CHUNK, ENTITIES, POI), so a check made only just before its own swap would come too late.
        Map<StorageType, RegionFileStorage> storages = new EnumMap<>(StorageType.class);
        storages.put(StorageType.CHUNK, track(world.storage("dimensions/a/region", "chunk", false)));
        storages.put(StorageType.ENTITIES, track(world.storage("dimensions/a/entities", "entities", false)));
        Path poiDir = Files.createDirectories(root.resolve("dimensions/a/poi"));
        RegionFileStorage usedPoi = track(world.storage("dimensions/a/poi", "poi", false));
        regionCache(usedPoi).putAndMoveToFirst(ChunkPos.pack(0, 0),
                Optional.of(new RegionFile(usedPoi.info(), poiDir.resolve("r.0.0.mca"), poiDir, false)));
        storages.put(StorageType.POI, usedPoi);

        assertThatThrownBy(() -> new Adapter().install(storages, world.world))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("region storage already in use: " + poiDir);
        assertThat(storages.values()).allSatisfy(s -> assertThat(regionCache(s)).isNotInstanceOf(
                StrataRegionCache.class));

        storages.put(StorageType.POI, track(world.storage("dimensions/a/not-poi", "poi", false)));
        assertThatThrownBy(() -> new Adapter().install(storages, world.world))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("is not a 'poi' folder");
        assertThat(storages.values()).allSatisfy(s -> assertThat(regionCache(s)).isNotInstanceOf(
                StrataRegionCache.class));

        storages.put(StorageType.POI, track(world.storage("dimensions/b/poi", "poi", true)));
        new Adapter().install(storages, world.world);
        assertThat(storages.values()).allSatisfy(s -> assertThat(regionCache(s)).isInstanceOf(
                StrataRegionCache.class));
        assertThat(((StrataRegionCache) regionCache(storages.get(StorageType.POI))).sync()).isTrue();
        assertThat(((StrataRegionCache) regionCache(storages.get(StorageType.POI))).type()).isEqualTo(StorageType.POI);
    }

    private RegionFileStorage track(RegionFileStorage s) {
        extra.add(s);
        return s;
    }

    @Test
    void anyFailureWhileInstallingLeavesEveryStorageAsItWas() {
        // An Error as well (a stack overflow, a linkage error), and thrown after the field was written: the storage that
        // failed is put back like the ones before it.
        Map<StorageType, RegionFileStorage> storages = threeStorages();
        Map<StorageType, Object> before = new EnumMap<>(StorageType.class);
        storages.forEach((type, s) -> before.put(type, regionCache(s)));
        for (int failing = 1; failing <= 3; failing++) {
            FailingWriter writer = new FailingWriter(failing);

            assertThatThrownBy(() -> new Adapter(writer).install(storages, world.world)).isSameAs(writer.failure);

            storages.forEach((type, s) -> assertThat(regionCache(s)).as("region cache of " + type)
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

        assertThat(regionCache(storages.get(StorageType.ENTITIES))).as("undone even though the other undo failed")
                .isNotInstanceOf(StrataRegionCache.class);
        assertThat(regionCache(storages.get(StorageType.POI))).isNotInstanceOf(StrataRegionCache.class);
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

        assertThat(((StrataRegionCache) regionCache(synced)).sync()).isTrue();
        assertThat(((StrataRegionCache) regionCache(unsynced)).sync()).isFalse();
    }

    @Test
    void regionFilesAreStrataBacked() throws IOException {
        moonriseWrite(storage, 3, -7, sampleChunkTag(3, -7));
        ChunkPos pos = new ChunkPos(3, -7);

        RegionFile region = storage.moonrise$getRegionFileIfExists(3, -7);

        assertThat(region).isInstanceOf(StrataRegionFile.class);
        assertThat(region.getPath()).isEqualTo(dir.toAbsolutePath().normalize().resolve("r.0.-1.strata"));
        assertThat(region.hasChunk(pos)).isTrue();
        assertThat(region.doesChunkExist(pos)).isTrue();
        assertThat(region.hasChunk(new ChunkPos(4, -7))).isFalse();
        assertThat(region.doesChunkExist(new ChunkPos(4, -7))).isFalse();
        assertThat(region.moonrise$getRecalculateCount()).isZero();
        // Strata's RegionFileVersion is private to the adapter: never registered with Paper
        assertThat(RegionFileVersion.isValidVersion(StrataRegionFileVersion.ID)).isFalse();
        assertThat(RegionFileVersion.fromId(StrataRegionFileVersion.ID)).isNull();
        region.flush();
    }

    @Test
    void lookupsNeverAnswerThatARegionDoesNotExist() throws IOException {
        // Paper's getRegionFile(pos, create = false) answers "no region" (null) when there is no .mca file, and remembers
        // that in nonExistingRegionFiles. With Strata every region may hold data (.strata, or .mca in lazy mode), so the
        // cache answers every lookup with Optional.of(a Strata region file), opening it on a miss; Paper's own creation
        // code and its negative cache are never reached.
        RegionFile ifExists = storage.moonrise$getRegionFileIfExists(64, 64); // region (2, 2): no file anywhere

        assertThat(ifExists).isInstanceOf(StrataRegionFile.class);
        assertThat(storage.moonrise$getRegionFileIfLoaded(64, 64)).isSameAs(ifExists);
        assertThat(storage.moonrise$doesRegionFileNotExistNoIO(64, 64)).isFalse();
        Long2ObjectLinkedOpenHashMap<Optional<RegionFile>> cache = regionCache(storage);
        Optional<RegionFile> entry;
        synchronized (storage) {
            entry = cache.getAndMoveToFirst(ChunkPos.pack(5, 5));
            assertThat(entry).isNotNull();
            assertThat(entry.orElseThrow()).isInstanceOf(StrataRegionFile.class);
            assertThat(cache.getAndMoveToFirst(ChunkPos.pack(5, 5))).isSameAs(entry);
            // Paper never stores an empty entry; one that someone else stored is replaced, never answered
            cache.put(ChunkPos.pack(6, 6), Optional.empty());
            Optional<RegionFile> replaced = cache.getAndMoveToFirst(ChunkPos.pack(6, 6));
            assertThat(replaced).isNotNull();
            assertThat(replaced.orElseThrow()).isInstanceOf(StrataRegionFile.class);
            assertThat(cache.get(ChunkPos.pack(6, 6))).isSameAs(replaced);
        }
        assertThat(world.world.openRegions()).isEqualTo(3);
        assertThat(moonriseRead(storage, 64, 64)).isNull();
        assertThat(storage.read(new ChunkPos(64, 64))).isNull();
        assertThat(glob(dir, "r.*")).isEmpty(); // looking regions up creates no file
    }

    @Test
    void stubStaysEmptyAndIsResetIfWritten() throws IOException {
        moonriseWrite(storage, 0, 0, sampleChunkTag(0, 0));
        Path stub = dir.resolve(".strata-stub");
        assertThat(stub).isEmptyFile();

        // RegionFile's constructor would parse this as a header with an invalid sector, back the file up and rewrite it
        Files.write(stub, new byte[] {1, 2, 3, 4, 5, 6, 7, 8});
        moonriseWrite(storage, 5 * 32, 5 * 32, sampleChunkTag(5 * 32, 5 * 32)); // opens another region file

        assertThat(stub).isEmptyFile();
        assertThat(glob(dir, ".strata-stub*")).containsExactly(stub); // no backup of it
        assertThat(moonriseRead(storage, 5 * 32, 5 * 32)).isEqualTo(sampleChunkTag(5 * 32, 5 * 32));
        assertThat(glob(dir, "*.mca")).isEmpty();
    }

    @Test
    void writeRefusesBuffersNotEncodedByStrata() throws IOException {
        ChunkPos pos = new ChunkPos(3, -7);
        StrataRegionFile region = (StrataRegionFile) storage.moonrise$getRegionFileIfExists(3, -7);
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
        RegionFile region = storage.moonrise$getRegionFileIfExists(3, -7);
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
        assertThat(region.moonrise$getRecalculateCount()).isZero();

        // Paper retries the failed write later: it lands in a fresh region file; the old data stayed intact meanwhile
        assertThat(moonriseRead(storage, 3, -7)).isEqualTo(sampleChunkTag(3, -7));
        storage.moonrise$finishWrite(3, -7, pending);
        assertThat(moonriseRead(storage, 3, -7)).isEqualTo(newer);
    }

    @Test
    void readSurvivesEvictionBetweenLookupAndRead() throws IOException {
        // moonrise$readData looks the region file up under the storage lock, then reads it under the region file's own
        // lock only: it can be evicted in between
        CompoundTag tag = sampleChunkTag(3, -7);
        moonriseWrite(storage, 3, -7, tag);
        RegionFile region = storage.moonrise$getRegionFileIfExists(3, -7); // readData's lookup
        evict(region, 0, -1);
        int open = world.world.openRegions();

        DataInputStream input;
        int recalculateCount;
        synchronized (region) { // readData's read
            input = region.getChunkDataInputStream(new ChunkPos(3, -7));
            recalculateCount = region.moonrise$getRecalculateCount();
        }

        assertThat(input).isNotNull();
        assertThat(world.world.openRegions()).isEqualTo(open); // the temporary reference is given back
        ReadData rd = new ReadData(ReadData.ReadResult.HAS_DATA, input, null, recalculateCount);
        assertThat(storage.moonrise$finishRead(3, -7, rd)).isEqualTo(tag); // decoded after the release
        assertThat(region.getChunkDataInputStream(new ChunkPos(4, -7))).isNull();
    }

    @Test
    void readAfterEvictionSharesTheBridgeOfTheReopenedRegion() throws IOException {
        CompoundTag tag = sampleChunkTag(3, -7);
        moonriseWrite(storage, 3, -7, tag);
        RegionFile region = storage.moonrise$getRegionFileIfExists(3, -7);
        evict(region, 0, -1);
        RegionFile reopened = storage.moonrise$getRegionFileIfExists(3, -7); // the cache opened the region again
        assertThat(reopened).isNotSameAs(region);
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
        writeUndecodableRecord(5, 6);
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
        // R12 with try/finally: even an Error thrown inside the bridge must not leak the temporary reference (the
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

    @Test
    void uncheckedBridgeFailuresSurfaceAsIOExceptionAndFlushGoesOn() throws Exception {
        for (int i = 1; i <= 3; i++) {
            moonriseWrite(storage, i * 32, 0, sampleChunkTag(i * 32, 0));
        }
        moonriseWrite(storage, 0, 0, sampleChunkTag(0, 0)); // region (0, 0) is now first in Paper's flush loop
        RegionBridge broken = world.world.acquire(StorageType.CHUNK, dir, 0, 0, false);
        closeUnderneath(broken); // its methods now throw IllegalStateException
        RegionFile region = storage.moonrise$getRegionFileIfExists(0, 0);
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
            assertThatThrownBy(() -> storage.moonrise$startWrite(0, 0, sampleChunkTag(0, 0))
                    .write().run(region)).isInstanceOf(IOException.class);
            DataOutputStream legacy = region.getChunkDataOutputStream(new ChunkPos(0, 0)); // stores on close
            NbtIo.write(sampleChunkTag(0, 0), legacy);
            assertThatThrownBy(legacy::close)
                    .isInstanceOf(IOException.class)
                    .hasRootCauseInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> region.clear(new ChunkPos(0, 0)))
                    .isInstanceOf(IOException.class)
                    .hasRootCauseInstanceOf(IllegalStateException.class);
        } finally {
            world.world.release(broken);
        }
    }

    @Test
    void uncheckedFailureOfATemporaryReadIsAnIOExceptionAndGivesTheReferenceBack() throws Exception {
        moonriseWrite(storage, 0, 0, sampleChunkTag(0, 0));
        RegionFile region = storage.moonrise$getRegionFileIfExists(0, 0);
        RegionBridge broken = world.world.acquire(StorageType.CHUNK, dir, 0, 0, false); // the region's own bridge
        closeUnderneath(broken);
        evict(region, 0, 0); // the region file gives its reference back; the test's keeps the broken bridge registered

        try {
            // a temporary read acquires the broken bridge again (it is still registered)
            assertThatThrownBy(() -> region.getChunkDataInputStream(new ChunkPos(0, 0)))
                    .isInstanceOf(IOException.class)
                    .hasRootCauseInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> region.hasChunk(new ChunkPos(0, 0)))
                    .isInstanceOf(IOException.class)
                    .hasRootCauseInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> region.doesChunkExist(new ChunkPos(0, 0))).isInstanceOf(IOException.class);
        } finally {
            world.world.release(broken);
        }
        // Only the test's reference was left: had a temporary one leaked, the bridge would still be registered
        assertThat(world.world.openRegions()).isZero();
    }

    @Test
    void uncheckedFailureOfTheTemporaryAcquireIsAnIOException() throws IOException {
        moonriseWrite(storage, 0, 0, sampleChunkTag(0, 0));
        RegionFile region = storage.moonrise$getRegionFileIfExists(0, 0);
        evict(region, 0, 0);
        // The same file is now open as another storage type: the world backend refuses to hand it out for chunk data
        RegionBridge other = world.world.acquire(StorageType.POI, dir, 0, 0, false);
        try {
            assertThatThrownBy(() -> region.getChunkDataInputStream(new ChunkPos(0, 0)))
                    .isInstanceOf(IOException.class)
                    .hasMessageContaining("reopening")
                    .hasCauseInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> region.hasChunk(new ChunkPos(0, 0)))
                    .isInstanceOf(IOException.class)
                    .hasCauseInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> region.doesChunkExist(new ChunkPos(0, 0)))
                    .isInstanceOf(IOException.class)
                    .hasCauseInstanceOf(IllegalArgumentException.class);
        } finally {
            world.world.release(other);
        }
    }

    /** Closes a bridge while it is still registered and in use ({@code RegionBridge.close()} is package-private). */
    private static void closeUnderneath(RegionBridge bridge) throws Exception {
        Method close = RegionBridge.class.getDeclaredMethod("close");
        close.setAccessible(true);
        close.invoke(bridge);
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
        assertThat(regionCache(storage).size()).isEqualTo(256);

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
    void finalRecalculationMethodsAreHarmlessOnTheStub() throws Exception {
        // Paper 26.3 calls these final RegionFile methods on cached region files; they cannot be overridden. On the stub
        // they return before any I/O or logging: canRecalcHeader() needs a file named r.<x>.<z>.mca.
        moonriseWrite(storage, 3, -7, sampleChunkTag(3, -7));
        RegionFileStorage entities = installed("entities", "entities", StorageType.ENTITIES, false);
        moonriseWrite(entities, 3, -7, sampleEntityTag(3, -7));
        List<RegionFile> regions = List.of(storage.moonrise$getRegionFileIfExists(3, -7),
                entities.moonrise$getRegionFileIfExists(3, -7)); // chunk storage, and not chunk storage
        List<Path> before = glob(dir, "*");
        List<Path> entitiesBefore = glob(root.resolve("entities"), "*");

        try (PaperLog log = PaperLog.capture(RegionFile.class)) {
            for (RegionFile region : regions) {
                assertThat(region.moonrise$getRecalculateCount()).isZero();
                assertThat(region.moonrise$tryRecalcHeader(0)).isFalse();
                assertThat(region.moonrise$tryRecalcHeader(1)).isFalse();
                assertThat(region.moonrise$recalculateHeader()).isFalse();
                assertThat(region.moonrise$getRecalculateCount()).isZero();
            }
            assertThat(log.messages()).isEmpty();
        }

        assertThat(dir.resolve(".strata-stub")).isEmptyFile();
        assertThat(root.resolve("entities").resolve(".strata-stub")).isEmptyFile();
        assertThat(glob(dir, "*")).isEqualTo(before);
        assertThat(glob(root.resolve("entities"), "*")).isEqualTo(entitiesBefore);
        assertThat(moonriseRead(storage, 3, -7)).isEqualTo(sampleChunkTag(3, -7));
        assertThat(moonriseRead(entities, 3, -7)).isEqualTo(sampleEntityTag(3, -7));
    }

    @Test
    void misplacedChunkIsReadLikeAnUnrecalculableVanillaRegion() throws IOException {
        // Chunk (3, -7) stored with the NBT position of (4, -7): Paper's chunk storage notices, tries to recalculate the
        // header (moonrise$tryRecalcHeader in finishRead, moonrise$recalculateHeader in the legacy read), which the stub
        // cannot, and then returns the data as it would for a vanilla region it cannot recalculate. Nothing is backed up
        // or rewritten, and the recalculate count stays 0 (finishRead would otherwise answer null and read again).
        CompoundTag misplaced = sampleChunkTag(4, -7);
        moonriseWrite(storage, 3, -7, misplaced);

        try (PaperLog log = PaperLog.capture(RegionFileStorage.class); PaperLog regionLog = PaperLog.capture(
                RegionFile.class)) {
            assertThat(moonriseRead(storage, 3, -7)).isEqualTo(misplaced);
            assertThat(storage.read(new ChunkPos(3, -7))).isEqualTo(misplaced);

            assertThat(log.messages()).hasSize(4).allMatch(m -> m.startsWith("ERROR "));
            assertThat(log.messages()).filteredOn(m -> m.contains("Can't recalculate regionfile header")).hasSize(2);
            assertThat(regionLog.messages()).isEmpty(); // no "Corrupt regionfile header detected", no backup
        }
        assertThat(storage.moonrise$getRegionFileIfExists(3, -7).moonrise$getRecalculateCount()).isZero();
        assertThat(glob(dir, "*")).containsExactly(dir.resolve(".strata-stub"), dir.resolve("r.0.-1.strata"));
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
        // Paper's chunk buffer throws RegionFileSizeException past 500 MiB of encoded data, and moonrise$startWrite
        // answers that by DELETING the chunk from disk. Raw NBT up to 500 MiB that does not compress could encode to
        // more than that; Strata's output wrapper turns it into an IOException, so the save fails and the region keeps
        // the previous version. (Simulated: a 500 MiB incompressible chunk does not fit the test heap.)
        OutputStream chunkBuffer = new ByteArrayOutputStream() {
            @Override
            public void write(byte[] b, int off, int len) {
                throw new RegionFileStorage.RegionFileSizeException("Region file too large: " + (count + len));
            }
        };
        OutputStream wrapper = new StrataRegionFileVersion.EncodingOutputStream(chunkBuffer,
                world.world.encoder(StorageType.CHUNK));
        wrapper.write(nbtBytes(sampleChunkTag(3, -7)));

        assertThatThrownBy(wrapper::close)
                .isInstanceOf(IOException.class)
                .hasMessageContaining("exceeds the buffer's own limit")
                .hasCauseInstanceOf(RegionFileStorage.RegionFileSizeException.class);
    }
}
