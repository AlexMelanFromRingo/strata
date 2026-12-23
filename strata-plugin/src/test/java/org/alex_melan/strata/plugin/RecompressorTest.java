package org.alex_melan.strata.plugin;

import static org.alex_melan.strata.format.testutil.TestFiles.OWN_THREAD;
import static org.alex_melan.strata.plugin.TestSupport.NOW;
import static org.alex_melan.strata.plugin.TestSupport.config;
import static org.alex_melan.strata.plugin.TestSupport.corruptBody;
import static org.alex_melan.strata.plugin.TestSupport.entryOnDisk;
import static org.alex_melan.strata.plugin.TestSupport.readAll;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;
import java.util.stream.Stream;
import java.util.zip.CRC32C;
import org.alex_melan.strata.format.StorageType;
import org.alex_melan.strata.format.anvil.AnvilRegionWriter;
import org.alex_melan.strata.format.codec.ChunkCodec;
import org.alex_melan.strata.format.codec.CodecId;
import org.alex_melan.strata.format.codec.EncodedChunk;
import org.alex_melan.strata.format.container.ChunkEntry;
import org.alex_melan.strata.format.container.RegionContainer;
import org.alex_melan.strata.format.nbt.CompoundTag;
import org.alex_melan.strata.format.nbt.NbtEquality;
import org.alex_melan.strata.format.nbt.NbtIo;
import org.alex_melan.strata.format.nbt.NumericTags;
import org.alex_melan.strata.format.nbt.StringTag;
import org.alex_melan.strata.format.testutil.Terrain;
import org.alex_melan.strata.plugin.TestSupport.CapturedLog;
import org.alex_melan.strata.plugin.TestSupport.FakeShutdown;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

@Timeout(120)
class RecompressorTest {

    private static final StorageType CHUNK = StorageType.CHUNK;
    private static final Duration WEEK = Duration.ofDays(7);

    @TempDir
    Path world;

    private final CapturedLog log = new CapturedLog();
    private final AtomicLong now = new AtomicLong(NOW);
    private volatile double mspt = 5;
    private WorldBackend backend;
    private Recompressor recompressor;

    @BeforeEach
    void openWorld() throws IOException {
        backend = new WorldBackend(world, config(Mode.LAZY), log.logger(), new FakeShutdown(), now::get);
    }

    @AfterEach
    void close() throws IOException {
        if (recompressor != null) {
            recompressor.stop();
        }
        assertThat(backend.openRegions()).as("every region was given back").isZero();
        backend.closeAll();
    }

    private Recompressor recompressor(Recompression settings) {
        recompressor = new Recompressor(settings, () -> mspt, now::get, log.logger());
        recompressor.add(backend, world, OptionalLong.of(1));
        return recompressor;
    }

    private static Recompression settings(boolean enabled, boolean convertMca) {
        return new Recompression(enabled, WEEK, 100, 40, convertMca);
    }

    private Path file(String name) {
        return world.resolve("region").resolve(name);
    }

    private void write(StorageType type, int x, int z, byte[] raw) throws IOException {
        RegionBridge bridge = backend.acquire(type, world.resolve(type.dirName()), 0, 0, false);
        try {
            bridge.write(x, z, backend.encoder(type).encode(raw, 0, raw.length));
        } finally {
            backend.release(bridge);
        }
    }

    private byte[] read(int x, int z) throws IOException {
        RegionBridge bridge = backend.acquire(CHUNK, world.resolve("region"), 0, 0, false);
        try {
            return readAll(Objects.requireNonNull(bridge.openRead(x, z)));
        } finally {
            backend.release(bridge);
        }
    }

    private static CompoundTag nbt(byte[] raw) throws IOException {
        return NbtIo.readNamedRoot(new DataInputStream(new ByteArrayInputStream(raw)));
    }

    private void assertHolds(int x, int z, byte[] raw) throws IOException {
        assertThat(NbtEquality.semanticEquals(nbt(read(x, z)), nbt(raw))).as("chunk %d, %d", x, z).isTrue();
    }

