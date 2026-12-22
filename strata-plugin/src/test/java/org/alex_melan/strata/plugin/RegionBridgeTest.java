package org.alex_melan.strata.plugin;

import static org.alex_melan.strata.plugin.TestSupport.NOW;
import static org.alex_melan.strata.plugin.TestSupport.config;
import static org.alex_melan.strata.plugin.TestSupport.corruptBody;
import static org.alex_melan.strata.plugin.TestSupport.entryOnDisk;
import static org.alex_melan.strata.plugin.TestSupport.envelope;
import static org.alex_melan.strata.plugin.TestSupport.missingDictionaryChunk;
import static org.alex_melan.strata.plugin.TestSupport.noise;
import static org.alex_melan.strata.plugin.TestSupport.payload;
import static org.alex_melan.strata.plugin.TestSupport.rawEnvelope;
import static org.alex_melan.strata.plugin.TestSupport.readAll;
import static org.alex_melan.strata.plugin.TestSupport.recordBytes;
import static org.alex_melan.strata.plugin.TestSupport.undecodableZstdChunk;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.logging.Level;
import java.util.stream.Stream;
import org.alex_melan.strata.format.StorageType;
import org.alex_melan.strata.format.anvil.AnvilRegionReader;
import org.alex_melan.strata.format.anvil.AnvilRegionWriter;
import org.alex_melan.strata.format.container.ChunkEntry;
import org.alex_melan.strata.format.container.RegionContainer;
import org.alex_melan.strata.format.nbt.CompoundTag;
import org.alex_melan.strata.format.nbt.NbtIo;
import org.alex_melan.strata.format.nbt.NumericTags.IntTag;
import org.alex_melan.strata.format.testutil.TestFiles;
import org.alex_melan.strata.plugin.TestSupport.CapturedLog;
import org.alex_melan.strata.plugin.TestSupport.FakeShutdown;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RegionBridgeTest {

    private static final StorageType CHUNK = StorageType.CHUNK;

    @TempDir
    Path world;

    private final CapturedLog log = new CapturedLog();
    private final FakeShutdown shutdown = new FakeShutdown();
    private WorldBackend backend;

    private Path regionDir() throws IOException {
        return Files.createDirectories(world.resolve("region"));
    }

    private Path strataFile() throws IOException {
        return regionDir().resolve("r.0.0.strata");
    }

    private Path mcaFile() throws IOException {
        return regionDir().resolve("r.0.0.mca");
    }

    private WorldBackend backend(StrataConfig config) throws IOException {
        backend = new WorldBackend(world, config, log.logger(), shutdown, () -> NOW);
        return backend;
    }

    private RegionBridge open(Mode mode) throws IOException {
        if (backend == null) {
            backend(config(mode));
        }
        return backend.acquire(CHUNK, regionDir(), 0, 0, false);
    }

    @AfterEach
    void releaseEverything() throws IOException {
        if (backend != null) {
            backend.closeAll();
        }
    }

    /** Writes chunks A=(1,1) and B=(2,2) (A spills into an .mcc file) into r.0.0.mca as vanilla would. */
    private byte[][] writeMca() throws IOException {
        byte[] a = noise(1, 1_200_000); // > 1 MiB compressed: stored in c.1.1.mcc
        byte[] b = payload(2, 4000);
        AnvilRegionWriter writer = AnvilRegionWriter.create(mcaFile());
        try {
            writer.write(1, 1, a, 111);
            writer.write(2, 2, b, 222);
            writer.close();
        } catch (Throwable t) {
            writer.abort();
            throw t;
        }
        assertThat(regionDir().resolve("c.1.1.mcc")).exists();
        return new byte[][] {a, b};
    }

    /** Writes a chunk at (lx, lz) and another one after it, closes, and corrupts the first record's body on disk. */
    private ChunkEntry writeThenCorrupt(int lx, int lz) throws IOException {
        RegionBridge bridge = open(Mode.LAZY);
        bridge.writeEnvelope(lx, lz, rawEnvelope(payload(10, 3000)));
        bridge.writeEnvelope(31, 31, rawEnvelope(payload(11, 3000))); // an intact record follows: middle corruption
        backend.release(bridge);
        ChunkEntry entry = entryOnDisk(strataFile(), 0, 0, lx, lz);
        corruptBody(strataFile(), entry);
        return entry;
    }

    private List<Path> quarantined(String glob) throws IOException {
        Path dir = world.resolve("strata").resolve("quarantine");
        if (Files.notExists(dir)) {
            return List.of();
        }
        try (Stream<Path> files = Files.list(dir)) {
            return files.filter(p -> p.getFileSystem().getPathMatcher("glob:" + glob).matches(p.getFileName()))
                    .sorted()
                    .toList();
        }
    }

    @Test
    void readIsLazyUntilFirstByte() throws IOException {
        RegionBridge bridge = open(Mode.LAZY);
        byte[] raw = payload(1, 5000);
        bridge.writeEnvelope(3, 4, envelope(backend.encoder(CHUNK).encode(raw, 0, raw.length)));
        long decodesBefore = backend.metrics().snapshot().decodes();

        InputStream in = bridge.openRead(3, 4);

        assertThat(in).isNotNull();
        assertThat(backend.metrics().snapshot().decodes()).isEqualTo(decodesBefore);
        assertThat(in.read()).isEqualTo(raw[0] & 0xFF);
        assertThat(backend.metrics().snapshot().decodes()).isEqualTo(decodesBefore + 1);
        byte[] rest = readAll(in);
        assertThat(rest).isEqualTo(java.util.Arrays.copyOfRange(raw, 1, raw.length));
        assertThat(backend.metrics().snapshot().read()).isEqualTo(1);
    }

    @Test
    void corruptRecordThrowsNeverNull() throws IOException {
        writeThenCorrupt(5, 6);
        RegionBridge bridge = open(Mode.LAZY);

        assertThat(bridge.has(5, 6)).isTrue();
        assertThatThrownBy(() -> bridge.openRead(5, 6).read()).isInstanceOf(IOException.class);
        assertThatThrownBy(() -> bridge.openRead(5, 6)).isInstanceOf(IOException.class); // and again: never null
        assertThat(backend.metrics().snapshot().errors()).isEqualTo(2);
        assertThat(log.messages(Level.SEVERE)).isNotEmpty();
    }

    @Test
    void undecodableSlotIsQuarantinedBeforeOverwrite() throws IOException {
        ChunkEntry entry = writeThenCorrupt(5, 6);
        byte[] original = recordBytes(strataFile(), entry);
        RegionBridge bridge = open(Mode.LAZY);
        assertThatThrownBy(() -> bridge.openRead(5, 6).read()).isInstanceOf(IOException.class);

        byte[] fresh = payload(12, 2500);
        bridge.writeEnvelope(5, 6, rawEnvelope(fresh));

        int index = 6 * 32 + 5;
        List<Path> rec = quarantined("region-r.0.0-" + index + "-*.rec");
        assertThat(rec).hasSize(1);
        assertThat(Files.readAllBytes(rec.get(0))).isEqualTo(original);
        Path txt = rec.get(0).resolveSibling(rec.get(0).getFileName().toString().replace(".rec", ".txt"));
        assertThat(Files.readString(txt)).contains("checksum").contains("r.0.0.strata").contains("(5, 6)");
        assertThat(readAll(bridge.openRead(5, 6))).isEqualTo(fresh);
        assertThat(backend.metrics().snapshot().quarantined()).isEqualTo(1);

        // Only the first overwrite quarantines: the slot holds good data now.
        bridge.writeEnvelope(5, 6, rawEnvelope(payload(13, 2500)));
        assertThat(quarantined("*.rec")).hasSize(1);
    }

    @Test
    void quarantineFilesAreTheOnesRestoreQuarantineReads() throws IOException {
        ChunkEntry entry = writeThenCorrupt(5, 6);
        open(Mode.LAZY).delete(5, 6);

        // The patterns of strata-cli restore-quarantine (QuarantinedRecord): changing them orphans existing files
        Path rec = quarantined("*.rec").getFirst();
        assertThat(rec.getFileName().toString())
                .matches("(region|entities|poi)-r\\.(-?\\d{1,9})\\.(-?\\d{1,9})-(\\d{1,4})-\\d+(-\\d+)?\\.rec");
        String text = Files.readString(rec.resolveSibling(rec.getFileName().toString().replace(".rec", ".txt")));
        assertThat(text).containsPattern("(?m)^file: " + java.util.regex.Pattern.quote(
                strataFile().toRealPath().toString()) + "$");
        java.util.regex.Matcher written = java.util.regex.Pattern
                .compile("(?m)^codec: .*, written at: (\\S+)$").matcher(text);
        assertThat(written.find()).isTrue();
        assertThat(java.time.Instant.parse(written.group(1)).getEpochSecond()).isEqualTo(entry.timestamp());
    }

    @Test
    void corruptedSlotIsQuarantinedEvenWithoutARead() throws IOException {
        ChunkEntry entry = writeThenCorrupt(7, 7);
        byte[] original = recordBytes(strataFile(), entry);
        // A damaged checkpoint makes the next open scan every record before it, which finds the damaged one in the
        // middle: bit rot, since it lies before the checkpoint the file header points to (ruling R23).
        byte[] file = Files.readAllBytes(strataFile());
        breakCheckpoint(file);
        Files.write(strataFile(), file);
        backend.closeAll();
        backend = null; // a fresh world backend: no read failure is remembered anywhere

        RegionBridge bridge = open(Mode.LAZY);
        assertThat(bridge.entry(7, 7).orElseThrow().corrupted()).isTrue();
        bridge.delete(7, 7);

        assertThat(quarantined("region-r.0.0-" + (7 * 32 + 7) + "-*.rec"))
                .singleElement()
                .satisfies(p -> assertThat(Files.readAllBytes(p)).isEqualTo(original));
        assertThat(bridge.openRead(7, 7)).isNull();
    }

    @Test
    void damageNobodyHasReadIsNoticedAndQuarantinedWhenTheSlotIsReplaced() throws IOException {
        // the index is intact (the checkpoint is), so only the record's own checksum can tell
        ChunkEntry entry = writeThenCorrupt(5, 6);
        byte[] original = recordBytes(strataFile(), entry);
        backend.closeAll();
        backend = null;
        RegionBridge bridge = open(Mode.LAZY);
        assertThat(bridge.entry(5, 6).orElseThrow().corrupted()).isFalse(); // nothing known yet

        bridge.writeEnvelope(5, 6, rawEnvelope(payload(12, 2500)));

        assertThat(quarantined("region-r.0.0-" + (6 * 32 + 5) + "-*.rec")).singleElement()
                .satisfies(p -> assertThat(Files.readAllBytes(p)).isEqualTo(original));
        assertThat(quarantined("*.txt")).singleElement()
                .satisfies(p -> assertThat(Files.readString(p)).contains("noticed only when it was about to be"));
        bridge.writeEnvelope(31, 31, rawEnvelope(payload(14, 100))); // intact, read or not: nothing to keep
        assertThat(quarantined("*.rec")).hasSize(1);
    }

    @Test
    void aDecodingFailureThatComesAfterTheSlotWasRewrittenIsReported() throws IOException {
        RegionBridge bridge = open(Mode.LAZY);
        bridge.writeEnvelope(4, 4, envelope(undecodableZstdChunk()));
        InputStream late = bridge.openRead(4, 4); // read by an I/O thread, decoded later on another one
        bridge.writeEnvelope(4, 4, rawEnvelope(payload(4, 100)));

        assertThatThrownBy(late::read).isInstanceOf(IOException.class);

        assertThat(log.messages(Level.SEVERE)).anySatisfy(m -> assertThat(m).contains("(4, 4)")
                .contains("already been written again").contains("could not be quarantined"));
        assertThat(backend.metrics().snapshot().errors()).isEqualTo(1);
        bridge.writeEnvelope(4, 4, rawEnvelope(payload(5, 100))); // the new data is good: no mark was left on it
        assertThat(quarantined("*.rec")).isEmpty();
    }

    @Test
    void aFailedCompactionIsLoggedAndTheWriteStands() throws IOException {
        backend(config(Mode.LAZY, CorruptChunkPolicy.QUARANTINE, 0.0, 1)); // compact on any garbage
        RegionBridge bridge = open(Mode.LAZY);
        bridge.writeEnvelope(1, 1, rawEnvelope(payload(1, 300)));
        Path blocked = Files.createDirectories(regionDir().resolve("r.0.0.strata.compact.tmp/not-empty")).getParent();

        bridge.writeEnvelope(1, 1, rawEnvelope(payload(2, 300)));

        assertThat(log.messages(Level.WARNING)).anySatisfy(m -> assertThat(m).contains("Compaction of")
                .contains("will be retried later"));
        assertThat(readAll(bridge.openRead(1, 1))).isEqualTo(payload(2, 300));
        assertThat(backend.metrics().snapshot().errors()).isZero();

        Files.delete(blocked.resolve("not-empty"));
        Files.delete(blocked);
        bridge.writeEnvelope(1, 1, rawEnvelope(payload(3, 300))); // the retry
        assertThat(log.messages(Level.INFO)).anySatisfy(m -> assertThat(m).startsWith("Compacted"));
        assertThat(readAll(bridge.openRead(1, 1))).isEqualTo(payload(3, 300));
    }

    @Test
    void readersAndWritersOfOneRegionNeverSeeHalfAChunk() throws Exception {
        backend(config(Mode.LAZY, CorruptChunkPolicy.QUARANTINE, 0.2, 20_000)); // compaction happens in between
        RegionBridge bridge = open(Mode.LAZY);
        for (int slot = 0; slot < 4; slot++) {
            bridge.writeEnvelope(slot, 0, rawEnvelope(payload(slot * 1000, 2000)));
        }
        List<java.util.concurrent.Callable<Void>> work = new java.util.ArrayList<>();
        for (int t = 0; t < 4; t++) {
            int slot = t;
            work.add(() -> { // Paper's I/O thread, one writer per chunk
                for (int i = 1; i <= 150; i++) {
                    bridge.writeEnvelope(slot, 0, rawEnvelope(payload(slot * 1000 + i, 2000)));
                }
                return null;
            });
            work.add(() -> { // its readers, and /strata verify
                for (int i = 0; i < 150; i++) {
                    byte[] raw = readAll(bridge.openRead(slot, 0));
                    String text = new String(raw, java.nio.charset.StandardCharsets.US_ASCII);
                    int seed = Integer.parseInt(text.substring("seed=".length(), text.indexOf(';')));
                    assertThat(seed / 1000).isEqualTo(slot);
                    assertThat(raw).isEqualTo(payload(seed, 2000));
                }
                return null;
            });
        }
        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(work.size())) {
            for (var done : pool.invokeAll(work)) {
                done.get();
            }
        }

        assertThat(log.messages(Level.INFO)).anySatisfy(m -> assertThat(m).startsWith("Compacted"));
        assertThat(log.messages(Level.WARNING)).noneMatch(m -> m.contains("r.0.0") || m.contains("Compaction"));
        for (int slot = 0; slot < 4; slot++) {
            assertThat(readAll(bridge.openRead(slot, 0))).isEqualTo(payload(slot * 1000 + 150, 2000));
        }
    }

    @Test
    void aTemporaryFileOfAnotherWriterInTheQuarantineIsLeftAlone() throws IOException {
        writeThenCorrupt(5, 6);
        Path dir = Files.createDirectories(world.resolve("strata/quarantine"));
        Path theirs = Files.writeString(dir.resolve("region-r.0.0-" + (6 * 32 + 5) + "-" + NOW + ".rec.tmp"), "x");
        RegionBridge bridge = open(Mode.LAZY);

        bridge.writeEnvelope(5, 6, rawEnvelope(payload(12, 2500)));

        assertThat(theirs).hasContent("x");
        assertThat(quarantined("*-2.rec")).hasSize(1); // under the next name
    }

    @Test
    void aDamagedTombstoneInTheMiddleIsAPresentCorruptedChunk() throws IOException {
        RegionBridge bridge = open(Mode.LAZY);
        bridge.writeEnvelope(3, 3, rawEnvelope(payload(1, 100)));
        bridge.delete(3, 3);
        bridge.writeEnvelope(31, 31, rawEnvelope(payload(2, 100))); // an intact record follows the tombstone
        backend.closeAll();
        backend = null;
        ChunkEntry tombstone = entryOnDisk(strataFile(), 0, 0, 3, 3);
        assertThat(tombstone.tombstone()).isTrue();
        byte[] file = Files.readAllBytes(strataFile());
        file[Math.toIntExact(tombstone.offset()) + 29] ^= 1; // its body checksum (not covered by the header checksum)
        breakCheckpoint(file); // and the checkpoint, so that the next open scans every record before it (bit rot)
        Files.write(strataFile(), file);
        byte[] damagedRecord = recordBytes(strataFile(), tombstone);

        RegionBridge reopened = open(Mode.LAZY);

        assertThat(reopened.entry(3, 3).orElseThrow().corrupted()).isTrue();
        assertThat(reopened.has(3, 3)).isTrue(); // never "no chunk": that would regenerate it
        assertThatThrownBy(() -> reopened.openRead(3, 3)).isInstanceOf(IOException.class);
        reopened.writeEnvelope(3, 3, rawEnvelope(payload(3, 100)));
        assertThat(quarantined("region-r.0.0-" + (3 * 32 + 3) + "-*.rec"))
                .singleElement()
                .satisfies(p -> assertThat(Files.readAllBytes(p)).isEqualTo(damagedRecord).hasSize(32));
    }

    @Test
    void missingDictionaryThrows() throws IOException {
        RegionBridge bridge = open(Mode.LAZY);
        bridge.writeEnvelope(2, 3, envelope(missingDictionaryChunk(0x7E57D1C7)));

        InputStream in = bridge.openRead(2, 3);
        assertThat(in).isNotNull();
        assertThatThrownBy(in::read).isInstanceOf(IOException.class).hasMessageContaining("dictionary");
        assertThatThrownBy(in::read).isInstanceOf(IOException.class); // stays failed
    }

    @Test
    void missingDictionarySlotIsQuarantinedBeforeDelete() throws IOException {
        RegionBridge bridge = open(Mode.LAZY);
        bridge.writeEnvelope(2, 3, envelope(missingDictionaryChunk(0x7E57D1C7)));
        ChunkEntry entry = bridge.entry(2, 3).orElseThrow();
        bridge.flush();
        byte[] original = recordBytes(strataFile(), entry);
        assertThatThrownBy(() -> bridge.openRead(2, 3).read()).isInstanceOf(IOException.class);

        bridge.delete(2, 3);

        List<Path> rec = quarantined("region-r.0.0-" + (3 * 32 + 2) + "-*.rec");
        assertThat(rec).hasSize(1);
        assertThat(Files.readAllBytes(rec.get(0))).isEqualTo(original);
        Path txt = rec.get(0).resolveSibling(rec.get(0).getFileName().toString().replace(".rec", ".txt"));
        assertThat(Files.readString(txt)).containsIgnoringCase("dictionary").contains("delete");
        assertThat(bridge.openRead(2, 3)).isNull();
        assertThat(bridge.has(2, 3)).isFalse();
    }

    @Test
    void missingDictionaryIsQuarantinedEvenWithoutARead() throws IOException {
        RegionBridge bridge = open(Mode.LAZY);
        bridge.writeEnvelope(2, 3, envelope(missingDictionaryChunk(0x0BADD1C7)));

        bridge.writeEnvelope(2, 3, rawEnvelope(payload(3, 100)));

        assertThat(quarantined("region-r.0.0-" + (3 * 32 + 2) + "-*.rec")).hasSize(1);
    }

    @Test
    void codecErrorIsRememberedAcrossEvictionOfTheRegion() throws IOException {
        RegionBridge bridge = open(Mode.LAZY);
        bridge.writeEnvelope(4, 4, envelope(undecodableZstdChunk()));
        InputStream in = bridge.openRead(4, 4);
        backend.release(bridge); // Paper evicted the region before parsing the data
        assertThat(backend.openRegions()).isZero();
        assertThatThrownBy(in::read).isInstanceOf(IOException.class);

        RegionBridge reopened = open(Mode.LAZY);
        reopened.writeEnvelope(4, 4, rawEnvelope(payload(4, 100))); // the regenerated chunk

        assertThat(quarantined("region-r.0.0-" + (4 * 32 + 4) + "-*.rec")).hasSize(1);
    }

    @Test
    void failedQuarantineBlocksTheOverwrite() throws IOException {
        writeThenCorrupt(5, 6);
        Files.createDirectories(world.resolve("strata"));
        Files.writeString(world.resolve("strata").resolve("quarantine"), "a file where the folder should be");
        RegionBridge bridge = open(Mode.LAZY);
        assertThatThrownBy(() -> bridge.openRead(5, 6)).isInstanceOf(IOException.class);

        assertThatThrownBy(() -> bridge.writeEnvelope(5, 6, rawEnvelope(payload(1, 10))))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("quarantine");
        assertThatThrownBy(() -> bridge.delete(5, 6)).isInstanceOf(IOException.class);
        assertThat(bridge.entry(5, 6).orElseThrow().corrupted()).isTrue(); // the original record is still current
    }

    @Test
    void shutdownPolicyStopsTheServerOnTheFirstUndecodableRead() throws IOException {
        backend(config(Mode.LAZY, CorruptChunkPolicy.SHUTDOWN, 0.25, 262_144));
        RegionBridge bridge = open(Mode.LAZY);
        bridge.writeEnvelope(1, 0, envelope(missingDictionaryChunk(0x11111111)));
        bridge.writeEnvelope(2, 0, envelope(missingDictionaryChunk(0x22222222)));

        assertThatThrownBy(() -> bridge.openRead(1, 0).read()).isInstanceOf(IOException.class);
        assertThatThrownBy(() -> bridge.openRead(2, 0).read()).isInstanceOf(IOException.class);

        assertThat(shutdown.reasons).hasSize(1);
        assertThat(shutdown.reasons.get(0)).contains("r.0.0.strata").contains("on-corrupt-chunk");
    }

    // --- ruling R25: a dictionary that cannot be resolved stops the server, whatever 'on-corrupt-chunk' says ------

    @Test
    void aMissingDictionaryStopsTheServerEvenUnderTheQuarantinePolicy() throws IOException {
        RegionBridge bridge = open(Mode.LAZY); // on-corrupt-chunk: quarantine
        bridge.writeEnvelope(1, 0, envelope(missingDictionaryChunk(0x11111111)));
        bridge.writeEnvelope(2, 0, envelope(missingDictionaryChunk(0x11111111)));

        assertThatThrownBy(() -> bridge.openRead(1, 0).read()).isInstanceOf(IOException.class);
        assertThatThrownBy(() -> bridge.openRead(2, 0).read()).isInstanceOf(IOException.class);

        assertThat(shutdown.reasons).singleElement().satisfies(r -> assertThat(r).contains("11111111")
                .contains("dictionar").contains("on-corrupt-chunk").contains(Path.of("strata/dicts").toString()));
    }

    @Test
    void aCorruptChunkUnderTheQuarantinePolicyDoesNotStopTheServer() throws IOException {
        RegionBridge bridge = open(Mode.LAZY);
        bridge.writeEnvelope(4, 4, envelope(undecodableZstdChunk()));

        assertThatThrownBy(() -> bridge.openRead(4, 4).read()).isInstanceOf(IOException.class);

        assertThat(shutdown.reasons).isEmpty();
    }

    @Test
    void aCommandThatReadsAChunkWithAMissingDictionaryStopsNothing() throws IOException {
        RegionBridge bridge = open(Mode.LAZY);
        bridge.writeEnvelope(1, 0, envelope(missingDictionaryChunk(0x11111111)));

        assertThatThrownBy(() -> bridge.read(1, 0)).isInstanceOf(IOException.class); // /strata export or verify

        assertThat(shutdown.reasons).isEmpty();
    }

    @Test
    void theShutdownPolicySaysWhatActuallyHappens() throws IOException {
        backend(config(Mode.LAZY, CorruptChunkPolicy.SHUTDOWN, 0.25, 262_144));
        RegionBridge bridge = open(Mode.LAZY);
        bridge.writeEnvelope(4, 4, envelope(undecodableZstdChunk()));

        assertThatThrownBy(() -> bridge.openRead(4, 4).read()).isInstanceOf(IOException.class);

        assertThat(shutdown.reasons).singleElement().satisfies(r -> assertThat(r)
                .contains("server is stopped")
                .contains("may be saved")
                .contains(world.resolve("strata").resolve("quarantine").toString())
                .doesNotContain("before the chunk can be regenerated"));
    }

    @Test
    void aDamagedWorldCopyOfABundledDictionaryIsRestoredFromTheBundledOne() throws IOException {
        backend(config(Mode.LAZY)); // copies the bundled default dictionaries into the world
        Path dicts = world.resolve("strata").resolve("dicts");
        Path regionDict;
        try (Stream<Path> files = Files.list(dicts)) {
            regionDict = files.filter(p -> p.getFileName().toString().startsWith("region-")).findFirst().orElseThrow();
        }
        byte[] bundled = Files.readAllBytes(regionDict);
        RegionBridge bridge = open(Mode.LAZY);
        byte[] raw = payload(5, 5000);
        bridge.writeEnvelope(0, 0, envelope(backend.encoder(CHUNK).encode(raw, 0, raw.length)));
        backend.closeAll();
        byte[] damaged = bundled.clone();
        java.util.Arrays.fill(damaged, 8, damaged.length, (byte) 0x5A); // the id stays, the tables do not
        Files.write(regionDict, damaged);

        backend = null;
        RegionBridge reopened = open(Mode.LAZY); // a new world backend: nothing cached

        assertThat(readAll(reopened.openRead(0, 0))).isEqualTo(raw);
        assertThat(regionDict).hasBinaryContent(bundled);
        assertThat(regionDict.resolveSibling(regionDict.getFileName() + ".damaged")).hasBinaryContent(damaged);
        assertThat(log.messages(Level.WARNING)).anySatisfy(m -> assertThat(m).contains(regionDict.toString())
                .contains("damaged"));
        assertThat(shutdown.reasons).isEmpty();
    }

    // --- ruling R23: crash damage skipped when a region opens is logged -------------------------------------------

    @Test
    void crashDamageThatOpeningARegionSkippedIsLoggedAsAWarning() throws IOException {
        RegionBridge bridge = open(Mode.LAZY);
        bridge.writeEnvelope(0, 0, rawEnvelope(payload(1, 300)));
        bridge.flush();
        long hole = Files.size(strataFile());
        bridge.writeEnvelope(1, 0, rawEnvelope(payload(2, 300)));
        bridge.writeEnvelope(2, 0, rawEnvelope(payload(3, 300)));
        byte[] crashed = Files.readAllBytes(strataFile()); // power lost: no close, no checkpoint for these two
        backend.closeAll();
        Files.write(strataFile(), crashed);
        try (java.nio.channels.FileChannel ch = java.nio.channels.FileChannel.open(strataFile(),
                java.nio.file.StandardOpenOption.WRITE)) {
            ch.write(ByteBuffer.allocate(32), hole); // the header of the record of (1, 0)
        }

        backend = null;
        RegionBridge reopened = open(Mode.LAZY);

        assertThat(reopened.openRead(1, 0)).isNull(); // its only version was lost: no chunk, as for a torn append
        assertThat(readAll(reopened.openRead(2, 0))).isEqualTo(payload(3, 300));
        assertThat(log.messages(Level.WARNING)).anySatisfy(m -> assertThat(m).contains("r.0.0.strata")
                .contains(String.valueOf(hole)).contains("1 damaged"));
    }

    // --- minors -----------------------------------------------------------------------------------------------------

    @Test
    void compactionKeepsATombstoneThatCoversAnMccFileNextToTheRegion() throws IOException {
        // R17-c: a .strata tombstone is what makes a leftover c.X.Z.mcc dead data (no .mca lists it any more)
        backend(config(Mode.LAZY, CorruptChunkPolicy.QUARANTINE, 0.0, 1)); // compact on any garbage
        RegionBridge bridge = open(Mode.LAZY);
        Files.write(regionDir().resolve("c.1.1.mcc"), new byte[] {1, 2, 3}); // a crash left it after the .mca went
        bridge.writeEnvelope(1, 1, rawEnvelope(payload(1, 100)));
        bridge.delete(1, 1); // garbage -> compaction right here
        bridge.writeEnvelope(5, 5, rawEnvelope(payload(2, 300)));
        bridge.writeEnvelope(5, 5, rawEnvelope(payload(3, 300))); // garbage -> compaction in the write path
        backend.release(bridge);

        try (RegionContainer c = RegionContainer.openReadOnly(strataFile(), 0, 0)) {
            assertThat(c.entry(1, 1)).hasValueSatisfying(e -> assertThat(e.tombstone()).isTrue());
            assertThat(c.garbageBytes()).isZero();
        }
        assertThat(log.messages(Level.INFO)).anySatisfy(m -> assertThat(m)
                .matches("Compacted region[/\\\\]r\\.0\\.0\\.strata: \\d+ -> \\d+ bytes"));
    }

    @Test
    void withoutVerifyWritesTheMcaIsRetiredOnlyIfTheRecordsThatReplaceItDecode() throws IOException {
        writeMca();
        backend(new StrataConfig(Mode.LAZY, 3, false, 256, 0.25, 262_144, List.of("*"), Compatibility.FINGERPRINT,
                CorruptChunkPolicy.QUARANTINE));
        RegionBridge bridge = open(Mode.LAZY);
        bridge.writeEnvelope(1, 1, rawEnvelope(payload(1, 100)));
        bridge.write(2, 2, undecodableZstdChunk()); // intact on disk, but its data does not decode

        backend.release(bridge);

        assertThat(mcaFile()).as("the only readable copy of (2, 2)").exists();
    }

    @Test
    void aRetirementWarningIsLoggedOncePerRegionAndRun() throws IOException {
        writeMca();
        Files.write(regionDir().resolve("c.3.3.mcc"), new byte[] {1}); // no chunk of the header refers to it
        for (int i = 0; i < 3; i++) {
            RegionBridge bridge = open(Mode.LAZY);
            bridge.writeEnvelope(1, 1, rawEnvelope(payload(i, 100)));
            bridge.writeEnvelope(2, 2, rawEnvelope(payload(i + 10, 100)));
            backend.release(bridge);
        }

        assertThat(log.messages(Level.WARNING)).filteredOn(m -> m.contains("c.3.3.mcc")).hasSize(1);
        assertThat(mcaFile()).exists();
    }

    @Test
    void lazyFallsBackToMcaAndStrataWins() throws IOException {
        byte[][] mca = writeMca();
        RegionBridge bridge = open(Mode.LAZY);

        assertThat(bridge.has(1, 1)).isTrue();
        assertThat(readAll(bridge.openRead(1, 1))).isEqualTo(mca[0]);
        assertThat(readAll(bridge.openRead(2, 2))).isEqualTo(mca[1]);
        assertThat(bridge.openRead(3, 3)).isNull();
        assertThat(bridge.has(3, 3)).isFalse();

        byte[] fresh = payload(7, 800);
        bridge.writeEnvelope(1, 1, rawEnvelope(fresh));
        assertThat(readAll(bridge.openRead(1, 1))).isEqualTo(fresh);

        bridge.delete(2, 2);
        assertThat(bridge.openRead(2, 2)).isNull();
        assertThat(bridge.has(2, 2)).isFalse();
        assertThat(mcaFile()).exists(); // never written by Strata
    }

    @Test
    void unreadableMcaChunkThrowsNeverNull() throws IOException {
        writeMca();
        damageMcaCompressionType(2, 2);
        RegionBridge bridge = open(Mode.LAZY);

        assertThat(bridge.has(2, 2)).isTrue();
        assertThatThrownBy(() -> bridge.openRead(2, 2)).isInstanceOf(IOException.class);
    }

    // --- ruling R26: STRATA_ONLY serves a region whose .mca exists like LAZY ----------------------------------------

    @Test
    void strataOnlyServesARegionWithAnMcaLikeLazyAndWarnsOncePerRegion() throws IOException {
        byte[][] mca = writeMca();
        RegionBridge bridge = open(Mode.STRATA_ONLY);

        assertThat(bridge.has(1, 1)).isTrue(); // never "no chunk" for what only the .mca holds: no regeneration
        assertThat(readAll(bridge.openRead(1, 1))).isEqualTo(mca[0]);
        assertThat(readAll(bridge.openRead(2, 2))).isEqualTo(mca[1]);
        byte[] fresh = payload(7, 800);
        bridge.writeEnvelope(1, 1, rawEnvelope(fresh));
        assertThat(readAll(bridge.openRead(1, 1))).isEqualTo(fresh); // Strata wins
        backend.release(bridge);
        RegionBridge again = open(Mode.STRATA_ONLY); // the region is opened again in the same run
        backend.release(again);

        assertThat(log.messages(Level.WARNING)).filteredOn(m -> m.contains("r.0.0.mca")).singleElement()
                .satisfies(m -> assertThat(m).contains("STRATA_ONLY").contains("strata-cli convert"));
    }

    @Test
    void strataOnlyRetiresTheMcaOnceStrataHoldsEverythingItHad() throws IOException {
        writeMca();
        RegionBridge bridge = open(Mode.STRATA_ONLY);
        bridge.writeEnvelope(1, 1, rawEnvelope(payload(1, 100)));
        bridge.delete(2, 2);

        backend.release(bridge);

        assertThat(mcaFile()).doesNotExist();
        assertThat(regionDir().resolve("c.1.1.mcc")).doesNotExist();
    }

    @Test
    void strataOnlyWithoutAnMcaStaysStrataOnly() throws IOException {
        RegionBridge bridge = open(Mode.STRATA_ONLY);
        bridge.writeEnvelope(3, 3, rawEnvelope(payload(3, 100)));

        assertThat(bridge.has(4, 4)).isFalse();
        assertThat(bridge.openRead(4, 4)).isNull();
        assertThat(log.messages(Level.WARNING)).noneSatisfy(m -> assertThat(m).contains(".mca"));
    }

    @Test
    void mcaRemovedWhenFullyOverridden() throws IOException {
        writeMca();
        RegionBridge bridge = open(Mode.LAZY);
        bridge.writeEnvelope(1, 1, rawEnvelope(payload(1, 100)));
        bridge.writeEnvelope(2, 2, rawEnvelope(payload(2, 100)));

        backend.release(bridge);

        assertThat(mcaFile()).doesNotExist();
        assertThat(regionDir().resolve("c.1.1.mcc")).doesNotExist();
        assertThat(strataFile()).exists();
    }

    @Test
    void anMccFileOfAChunkThatStrataHoldsIsDeadDataWhateverTheMcaHeaderSays() throws IOException {
        writeMca();
        Path leftover = Files.write(regionDir().resolve("c.3.3.mcc"), new byte[] {1}); // the header has no (3, 3)
        RegionBridge bridge = open(Mode.LAZY);
        for (int i = 1; i <= 3; i++) {
            bridge.writeEnvelope(i, i, rawEnvelope(payload(i, 100)));
        }

        backend.release(bridge);

        assertThat(mcaFile()).doesNotExist(); // ruling R17-c
        assertThat(leftover).doesNotExist();
        assertThat(log.messages(Level.WARNING)).noneMatch(m -> m.contains("r.0.0") || m.contains("Compaction"));
    }

    @Test
    void mcaKeptWhileAChunkIsOnlyInIt() throws IOException {
        writeMca();
        RegionBridge bridge = open(Mode.LAZY);
        bridge.writeEnvelope(1, 1, rawEnvelope(payload(1, 100)));

        backend.release(bridge);

        assertThat(mcaFile()).exists();
        assertThat(regionDir().resolve("c.1.1.mcc")).exists();
    }

    @Test
    void mcaKeptWhileAChunkInItCannotBeRead() throws IOException {
        writeMca();
        damageMcaCompressionType(2, 2);
        RegionBridge bridge = open(Mode.LAZY);
        bridge.writeEnvelope(1, 1, rawEnvelope(payload(1, 100)));
        bridge.writeEnvelope(2, 2, rawEnvelope(payload(2, 100))); // Strata covers it, but the .mca data is damaged

        backend.release(bridge);

        assertThat(mcaFile()).exists(); // the damaged original is never deleted
    }

    @Test
    void anMcaWhoseHeaderProvesDamagedWhileItIsReadIsKept() throws IOException {
        writeMcaWithDamagedHeader();
        RegionBridge bridge = open(Mode.LAZY);
        bridge.writeEnvelope(3, 0, rawEnvelope(payload(1, 100)));
        bridge.writeEnvelope(4, 0, rawEnvelope(payload(2, 100))); // now Strata has all that the header lists

        backend.release(bridge);

        assertThat(mcaFile()).exists(); // it is the only copy of (5, 0)
        assertThat(log.messages(Level.WARNING)).anyMatch(m -> m.contains("header") && m.contains("is kept"));
        assertThat(open(Mode.LAZY).openRead(4, 0)).isNotNull();
    }

    @Test
    void aDeletedChunkThatADamagedMcaHeaderDidNotListStaysDeleted() throws IOException {
        writeMcaWithDamagedHeader();
        backend(config(Mode.LAZY, CorruptChunkPolicy.QUARANTINE, 0.0, 1)); // compact on any garbage
        RegionBridge bridge = open(Mode.LAZY);
        assertThat(bridge.openRead(4, 0)).isNotNull(); // here the reader notices the damage and finds (5, 0)
        assertThat(bridge.has(5, 0)).isTrue();
        bridge.delete(5, 0);
        backend.release(bridge);

        bridge = open(Mode.LAZY); // the header is believed again until a chunk is read
        bridge.writeEnvelope(7, 7, rawEnvelope(payload(1, 300)));
        bridge.writeEnvelope(7, 7, rawEnvelope(payload(2, 300))); // garbage: compaction
        assertThat(bridge.openRead(4, 0)).isNotNull();

        assertThat(bridge.has(5, 0)).isFalse();
        assertThat(bridge.openRead(5, 0)).isNull();
    }

    @Test
    void corruptedStrataRecordNeverCoversTheMca() throws IOException {
        writeMca();
        RegionBridge bridge = open(Mode.LAZY);
        bridge.writeEnvelope(1, 1, rawEnvelope(payload(1, 100)));
        bridge.writeEnvelope(2, 2, rawEnvelope(payload(2, 100)));
        bridge.writeEnvelope(31, 31, rawEnvelope(payload(3, 100)));
        bridge.flush();
        ChunkEntry entry = bridge.entry(2, 2).orElseThrow();
        corruptBody(strataFile(), entry);

        backend.release(bridge);

        assertThat(mcaFile()).exists();
    }

    @Test
    void tombstonesAreKeptByCompactionOnlyWhileTheMcaHasTheChunk() throws IOException {
        writeMca();
        backend(config(Mode.STRATA_ONLY, CorruptChunkPolicy.QUARANTINE, 0.0, 1)); // compact on any garbage
        RegionBridge bridge = open(Mode.STRATA_ONLY);
        bridge.delete(2, 2); // the .mca has (2, 2): the tombstone must survive
        bridge.delete(9, 9); // nothing anywhere: no tombstone at all (R11)
        bridge.writeEnvelope(5, 5, rawEnvelope(payload(1, 300)));
        bridge.writeEnvelope(5, 5, rawEnvelope(payload(2, 300))); // garbage -> compaction in the write path
        backend.release(bridge);

        try (RegionContainer c = RegionContainer.openReadOnly(strataFile(), 0, 0)) {
            assertThat(c.entry(2, 2)).hasValueSatisfying(e -> assertThat(e.tombstone()).isTrue());
            assertThat(c.entry(9, 9)).isEmpty();
            assertThat(c.garbageBytes()).isZero();
        }
    }

    @Test
    void strataOnlyDeleteOfAChunkOnlyInTheMcaStaysDeletedInLazy() throws IOException {
        // R11: a leftover .mca copy must not resurrect a chunk deleted under STRATA_ONLY once the world is back on LAZY
        writeMca();
        RegionBridge bridge = open(Mode.STRATA_ONLY);
        assertThat(bridge.has(2, 2)).isTrue(); // R26: a region whose .mca exists is served like LAZY

        bridge.delete(2, 2); // the delete hides the .mca copy

        ChunkEntry tombstone = bridge.entry(2, 2).orElseThrow();
        assertThat(tombstone.tombstone()).isTrue();
        bridge.delete(2, 2); // already deleted: the tombstone keeps hiding the copy, nothing more is written
        assertThat(bridge.entry(2, 2)).contains(tombstone);
        backend.closeAll();
        backend = null;

        RegionBridge lazy = open(Mode.LAZY); // a new bridge over the same files

        assertThat(lazy.openRead(2, 2)).isNull();
        assertThat(lazy.has(2, 2)).isFalse();
        assertThat(lazy.openRead(1, 1)).isNotNull(); // LAZY does read the .mca: the other chunk is still there
    }

    @Test
    void strataOnlyDeleteOfAChunkThatExistsNowhereWritesNothing() throws IOException {
        writeMca(); // has (1, 1) and (2, 2), not (9, 9)
        RegionBridge bridge = open(Mode.STRATA_ONLY);

        bridge.delete(9, 9);

        assertThat(bridge.entry(9, 9)).isEmpty();
        backend.release(bridge);
        assertThat(strataFile()).doesNotExist(); // not even created
    }

    @Test
    void deleteOfAChunkOnlyInStrataWritesATombstoneInEveryMode() throws IOException {
        for (Mode mode : new Mode[] {Mode.LAZY, Mode.STRATA_ONLY}) {
            backend = null;
            RegionBridge bridge = open(mode);
            bridge.writeEnvelope(4, 4, rawEnvelope(payload(4, 100))); // no .mca at all

            bridge.delete(4, 4);

            assertThat(bridge.entry(4, 4)).hasValueSatisfying(e -> assertThat(e.tombstone()).isTrue());
            assertThat(bridge.openRead(4, 4)).isNull();
            backend.closeAll();
        }
    }

    @Test
    void damagedEnvelopeIsRejectedAndNothingIsWritten() throws IOException {
        RegionBridge bridge = open(Mode.LAZY);

        assertThatThrownBy(() -> bridge.writeEnvelope(1, 1, ByteBuffer.wrap(new byte[] {1, 2, 3})))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("envelope");
        assertThat(bridge.entry(1, 1)).isEmpty();
    }

    @Test
    void openWriteEncodesOnClose() throws IOException {
        RegionBridge bridge = open(Mode.LAZY);
        byte[] raw = payload(21, 9000);

        try (OutputStream out = bridge.openWrite(8, 9)) {
            out.write(raw, 0, 100);
            out.write(raw, 100, raw.length - 100);
            assertThat(bridge.entry(8, 9)).isEmpty();
        }

        assertThat(readAll(bridge.openRead(8, 9))).isEqualTo(raw);
        WorldMetrics.Snapshot m = backend.metrics().snapshot();
        assertThat(m.written()).isEqualTo(1);
        assertThat(m.bytesRaw()).isEqualTo(raw.length);
        assertThat(m.bytesEncoded()).isLessThan(raw.length);
        assertThat(m.encodes()).isEqualTo(1);
    }

    @Test
    void sharedBridgePerFile() throws IOException {
        backend(config(Mode.LAZY));
        RegionBridge first = backend.acquire(CHUNK, regionDir(), 0, 0, true);
        RegionBridge second = backend.acquire(CHUNK, world.resolve("region/../region"), 0, 0, false);
        RegionBridge other = backend.acquire(CHUNK, regionDir(), 1, 0, false);

        assertThat(second).isSameAs(first);
        assertThat(other).isNotSameAs(first);
        assertThat(backend.openRegions()).isEqualTo(2);

        backend.release(first);
        first.writeEnvelope(0, 0, rawEnvelope(payload(1, 10))); // still open: one reference left
        backend.release(second);

        assertThat(backend.openRegions()).isEqualTo(1);
        assertThatThrownBy(() -> first.has(0, 0)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> backend.release(first)).isInstanceOf(IllegalStateException.class);
        backend.release(other);
    }

    @Test
    void twoPathsToOneFolderShareTheBridge() throws IOException {
        backend(config(Mode.LAZY));
        Path link = TestFiles.link(world.resolve("link"), regionDir());
        RegionBridge first = backend.acquire(CHUNK, regionDir(), 0, 0, false);
        RegionBridge second = backend.acquire(CHUNK, link, 0, 0, false);

        assertThat(second).isSameAs(first); // never two writable containers on one file
        assertThat(backend.openRegions()).isEqualTo(1);
        first.writeEnvelope(0, 0, rawEnvelope(payload(1, 10)));
        RegionBridge third = backend.acquireIfOpen(link.resolve("r.0.0.strata"));
        assertThat(third).isSameAs(first);
        backend.release(first);
        backend.release(second);
        backend.release(third);
        assertThat(backend.openRegions()).isZero();
    }

    /**
     * An r.0.0.mca with the chunks (3, 0), (4, 0) and (5, 0) whose header lists only two: the slot of (4, 0) leads to
     * the data of (5, 0), and that of (5, 0) is empty. Skips the test if {@link AnvilRegionReader} takes the header's
     * word for it; one that locates the chunks itself (ruling R24) notices when it reads (4, 0), not before.
     */
    private void writeMcaWithDamagedHeader() throws IOException {
        AnvilRegionWriter writer = AnvilRegionWriter.create(mcaFile());
        try {
            for (int x = 3; x <= 5; x++) {
                CompoundTag chunk = new CompoundTag();
                chunk.put("DataVersion", new IntTag(4600));
                chunk.put("xPos", new IntTag(x));
                chunk.put("zPos", new IntTag(0));
                ByteArrayOutputStream nbt = new ByteArrayOutputStream();
                NbtIo.writeNamedRoot(new DataOutputStream(nbt), "", chunk);
                writer.write(x, 0, nbt.toByteArray(), 100);
            }
            writer.close();
        } catch (Throwable t) {
            writer.abort();
            throw t;
        }
        byte[] file = Files.readAllBytes(mcaFile());
        System.arraycopy(file, 5 * 4, file, 4 * 4, 4);
        java.util.Arrays.fill(file, 5 * 4, 6 * 4, (byte) 0);
        Files.write(mcaFile(), file);
        try (AnvilRegionReader reader = AnvilRegionReader.open(mcaFile())) {
            assertThat(reader.presentIndexes()).containsExactly(3, 4);
            reader.readRaw(4, 0);
            org.junit.jupiter.api.Assumptions.assumeTrue(reader.has(5, 0), "the reader trusts the header");
        }
    }

    /** Sets the compression type byte of a chunk in r.0.0.mca to an unknown value. */
    private void damageMcaCompressionType(int lx, int lz) throws IOException {
        byte[] file = Files.readAllBytes(mcaFile());
        int index = lz * 32 + lx;
        int entry = ByteBuffer.wrap(file, index * 4, 4).getInt();
        int sector = entry >>> 8;
        file[sector * 4096 + 4] = 77;
        Files.write(mcaFile(), file);
    }

    /** Damages the body of the checkpoint the file header points to, so that the next open cannot use it. */
    private static void breakCheckpoint(byte[] file) {
        long checkpoint = java.nio.ByteBuffer.wrap(file).getLong(20);
        assertThat(checkpoint).isPositive();
        file[Math.toIntExact(checkpoint) + 32 + 5] ^= 1;
    }
}
