package org.alex_melan.strata.plugin;

import static org.alex_melan.strata.plugin.TestSupport.NOW;
import static org.alex_melan.strata.plugin.TestSupport.config;
import static org.alex_melan.strata.plugin.TestSupport.corruptBody;
import static org.alex_melan.strata.plugin.TestSupport.envelope;
import static org.alex_melan.strata.plugin.TestSupport.missingDictionaryChunk;
import static org.alex_melan.strata.plugin.TestSupport.payload;
import static org.alex_melan.strata.plugin.TestSupport.rawEnvelope;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import org.alex_melan.strata.format.StorageType;
import org.alex_melan.strata.format.anvil.AnvilRegionReader;
import org.alex_melan.strata.format.anvil.AnvilRegionWriter;
import org.alex_melan.strata.format.container.ChunkEntry;
import org.alex_melan.strata.format.testutil.TestFiles;
import org.alex_melan.strata.plugin.TestSupport.CapturedLog;
import org.alex_melan.strata.plugin.TestSupport.FakeShutdown;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class OnlineToolsTest {

    @TempDir
    Path world;

    private final CapturedLog log = new CapturedLog();
    private final FakeShutdown shutdown = new FakeShutdown();
    private WorldBackend backend;

    private WorldBackend backend(Mode mode) throws IOException {
        backend = new WorldBackend(world, config(mode), log.logger(), shutdown, () -> NOW);
        return backend;
    }

    @AfterEach
    void close() throws IOException {
        if (backend != null) {
            backend.closeAll();
        }
    }

    private Path dir(String relative) throws IOException {
        return Files.createDirectories(world.resolve(relative));
    }

    @Test
    void exportWritesWhatTheServerWouldReadThroughTheSharedBridge() throws IOException {
        Path region = dir("dimensions/minecraft/the_nether/region");
        byte[] mcaA = payload(1, 3000);
        byte[] mcaB = payload(2, 3000);
        byte[] mcaD = payload(3, 3000);
        AnvilRegionWriter writer = AnvilRegionWriter.create(region.resolve("r.0.0.mca"));
        try {
            writer.write(1, 1, mcaA, 11);
            writer.write(2, 2, mcaB, 22);
            writer.write(4, 4, mcaD, 44);
            writer.close();
        } catch (Throwable t) {
            writer.abort();
            throw t;
        }
        backend(Mode.LAZY);
        RegionBridge server = backend.acquire(StorageType.CHUNK, region, 0, 0, false); // the server holds it open
        byte[] newA = payload(4, 1000);
        byte[] newC = payload(5, 1000);
        server.writeEnvelope(1, 1, rawEnvelope(newA));
        server.delete(2, 2);
        server.writeEnvelope(3, 3, rawEnvelope(newC));

        OnlineExport.Result result = OnlineExport.export(backend, region, StorageType.CHUNK, 0, 0);

        Path expected = world.resolve("strata/export/dimensions/minecraft/the_nether/region/r.0.0.mca");
        assertThat(result.mca()).isEqualTo(expected);
        assertThat(result.chunks()).isEqualTo(3);
        try (AnvilRegionReader reader = AnvilRegionReader.open(expected)) {
            assertThat(reader.readRaw(1, 1)).isEqualTo(newA);
            assertThat(reader.readRaw(2, 2)).isNull(); // deleted in Strata
            assertThat(reader.readRaw(3, 3)).isEqualTo(newC);
            assertThat(reader.readRaw(4, 4)).isEqualTo(mcaD); // still only in the .mca (lazy mode)
            assertThat(reader.timestamp(4, 4)).isEqualTo(44);
            assertThat(reader.timestamp(3, 3)).isEqualTo((int) NOW);
        }
        assertThat(backend.openRegions()).isEqualTo(1); // no second instance was opened
        server.writeEnvelope(5, 5, rawEnvelope(payload(6, 10))); // and the server's bridge is still usable
    }

    @Test
    void exportRefusesToReplaceAnEarlierExport() throws IOException {
        Path region = dir("region");
        backend(Mode.LAZY);
        RegionBridge server = backend.acquire(StorageType.CHUNK, region, 0, 0, false);
        server.writeEnvelope(0, 0, rawEnvelope(payload(1, 100)));
        OnlineExport.export(backend, region, StorageType.CHUNK, 0, 0);

        assertThatThrownBy(() -> OnlineExport.export(backend, region, StorageType.CHUNK, 0, 0))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("already exists");
    }

    @Test
    void exportOfAnUnreadableChunkLeavesNoFile() throws IOException {
        Path region = dir("entities");
        backend(Mode.STRATA_ONLY);
        RegionBridge server = backend.acquire(StorageType.ENTITIES, region, 0, 0, false);
        server.writeEnvelope(0, 0, rawEnvelope(payload(1, 100)));
        server.writeEnvelope(6, 7, envelope(missingDictionaryChunk(0x5EADBEEF)));
        server.writeEnvelope(9, 9, rawEnvelope(payload(2, 100)));

        assertThatThrownBy(() -> OnlineExport.export(backend, region, StorageType.ENTITIES, 0, 0))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("(6, 7)")
                .hasMessageContaining("dictionary");

        Path exportDir = world.resolve("strata/export/entities");
        try (Stream<Path> files = Files.exists(exportDir) ? Files.list(exportDir) : Stream.empty()) {
            assertThat(files).isEmpty(); // no .mca and no .tmp: the writer was aborted
        }
        assertThat(backend.openRegions()).isEqualTo(1);
    }

    @Test
    void exportOfAnEmptyRegionWritesNothing() throws IOException {
        Path region = dir("poi");
        backend(Mode.LAZY);

        OnlineExport.Result result = OnlineExport.export(backend, region, StorageType.POI, 3, -2);

        assertThat(result.chunks()).isZero();
        assertThat(result.mca()).isNull();
        assertThat(backend.openRegions()).isZero();
    }

    @Test
    void verifyReadsOpenRegionsThroughTheServerAndOthersReadOnly() throws IOException {
        Path region = dir("region");
        Path entities = dir("dimensions/minecraft/the_end/entities");
        backend(Mode.LAZY);
        RegionBridge open = backend.acquire(StorageType.CHUNK, region, 0, 0, false);
        open.writeEnvelope(0, 0, rawEnvelope(payload(1, 100)));
        open.writeEnvelope(1, 0, envelope(missingDictionaryChunk(0x12345678)));
        open.delete(2, 0);
        RegionBridge closed = backend.acquire(StorageType.ENTITIES, entities, -1, 0, false);
        closed.writeEnvelope(0, 0, rawEnvelope(payload(2, 500)));
        closed.writeEnvelope(1, 1, rawEnvelope(payload(3, 500)));
        closed.writeEnvelope(2, 2, rawEnvelope(payload(4, 500)));
        ChunkEntry victim = closed.entry(1, 1).orElseThrow();
        backend.release(closed);
        corruptBody(entities.resolve("r.-1.0.strata"), victim);
        Files.writeString(world.resolve("region/r.9.9.strata.tmp"), "ignored");
        Files.createDirectories(world.resolve("strata/quarantine"));
        Files.writeString(world.resolve("strata/quarantine/region-r.0.0-1-1.rec"), "ignored");

        OnlineVerify.Report report = OnlineVerify.verify(backend);

        assertThat(report.regions()).isEqualTo(2);
        assertThat(report.chunks()).isEqualTo(3); // (0,0) region, (0,0) and (2,2) entities
        assertThat(report.corrupt()).isEqualTo(2);
        assertThat(report.problems()).anySatisfy(p -> assertThat(p).contains("r.0.0.strata").contains("(1, 0)"))
                .anySatisfy(p -> assertThat(p).contains("r.-1.0.strata").contains("(1, 1)"));
        assertThat(backend.openRegions()).isEqualTo(1); // the closed region was not opened for writing
        assertThat(shutdown.reasons).isEmpty(); // verifying is not a server read: no shutdown policy
    }

    @Test
    void verifyFollowsLinksToDimensionsAndRefusesToGuessBehindABrokenOne(@TempDir Path disk) throws IOException {
        Path entities = Files.createDirectories(disk.resolve("the_end/entities"));
        TestFiles.link(dir("dimensions/minecraft").resolve("the_end"), entities.getParent());
        backend(Mode.LAZY);
        RegionBridge bridge = backend.acquire(StorageType.ENTITIES,
                world.resolve("dimensions/minecraft/the_end/entities"), 0, 0, false);
        bridge.writeEnvelope(0, 0, rawEnvelope(payload(2, 500)));
        backend.release(bridge);

        OnlineVerify.Report report = OnlineVerify.verify(backend);

        assertThat(report.regions()).isEqualTo(1); // hosts move dimensions to other disks
        assertThat(report.chunks()).isEqualTo(1);

        Files.move(disk.resolve("the_end"), disk.resolve("unmounted"));
        assertThatThrownBy(() -> OnlineVerify.verify(backend)).isInstanceOf(IOException.class)
                .hasMessageContaining("leads nowhere"); // not "0 problems"
    }

    @Test
    void verifyGoesOnAfterAChunkThatCannotBeReadFromTheDisk() throws IOException {
        // a dictionary file that cannot be read is an IOException of its own, not damage to the record
        Path region = dir("region");
        backend(Mode.LAZY);
        RegionBridge closed = backend.acquire(StorageType.CHUNK, region, 0, 0, false);
        closed.writeEnvelope(0, 0, rawEnvelope(payload(1, 5000)));
        closed.writeEnvelope(1, 0, rawEnvelope(payload(2, 5000)));
        backend.release(closed);
        List<Integer> asked = new java.util.ArrayList<>();
        List<String> problems = new java.util.ArrayList<>();

        OnlineVerify.Counts counts = OnlineVerify.check(new int[] {0, 1}, "r.0.0.strata", problems, index -> {
            asked.add(index);
            if (index == 0) {
                throw new IOException("Input/output error");
            }
        });

        assertThat(asked).containsExactly(0, 1);
        assertThat(counts.ok).isEqualTo(1);
        assertThat(counts.bad).isEqualTo(1);
        assertThat(problems).containsExactly("r.0.0.strata chunk (0, 0): Input/output error");
    }
}