    @Test
    void onlyColdChunksGetTheDenseCodecAndKeepTheirTime() throws IOException {
        for (int x = 0; x < 6; x++) {
            write(CHUNK, x, 0, Terrain.chunk(x, 0));
        }
        write(StorageType.POI, 0, 0, Terrain.chunk(9, 9));
        now.addAndGet(WEEK.toSeconds() - 1);
        write(CHUNK, 2, 0, Terrain.chunk(2, 50)); // changed lately
        long before = Files.size(file("r.0.0.strata"));
        now.addAndGet(1);

        recompressor(settings(true, false)).pass();

        for (int x = 0; x < 6; x++) {
            ChunkEntry entry = entryOnDisk(file("r.0.0.strata"), 0, 0, x, 0);
            assertThat(entry.codec()).as("chunk %d", x).isEqualTo(x == 2 ? CodecId.ZSTD : CodecId.DENSE);
            assertThat(entry.timestamp()).isEqualTo((int) (x == 2 ? NOW + WEEK.toSeconds() - 1 : NOW));
            assertHolds(x, 0, Terrain.chunk(x, x == 2 ? 50 : 0));
        }
        assertThat(entryOnDisk(world.resolve("poi/r.0.0.strata"), 0, 0, 0, 0).codec()).isEqualTo(CodecId.ZSTD);
        WorldMetrics.Snapshot metrics = backend.metrics().snapshot();
        assertThat(metrics.recompressed()).isEqualTo(5);
        assertThat(metrics.recompressedTo()).isPositive().isLessThan(metrics.recompressedFrom());
        assertThat(metrics.written()).as("not a save of the server").isEqualTo(8);
        assertThat(before).isPositive();
        assertThat(log.messages(Level.WARNING)).isEmpty();

        // the rest becomes cold later, although nobody has touched the file since
        now.addAndGet(WEEK.toSeconds());
        recompressor.pass();
        assertThat(entryOnDisk(file("r.0.0.strata"), 0, 0, 2, 0).codec()).isEqualTo(CodecId.DENSE);
        assertHolds(2, 0, Terrain.chunk(2, 50));
    }

    @Test
    void aRegionThatHasGarbageEnoughIsCompacted() throws IOException {
        backend.closeAll();
        backend = new WorldBackend(world, config(Mode.LAZY, CorruptChunkPolicy.QUARANTINE, 0.25, 1), log.logger(),
                new FakeShutdown(), now::get);
        for (int x = 0; x < 8; x++) {
            write(CHUNK, x, 0, Terrain.chunk(x, 0));
        }
        long before = Files.size(file("r.0.0.strata"));
        now.addAndGet(WEEK.toSeconds());

        recompressor(settings(true, false)).pass();

        assertThat(Files.size(file("r.0.0.strata"))).isLessThan(before);
        for (int x = 0; x < 8; x++) {
            assertHolds(x, 0, Terrain.chunk(x, 0));
        }
    }

    @Test
    void whatTheServerWritesOrDeletesInTheMeantimeWins() throws IOException {
        byte[] old = Terrain.chunk(0, 0);
        write(CHUNK, 0, 0, old);
        write(CHUNK, 1, 0, old);
        RegionBridge bridge = backend.acquire(CHUNK, world.resolve("region"), 0, 0, false);
        try {
            RegionBridge.StoredRecord first = Objects.requireNonNull(bridge.readStored(0, 0));
            RegionBridge.StoredRecord second = Objects.requireNonNull(bridge.readStored(1, 0));
            EncodedChunk dense = ChunkCodec.denser(first.chunk(), backend.dictionaries(), OptionalLong.empty())
                    .orElseThrow();
            write(CHUNK, 0, 0, Terrain.chunk(0, 7));
            bridge.delete(1, 0);

            assertThat(bridge.replace(0, 0, first, dense)).isFalse();
            assertThat(bridge.replace(1, 0, second, dense)).isFalse();

            assertThat(bridge.readStored(1, 0)).isNull();
            assertThat(bridge.replace(0, 0, Objects.requireNonNull(bridge.readStored(0, 0)), ChunkCodec
                    .encodeDense(Terrain.chunk(0, 7), OptionalLong.empty()).orElseThrow())).isTrue();
        } finally {
            backend.release(bridge);
        }
        assertHolds(0, 0, Terrain.chunk(0, 7));
    }

