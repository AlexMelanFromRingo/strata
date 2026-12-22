package org.alex_melan.strata.plugin;

import static org.alex_melan.strata.plugin.TestSupport.NOW;
import static org.alex_melan.strata.plugin.TestSupport.config;
import static org.alex_melan.strata.plugin.TestSupport.corruptBody;
import static org.alex_melan.strata.plugin.TestSupport.entryOnDisk;
import static org.alex_melan.strata.plugin.TestSupport.readAll;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;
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
    void startAndStop() {
        Recompressor off = new Recompressor(settings(false, false), () -> mspt, now::get, log.logger());
        off.start();
        assertThat(off.describe()).isEqualTo("off");
        off.stop();

        Recompressor on = recompressor(settings(true, false));
        on.start();
        on.start();
        assertThat(on.describe()).isEqualTo("starts soon");
        on.stop();
        assertThat(Thread.getAllStackTraces().keySet()).noneMatch(t -> t.getName().equals("Strata recompression"));
    }
}
