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
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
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
        storage.close();
        for (RegionFileStorage s : extra) {
            s.close();
        }
        // Every region file Paper closed gave its bridge back exactly once (a second release would have thrown).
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
        // R11, through Paper's delete path: the region's .mca has the chunk, STRATA_ONLY does not see it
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
            assertThat(moonriseRead(before, 1, 1)).isNull();
            before.moonrise$finishWrite(1, 1, before.moonrise$startWrite(1, 1, null));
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
        // GlobalConfiguration absent -> cache size 256; 300 distinct regions from 4 threads
        int regions = 300;
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            List<Future<?>> done = new ArrayList<>();
            for (int i = 0; i < regions; i++) {
                int x = chunkX(i);
                int z = chunkZ(i);
                done.add(pool.submit(() -> {
                    WriteData wd = storage.moonrise$startWrite(x, z, sampleChunkTag(x, z)); // compression pool
                    synchronized (storage) { // the IO step, under the storage monitor
                        storage.moonrise$finishWrite(x, z, wd);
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
            assertThat(moonriseRead(storage, chunkX(i), chunkZ(i))).isEqualTo(sampleChunkTag(chunkX(i), chunkZ(i)));
        }
        assertThat(glob(dir, "*.strata")).hasSize(regions);
        assertThat(glob(dir, "*.mca")).isEmpty();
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
    void closedRegionFileThrowsIOExceptionAndReleasesOnce() throws IOException {
        ChunkPos pos = new ChunkPos(3, -7);
        moonriseWrite(storage, 3, -7, sampleChunkTag(3, -7));
        RegionFile region = storage.getRegionFile(pos);
        CompoundTag newer = sampleChunkTag(3, -7);
        newer.putString("Status", "minecraft:features");
        WriteData pending = storage.moonrise$startWrite(3, -7, newer); // encoded before the region goes away
        DataOutputStream legacy = region.getChunkDataOutputStream(pos);
        NbtIo.write(newer, legacy);
        int open = world.world.openRegions();

        synchronized (storage) { // what Paper's eviction does: removeLast().close()
            assertThat(storage.regionCache.remove(ChunkPos.pack(0, -1))).isSameAs(region);
        }
        region.close();
        region.close(); // idempotent: the bridge is released exactly once

        assertThat(world.world.openRegions()).isEqualTo(open - 1);
        assertRegionClosed(() -> region.getChunkDataInputStream(pos));
        assertRegionClosed(() -> region.getChunkDataOutputStream(pos));
        assertRegionClosed(() -> pending.write().run(region));
        assertRegionClosed(() -> region.clear(pos));
        assertRegionClosed(() -> region.hasChunk(pos));
        assertRegionClosed(() -> region.doesChunkExist(pos));
        assertRegionClosed(region::flush);
        assertRegionClosed(legacy::close);
        assertThat(region.getPath()).isEqualTo(dir.toAbsolutePath().normalize().resolve("r.0.-1.strata"));

        // Paper retries a failed write later: it lands in a fresh region file; the old data stayed intact meanwhile
        assertThat(moonriseRead(storage, 3, -7)).isEqualTo(sampleChunkTag(3, -7));
        storage.moonrise$finishWrite(3, -7, pending);
        assertThat(moonriseRead(storage, 3, -7)).isEqualTo(newer);
    }

    private static void assertRegionClosed(ThrowingCallable call) {
        assertThatThrownBy(call).isInstanceOf(IOException.class).hasMessageContaining("region closed");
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
}