    /** Writes and recompresses at the same time, through the thread, and compares every chunk in the end. */
    @Test
    void nothingIsLostWhileTheServerWrites() throws Exception {
        for (int i = 0; i < 40; i++) {
            write(CHUNK, i % 8, i / 8, Terrain.chunk(i, 0));
        }
        Recompressor r = recompressor(new Recompression(true, Duration.ZERO, 100, 40, false));
        Thread passes = new Thread(() -> {
            for (int i = 0; i < 5; i++) {
                r.pass();
            }
        });
        passes.start();
        int[] latest = new int[40];
        for (int round = 1; round <= 20; round++) {
            for (int i = round % 3; i < 40; i += 3) {
                write(CHUNK, i % 8, i / 8, Terrain.chunk(i, round));
                latest[i] = round;
            }
        }
        passes.join();

        assertThat(backend.metrics().snapshot().recompressed()).isPositive();
        for (int i = 0; i < 40; i++) {
            assertHolds(i % 8, i / 8, Terrain.chunk(i, latest[i]));
        }
        assertThat(log.messages(Level.WARNING)).isEmpty();
    }

    private void writeMca() throws IOException {
        Files.createDirectories(world.resolve("region"));
        AnvilRegionWriter writer = AnvilRegionWriter.create(file("r.0.0.mca"));
        for (int x = 0; x < 5; x++) {
            writer.write(x, 0, Terrain.chunk(x, 0), 1000 + x);
        }
        writer.close();
    }

    @Test
    void convertMcaMovesWhatTheServerHasNotWrittenYet() throws IOException {
        writeMca();
        write(CHUNK, 1, 0, Terrain.chunk(1, 60));
        RegionBridge bridge = backend.acquire(CHUNK, world.resolve("region"), 0, 0, false);
        bridge.delete(2, 0);
        backend.release(bridge);

        recompressor(settings(true, true)).pass();

        assertThat(file("r.0.0.mca")).as("Strata has everything").doesNotExist();
        try (RegionContainer container = RegionContainer.openReadOnly(file("r.0.0.strata"), 0, 0)) {
            assertThat(container.presentIndexes().toArray()).containsExactly(0, 1, 3, 4);
            assertThat(container.entry(3, 0).orElseThrow().timestamp()).isEqualTo(1003);
            assertThat(container.entry(3, 0).orElseThrow().codec()).as("old enough").isEqualTo(CodecId.DENSE);
            assertThat(container.entry(1, 0).orElseThrow().codec()).isEqualTo(CodecId.ZSTD);
        }
        assertHolds(1, 0, Terrain.chunk(1, 60));
        assertHolds(4, 0, Terrain.chunk(4, 0));
        assertThat(backend.metrics().snapshot().imported()).isEqualTo(3);
    }

    @Test
    void mcaFilesAreLeftAloneUnlessAskedFor() throws IOException {
        writeMca();
        byte[] before = Files.readAllBytes(file("r.0.0.mca"));

        recompressor(settings(true, false)).pass();

        assertThat(Files.readAllBytes(file("r.0.0.mca"))).isEqualTo(before);
        assertThat(file("r.0.0.strata")).doesNotExist();
    }

    @Test
    void aDamagedChunkIsReportedOnceAndLeft() throws IOException {
        write(CHUNK, 0, 0, Terrain.chunk(0, 0));
        write(CHUNK, 1, 0, Terrain.chunk(1, 0));
        ChunkEntry damaged = entryOnDisk(file("r.0.0.strata"), 0, 0, 0, 0);
        corruptBody(file("r.0.0.strata"), damaged);
        now.addAndGet(WEEK.toSeconds());

        recompressor(settings(true, false)).pass();
        recompressor.pass();

        assertThat(log.messages(Level.WARNING)).filteredOn(m -> m.startsWith("Background recompression")).singleElement()
                .satisfies(m -> assertThat(m).contains("r.0.0.strata").contains("chunk (0, 0)"));
        assertThat(entryOnDisk(file("r.0.0.strata"), 0, 0, 1, 0).codec()).isEqualTo(CodecId.DENSE);
        assertHolds(1, 0, Terrain.chunk(1, 0));
    }

    // --- what the review of the recompression found ------------------------------------------------------------------

    private RegionBridge acquire(boolean sync) throws IOException {
        return backend.acquire(CHUNK, world.resolve("region"), 0, 0, sync);
    }

    private long quarantined() throws IOException {
        Path dir = world.resolve("strata/quarantine");
        if (!Files.isDirectory(dir)) {
            return 0;
        }
        try (Stream<Path> files = Files.list(dir)) {
            return files.filter(p -> p.toString().endsWith(".rec")).count();
        }
    }

    /**
     * The server could not read a chunk for a moment, so Paper has generated it anew and will save that later. The
     * record must still be recognised as the one that failed then, or it is overwritten without a copy.
     */
    @Test
    void aChunkThatTheServerFailedToReadStaysAsItIsForTheQuarantine() throws IOException {
        write(CHUNK, 0, 0, Terrain.chunk(0, 0));
        write(CHUNK, 1, 0, Terrain.chunk(1, 0));
        now.addAndGet(WEEK.toSeconds());
        RegionBridge bridge = acquire(false);
        try {
            RegionBridge.StoredRecord readBefore = Objects.requireNonNull(bridge.readStored(0, 0));
            Thread.currentThread().interrupt(); // closes the channel under the read, as a failing disk would fail it
            assertThatThrownBy(() -> bridge.openRead(0, 0)).isInstanceOf(IOException.class);
            assertThat(Thread.interrupted()).isTrue();

            recompressor(settings(true, false)).pass();

            assertThat(entryOnDisk(file("r.0.0.strata"), 0, 0, 0, 0).codec()).isEqualTo(CodecId.ZSTD);
            assertThat(entryOnDisk(file("r.0.0.strata"), 0, 0, 1, 0).codec()).isEqualTo(CodecId.DENSE);
            assertThat(bridge.replace(0, 0, readBefore, readBefore.chunk())).as("failed since it was read").isFalse();
            write(CHUNK, 0, 0, Terrain.chunk(77, 77));
        } finally {
            backend.release(bridge);
        }
        assertThat(quarantined()).isEqualTo(1);
    }

    @Test
    void aChunkThatDoesNotDecodeIsRememberedForTheQuarantineAndTriedOnce() throws IOException {
        RegionBridge bridge = acquire(false);
        try {
            bridge.write(0, 0, TestSupport.undecodableZstdChunk());
            now.addAndGet(WEEK.toSeconds());

            recompressor(settings(true, false)).pass();
            write(CHUNK, 5, 5, Terrain.chunk(5, 5)); // the file has changed, so it is looked at again
            recompressor.pass();

            assertThat(log.messages(Level.WARNING)).filteredOn(m -> m.startsWith("Background recompression")).hasSize(1);
            assertThat(quarantined()).isZero();
            write(CHUNK, 0, 0, Terrain.chunk(0, 0));
        } finally {
            backend.release(bridge);
        }
        assertThat(quarantined()).isEqualTo(1);
    }

    /** The default settings compact from 256 KiB of garbage on; a small region never has that much. */
    @Test
    void aSmallRegionIsCompactedToo() throws IOException {
        for (int x = 0; x < 8; x++) {
            write(CHUNK, x, 0, Terrain.chunk(x, 0));
        }
        long before = Files.size(file("r.0.0.strata"));
        now.addAndGet(WEEK.toSeconds());

        recompressor(settings(true, false)).pass();

        assertThat(Files.size(file("r.0.0.strata"))).isLessThan(before);
    }

    @Test
    void aChunkWrittenWhileThePassIsInItsRegionIsNotForgotten() throws Exception {
        for (int x = 0; x < 6; x++) {
            write(CHUNK, x, 0, Terrain.chunk(x, 0));
        }
        now.addAndGet(WEEK.toSeconds());
        Recompressor r = recompressor(settings(true, false));
        Thread pass = new Thread(r::pass);
        pass.start();
        while (backend.metrics().snapshot().recompressed() < 2) {
            Thread.onSpinWait();
        }
        write(CHUNK, 0, 0, Terrain.chunk(0, 5));
        pass.join();
        r.pass();
        now.addAndGet(WEEK.toSeconds());

        r.pass();

        assertThat(entryOnDisk(file("r.0.0.strata"), 0, 0, 0, 0).codec()).isEqualTo(CodecId.DENSE);
        assertHolds(0, 0, Terrain.chunk(0, 5));
    }

    @Test
    void theServersOwnWritesAreForcedToDiskOnlyIfTheServerAsksForThat() throws IOException {
        RegionBridge ours = acquire(false);
        try {
            write(CHUNK, 0, 0, Terrain.chunk(0, 0));
            ours.flush();
            assertThat(appendsForced()).isFalse();
            backend.release(acquire(true));
            ours.flush();
            write(CHUNK, 1, 0, Terrain.chunk(1, 0));
            ours.flush();
            assertThat(appendsForced()).isTrue();
        } finally {
            backend.release(ours);
        }
    }

    /** Bit 0 of the flags in the file header. */
    private boolean appendsForced() throws IOException {
        return (Files.readAllBytes(file("r.0.0.strata"))[11] & 1) != 0;
    }

    @Test
    void aNearlyFullDiskIsLeftToTheServer() throws IOException {
        write(CHUNK, 0, 0, Terrain.chunk(0, 0));
        now.addAndGet(WEEK.toSeconds());
        AtomicLong free = new AtomicLong(Recompressor.SPARE_BYTES);
        recompressor = new Recompressor(settings(true, false), () -> mspt, now::get, log.logger(), folder -> free.get());
        recompressor.add(backend, world, OptionalLong.of(1));

        recompressor.pass();
        recompressor.pass();

        assertThat(entryOnDisk(file("r.0.0.strata"), 0, 0, 0, 0).codec()).isEqualTo(CodecId.ZSTD);
        assertThat(log.messages(Level.WARNING)).singleElement().asString().contains("only 1024 MiB are free");

        free.set(2 * Recompressor.SPARE_BYTES);
        recompressor.pass();
        assertThat(entryOnDisk(file("r.0.0.strata"), 0, 0, 0, 0).codec()).isEqualTo(CodecId.DENSE);
    }

    private void write(Path dimension, int regionX) throws IOException {
        RegionBridge bridge = backend.acquire(CHUNK, dimension.resolve("region"), regionX, 0, false);
        try {
            byte[] raw = Terrain.chunk(regionX * 32, 0);
            bridge.write(0, 0, backend.encoder(CHUNK).encode(raw, 0, raw.length));
        } finally {
            backend.release(bridge);
        }
    }

    private static CodecId codec(Path dimension, int regionX) throws IOException {
        Path file = dimension.resolve("region").resolve("r." + regionX + ".0.strata");
        return Objects.requireNonNull(entryOnDisk(file, regionX, 0, 0, 0).codec());
    }

    /** The other world may be on another disk. */
    @Test
    void aFullDiskHoldsUpOnlyWhatIsOnIt() throws IOException {
        Path other = world.resolve("dimensions/a/b");
        write(world, 0);
        write(other, 0);
        now.addAndGet(WEEK.toSeconds());
        recompressor = new Recompressor(settings(true, false), () -> mspt, now::get, log.logger(),
                folder -> folder.startsWith(other) ? 1L << 40 : 1L << 20);
        recompressor.add(backend, world, OptionalLong.of(1));
        recompressor.add(backend, other, OptionalLong.of(1));

        recompressor.pass();
        recompressor.pass();

        assertThat(codec(world, 0)).isEqualTo(CodecId.ZSTD);
        assertThat(codec(other, 0)).isEqualTo(CodecId.DENSE);
        assertThat(log.messages(Level.WARNING)).singleElement().asString().contains("only 1 MiB are free");
    }

    /** Whether it is the disk or only this region: the others get their turn, and the pauses get longer. */
    @Test
    void aRegionThatCannotBeWrittenHoldsUpNoOther() throws IOException {
        Path other = world.resolve("dimensions/a/b");
        write(world, 0);
        write(world, 1);
        write(world, 2);
        write(other, 0);
        now.addAndGet(WEEK.toSeconds());
        RegionBridge open = acquire(false); // opening it would remove what is in the way of the compaction
        Path inTheWay = world.resolve("region/r.0.0.strata.compact.tmp/folder");
        Files.createDirectories(inTheWay);
        Recompressor r = recompressor(settings(true, false));
        r.add(backend, other, OptionalLong.of(1));

        r.pass();
        assertThat(codec(other, 0)).isEqualTo(CodecId.DENSE);
        assertThat(codec(world, 1)).isEqualTo(CodecId.ZSTD);
        assertThat(log.messages(Level.WARNING)).hasSize(1);

        r.pass(); // rests in this folder
        assertThat(codec(world, 1)).isEqualTo(CodecId.ZSTD);

        r.pass(); // begins behind the region that failed, which then fails again
        assertThat(codec(world, 1)).isEqualTo(CodecId.DENSE);
        assertThat(codec(world, 2)).isEqualTo(CodecId.DENSE);
        assertThat(log.messages(Level.WARNING)).hasSize(2)
                .allSatisfy(warning -> assertThat(warning).contains("r.0.0.strata failed; this folder has to wait"));

        Files.delete(inTheWay);
        Files.delete(inTheWay.getParent());
        long before = Files.size(file("r.0.0.strata"));
        for (int pass = 0; pass < 3; pass++) {
            r.pass();
            assertThat(Files.size(file("r.0.0.strata"))).isEqualTo(before);
        }
        r.pass();
        assertThat(Files.size(file("r.0.0.strata"))).isLessThan(before);
        assertThat(log.messages(Level.WARNING)).hasSize(2);
        backend.release(open);
    }

    /** Paper opens a region while it holds the lock of the whole folder. */
    @Test
    void openingARegionDoesNotWaitForTheWorkOnIt() throws Exception {
        write(CHUNK, 0, 0, Terrain.chunk(0, 0));
        RegionBridge ours = acquire(false);
        try {
            CountDownLatch locked = new CountDownLatch(1);
            CountDownLatch opened = new CountDownLatch(1);
            Thread worker = new Thread(() -> {
                synchronized (ours) { // as a compaction does
                    locked.countDown();
                    try {
                        opened.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            });
            worker.start();
            locked.await();
            CompletableFuture<RegionBridge> theirs = CompletableFuture.supplyAsync(() -> {
                try {
                    return acquire(true);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }, OWN_THREAD);
            try {
                assertThat(theirs.get(20, TimeUnit.SECONDS)).isSameAs(ours);
            } finally {
                opened.countDown();
                worker.join();
                backend.release(theirs.get());
            }
        } finally {
            backend.release(ours);
        }
    }

    /**
     * Slot (0, 0) of the header still points to an old version of its chunk, and slot (1, 0) to where the newer one is,
     * which shows only when that is read. The .mca must stay, and the old version must not be stored as the chunk.
     */
    @Test
    void anMcaFileWithADamagedHeaderIsNotConverted() throws IOException {
        Files.createDirectories(world.resolve("region"));
        Path mca = file("r.0.0.mca");
        try (AnvilRegionWriter writer = AnvilRegionWriter.create(mca)) {
            writer.write(0, 0, marked(0, 0, "old", 100), 1000);
            writer.write(1, 0, marked(0, 0, "new", 200), 1001);
            writer.write(2, 0, marked(1, 0, "other", 150), 1002);
        }
        try (FileChannel channel = FileChannel.open(mca, StandardOpenOption.WRITE)) {
            channel.write(ByteBuffer.allocate(4), 4 * 2); // nothing points to chunk (1, 0) any more
        }
        byte[] before = Files.readAllBytes(mca);

        recompressor(settings(true, true)).pass();
        recompressor.pass();

        assertThat(Files.readAllBytes(mca)).isEqualTo(before);
        assertThat(file("r.0.0.strata")).doesNotExist();
        assertThat(log.messages(Level.WARNING)).singleElement().asString()
                .contains("r.0.0.mca").contains("strata-cli convert");
    }

    private static byte[] marked(int x, int z, String marker, long lastUpdate) throws IOException {
        CompoundTag root = nbt(Terrain.chunk(x, z));
        root.put("LastUpdate", new NumericTags.LongTag(lastUpdate));
        root.put("Marker", new StringTag(marker));
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        NbtIo.writeNamedRoot(new DataOutputStream(bytes), "", root);
        return bytes.toByteArray();
    }

    @Test
    void aRegionOfANewerVersionStopsTheServerAndStaysAsItIs() throws IOException {
        write(CHUNK, 0, 0, Terrain.chunk(0, 0));
        Path file = file("r.0.0.strata");
        byte[] bytes = Files.readAllBytes(file);
        bytes[8] = 0;
        bytes[9] = 2; // the format version, and its checksum below
        CRC32C crc = new CRC32C();
        crc.update(bytes, 0, 60);
        ByteBuffer.wrap(bytes).putInt(60, (int) crc.getValue());
        Files.write(file, bytes);
        FakeShutdown shutdown = new FakeShutdown();
        backend = new WorldBackend(world, config(Mode.LAZY), log.logger(), shutdown, now::get);

        assertThatThrownBy(() -> acquire(false)).isInstanceOf(IOException.class);
        assertThatThrownBy(() -> acquire(false)).isInstanceOf(IOException.class);

        assertThat(shutdown.reasons).singleElement().asString().contains("newer version of Strata").contains("r.0.0");
        assertThat(Files.readAllBytes(file)).isEqualTo(bytes);
    }

    @Test
    void theThreadPausesWhileTheServerIsBusyAndStopsAtOnce() throws Exception {
        write(CHUNK, 0, 0, Terrain.chunk(0, 0));
        now.addAndGet(WEEK.toSeconds());
        mspt = 60;
        Recompressor r = recompressor(settings(true, false));
        Thread pass = new Thread(r::pass);
        pass.start();
        while (!r.describe().contains("busy")) {
            Thread.sleep(5);
        }
        assertThat(r.describe()).isEqualTo("paused: the server is busy (60.0 ms per tick)");

        r.remove(world); // a world that is unloaded

        assertThat(backend.openRegions()).isZero();
        pass.join();
        assertThat(entryOnDisk(file("r.0.0.strata"), 0, 0, 0, 0).codec()).isEqualTo(CodecId.ZSTD);
    }

    @Test
    void startAndStop() throws InterruptedException {
        Recompressor off = new Recompressor(settings(false, false), () -> mspt, now::get, log.logger());
        off.start();
        assertThat(off.describe()).isEqualTo("off");
        off.stop();

        Recompressor on = recompressor(settings(true, false));
        on.start();
        on.start();
        assertThat(on.describe()).isEqualTo("starts a minute after the server");
        List<Thread> threads = Thread.getAllStackTraces().keySet().stream()
                .filter(t -> t.getName().equals("Strata recompression")).toList();
        assertThat(threads).hasSize(1);
        on.stop();
        threads.getFirst().join(10_000); // it uses no file any more, but may need a moment to end
        assertThat(threads.getFirst().isAlive()).isFalse();
    }
}
