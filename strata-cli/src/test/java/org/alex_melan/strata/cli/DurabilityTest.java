package org.alex_melan.strata.cli;

import static org.alex_melan.strata.cli.ConvertExportTest.NO_SYNC;
import static org.alex_melan.strata.cli.ConvertExportTest.REGION;
import static org.alex_melan.strata.cli.ConvertExportTest.file;
import static org.alex_melan.strata.cli.ConvertExportTest.glob;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.alex_melan.strata.cli.TestWorlds.Chunk;
import org.alex_melan.strata.format.FolderSync;
import org.alex_melan.strata.format.anvil.AnvilRegionReader;
import org.alex_melan.strata.format.codec.ChunkCodec;
import org.alex_melan.strata.format.codec.CodecId;
import org.alex_melan.strata.format.container.RegionContainer;
import org.alex_melan.strata.format.guard.WorldGuard;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * What {@code convert} and {@code export} delete is on disk in its new form first, in an order that a power failure
 * cannot turn into a loss, and nothing that appeared or changed during the run is replaced or deleted.
 */
class DurabilityTest {

    private static final int NEWER = 1_800_000_000;

    /** The steps of a run in their order: {@code force <file>}, {@code folder <folder>} and {@code delete <file>}. */
    private final List<String> steps = new ArrayList<>();

    private CliRun traced(String command, Path w, Object... options) {
        Object[] args = Stream.concat(Stream.of(command, w), Stream.of(options)).toArray();
        return CliRun.with(cli -> {
            Disk.FileSync force = file -> {
                steps.add("force " + file.getFileName());
                Disk.force(file);
            };
            Disk.FileSync folder = dir -> {
                steps.add("folder " + dir.getFileName() + (WorldGuard.isArmed(w) ? "" : " (disarmed)"));
                FolderSync.force(dir);
            };
            Disk.Deleter delete = file -> {
                steps.add("delete " + file.getFileName());
                return Files.deleteIfExists(file);
            };
            if (command.equals("convert")) {
                ConvertCommand convert = CliRun.command(cli, command, ConvertCommand.class);
                convert.sync = force;
                convert.folderSync = folder;
                convert.deleter = delete;
            } else {
                ExportCommand export = CliRun.command(cli, command, ExportCommand.class);
                export.sync = force;
                export.folderSync = folder;
                export.deleter = delete;
            }
        }, args);
    }

    private void assertInOrder(String... expected) {
        int from = 0;
        for (String step : expected) {
            int at = steps.subList(from, steps.size()).indexOf(step);
            assertThat(at).as("%s after step %d of %s", step, from, steps).isNotNegative();
            from += at + 1;
        }
    }

    /** Only region (0, 0) of the synthetic world, which has an external chunk. */
    private static Path oneRegion(Path w) throws IOException {
        TestWorlds.writeLevelDat(w);
        return TestWorlds.writeMca(w.resolve(REGION), 0, 0, 10, 1L, true);
    }

    // ---- the order -------------------------------------------------------------------------------------------------

    @Test
    void convertForcesEachStepBeforeTheOneThatReliesOnIt(@TempDir Path w) throws IOException {
        oneRegion(w);

        CliRun convert = traced("convert", w);

        assertThat(convert.exit()).as(convert.all()).isZero();
        assertInOrder("folder region", "delete r.0.0.mca", "folder region", "delete c.5.7.mcc", "folder region");
    }

    @Test
    void convertForcesAStrataThatItDidNotWriteAndItsFolderEntry(@TempDir Path w) throws IOException {
        oneRegion(w);
        assertThat(CliRun.of("convert", w, "--keep-original").exit()).isZero();

        CliRun convert = traced("convert", w);

        assertThat(convert.exit()).as(convert.all()).isZero();
        assertInOrder("force r.0.0.strata", "folder region", "delete r.0.0.mca", "folder region", "delete c.5.7.mcc");
    }

    @Test
    void exportForcesEachStepBeforeTheOneThatReliesOnIt(@TempDir Path w) throws IOException {
        oneRegion(w);
        try (RegionContainer container = RegionContainer.open(file(w, REGION, 0, 0, "strata"), 0, 0, NO_SYNC)) {
            container.delete(TestWorlds.OVERSIZED_X, TestWorlds.OVERSIZED_Z, NEWER); // its .mcc goes
        }
        WorldGuard.arm(w);

        CliRun export = traced("export", w);

        assertThat(export.exit()).as(export.all()).isZero();
        assertInOrder("folder region", "delete c.5.7.mcc", "folder region", "delete r.0.0.strata", "folder region");
        assertThat(steps).as("the last deletion is on disk before the world may be opened without Strata")
                .noneMatch(step -> step.contains("(disarmed)"));
        assertThat(WorldGuard.isArmed(w)).isFalse();
    }

    @Test
    void exportForcesAnMcaThatItDidNotWrite(@TempDir Path w) throws IOException {
        oneRegion(w);
        assertThat(CliRun.of("convert", w, "--keep-original").exit()).isZero();

        CliRun export = traced("export", w);

        assertThat(export.exit()).as(export.all()).isZero();
        assertThat(export.out()).contains("already had an .mca");
        assertInOrder("force r.0.0.mca", "force c.5.7.mcc", "folder region", "delete r.0.0.strata", "folder region");
    }

    @Test
    void aFolderThatCannotBeForcedStopsTheDeletionAndKeepsTheProtection(@TempDir Path w) throws IOException {
        oneRegion(w);
        assertThat(CliRun.of("convert", w).exit()).isZero();

        CliRun export = CliRun.with(cli -> CliRun.command(cli, "export", ExportCommand.class).folderSync = dir -> {
            throw new IOException("Input/output error");
        }, "export", w);

        assertThat(export.exit()).isEqualTo(1);
        assertThat(export.err()).contains("Input/output error");
        assertThat(file(w, REGION, 0, 0, "strata")).exists();
        assertThat(WorldGuard.isArmed(w)).isTrue();

        CliRun convert = CliRun.with(cli -> CliRun.command(cli, "convert", ConvertCommand.class).folderSync = dir -> {
            throw new IOException("Input/output error");
        }, "convert", w);
        assertThat(convert.exit()).isEqualTo(1);
        assertThat(file(w, REGION, 0, 0, "mca")).exists();
        assertThat(CliRun.of("export", w).exit()).isZero();
    }

    /** Where the .strata deletions cannot be made durable, the world must not become free for other servers. */
    @Test
    void aFailureAfterTheLastDeletionKeepsTheProtection(@TempDir Path w) throws IOException {
        oneRegion(w);
        assertThat(CliRun.of("convert", w).exit()).isZero();
        Path strata = file(w, REGION, 0, 0, "strata");

        CliRun export = CliRun.with(cli -> CliRun.command(cli, "export", ExportCommand.class).folderSync = dir -> {
            if (!Files.exists(strata)) {
                throw new IOException("Input/output error");
            }
        }, "export", w);

        assertThat(export.exit()).isEqualTo(1);
        assertThat(WorldGuard.isArmed(w)).isTrue();
        assertThat(CliRun.of("export", w).exit()).isZero();
        assertThat(WorldGuard.isArmed(w)).as("settled by the next run").isFalse();
    }

    // ---- what changes during the run -------------------------------------------------------------------------------

    private static CliRun exportWhile(Path w, Consumer<Path> beforeProof) {
        return CliRun.with(cli -> CliRun.command(cli, "export", ExportCommand.class).beforeProof = beforeProof,
                "export", w);
    }

    @Test
    void anMcaThatAppearsDuringTheExportIsNotReplaced(@TempDir Path w) throws IOException {
        Path mca = oneRegion(w);
        assertThat(CliRun.of("convert", w).exit()).isZero();
        byte[] foreign = {1, 2, 3};

        CliRun export = exportWhile(w, staged -> {
            try {
                Files.write(mca, foreign);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });

        assertThat(export.exit()).isEqualTo(1);
        assertThat(export.err()).contains(REGION + "/r.0.0.mca").contains("appeared");
        assertThat(mca).hasBinaryContent(foreign);
        assertThat(file(w, REGION, 0, 0, "strata")).exists();
        assertThat(glob(w, ".mcc")).isEmpty();
    }

    @Test
    void aStrataThatChangesDuringTheExportLeavesTheOldMcaInPlace(@TempDir Path w) throws IOException {
        Path mca = oneRegion(w);
        Path strata = file(w, REGION, 0, 0, "strata");
        try (RegionContainer container = RegionContainer.open(strata, 0, 0, NO_SYNC)) {
            container.delete(TestWorlds.OVERSIZED_X, TestWorlds.OVERSIZED_Z, NEWER);
        }
        byte[] before = Files.readAllBytes(mca);

        CliRun export = exportWhile(w, staged -> {
            try {
                Files.write(strata, new byte[] {0}, StandardOpenOption.APPEND);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });

        assertThat(export.exit()).isEqualTo(1);
        assertThat(export.err()).contains("changed while it was being exported");
        assertThat(mca).hasBinaryContent(before);
        assertThat(glob(w, ".mcc")).hasSize(1);
        assertThat(glob(w, ".strata")).hasSize(1);
    }

    // ---- what earlier runs left ------------------------------------------------------------------------------------

    @Test
    void aStagingFolderOfACrashedRunNeverReachesTheWorld(@TempDir Path w) throws IOException {
        oneRegion(w);
        Map<String, Chunk> recorded = TestWorlds.allRawChunks(w);
        assertThat(CliRun.of("convert", w).exit()).isZero();
        Path staging = w.resolve(REGION).resolve("r.0.0.export.tmp");
        Files.createDirectories(staging.resolve("folder"));
        Files.writeString(staging.resolve("c.1.1.mcc"), "of a run that crashed");
        Files.writeString(staging.resolve("r.0.0.mca"), "of a run that crashed");
        Files.writeString(w.resolve(REGION).resolve("r.7.7.export.tmp"), "a file with the name of a staging folder");

        CliRun export = CliRun.of("export", w);

        assertThat(export.exit()).as(export.all()).isZero();
        assertThat(TestWorlds.allRawChunks(w)).isEqualTo(recorded);
        assertThat(glob(w, ".mcc")).extracting(p -> p.getFileName().toString()).containsExactly("c.5.7.mcc");
        assertThat(staging).doesNotExist();
        assertThat(glob(w, ".tmp")).isEmpty();
    }

    @Test
    void temporaryFilesOfInterruptedRunsAreRemoved(@TempDir Path w) throws IOException {
        for (String command : List.of("convert", "export")) {
            oneRegion(w);
            Path dir = w.resolve(REGION);
            for (String name : List.of("r.0.0.strata.compact.tmp", "r.3.3.strata.compact.tmp", "r.4.4.strata.tmp")) {
                Files.writeString(dir.resolve(name), "left");
            }
            Files.writeString(dir.resolve("r.0.0.mca.tmp"), "not one of Strata's");

            CliRun run = CliRun.of(command, w);

            assertThat(run.exit()).as(run.all()).isZero();
            assertThat(run.out()).contains("info: removed 3 temporary files");
            assertThat(glob(w, ".tmp")).extracting(p -> p.getFileName().toString()).containsExactly("r.0.0.mca.tmp");
        }
    }

    /** A crash cost the region its only chunk: the file that says so must not vanish with the last trace of it. */
    @Test
    void aStrataFromWhichACrashTookDataIsCopiedBeforeItIsDeleted(@TempDir Path w) throws IOException {
        TestWorlds.writeLevelDat(w);
        Files.createDirectories(w.resolve(REGION));
        Path strata = file(w, REGION, 0, 0, "strata");
        byte[] raw = TestWorlds.payload(1);
        byte[] beforeClose;
        try (RegionContainer container = RegionContainer.open(strata, 0, 0, NO_SYNC)) {
            container.delete(1, 1, NEWER);
            container.flush();
            container.write(1, 1, ChunkCodec.encode(raw, 0, raw.length, CodecId.ZSTD, 3, null), NEWER + 1);
            beforeClose = Files.readAllBytes(strata);
        }
        byte[] torn = java.util.Arrays.copyOf(beforeClose, beforeClose.length - 100);
        Files.write(strata, torn);

        CliRun export = CliRun.of("export", w);

        assertThat(export.exit()).as(export.all()).isZero();
        assertThat(strata).doesNotExist();
        assertThat(export.out()).contains("strata/quarantine/export-");
        try (Stream<Path> walk = Files.walk(w.resolve("strata/quarantine"))) {
            assertThat(walk.filter(p -> p.toString().endsWith("r.0.0.strata")).toList()).singleElement()
                    .satisfies(copy -> assertThat(copy).hasBinaryContent(torn));
        }
    }

    /** The same when a merge replaces it: what cannot be read is not in the new file. */
    @Test
    void aStrataFromWhichACrashTookDataIsCopiedBeforeAConvertReplacesIt(@TempDir Path w) throws IOException {
        TestWorlds.writeLevelDat(w);
        TestWorlds.writeMca(w.resolve(REGION), 0, 0, 3, 1, false);
        Path strata = file(w, REGION, 0, 0, "strata");
        byte[] raw = TestWorlds.payload(1);
        try (RegionContainer container = RegionContainer.open(strata, 0, 0, NO_SYNC)) {
            container.write(9, 9, ChunkCodec.encode(raw, 0, raw.length, CodecId.ZSTD, 3, null), NEWER);
            container.flush();
        }
        byte[] torn = java.util.Arrays.copyOf(Files.readAllBytes(strata), (int) Files.size(strata) + 100);
        java.util.Arrays.fill(torn, torn.length - 100, torn.length, (byte) 7);
        Files.write(strata, torn);

        CliRun convert = CliRun.of("convert", w);

        assertThat(convert.exit()).as(convert.all()).isZero();
        assertThat(file(w, REGION, 0, 0, "mca")).doesNotExist();
        assertThat(convert.out()).contains("strata/quarantine/convert-");
        try (Stream<Path> walk = Files.walk(w.resolve("strata/quarantine"))) {
            assertThat(walk.filter(p -> p.toString().endsWith("r.0.0.strata")).toList()).singleElement()
                    .satisfies(copy -> assertThat(copy).hasBinaryContent(torn));
        }
    }

    // ---- N3 --------------------------------------------------------------------------------------------------------

    /** Its chunk's stub cannot be read, so which chunk it holds cannot be told; its copy is in the quarantine. */
    @Test
    void exportDeletesAnMccWhoseStubCannotBeReadOnceItIsQuarantined(@TempDir Path w) throws IOException {
        Path mca = oneRegion(w);
        try (RegionContainer container = RegionContainer.open(file(w, REGION, 0, 0, "strata"), 0, 0, NO_SYNC)) {
            container.delete(TestWorlds.OVERSIZED_X, TestWorlds.OVERSIZED_Z, NEWER);
        }
        int slot = TestWorlds.OVERSIZED_Z * 32 + TestWorlds.OVERSIZED_X;
        LazyMigrationTest.zeroTheLengthOf(mca, slot);
        Path mcc = w.resolve(REGION).resolve("c.5.7.mcc");
        byte[] bytes = Files.readAllBytes(mcc);
        assertThat(CliRun.of("export", w).exit()).as("refused without the option").isEqualTo(1);

        CliRun export = CliRun.of("export", w, "--quarantine-unreadable");

        assertThat(export.exit()).as(export.all()).isZero();
        assertThat(mcc).doesNotExist();
        try (Stream<Path> walk = Files.walk(w.resolve("strata/quarantine"))) {
            assertThat(walk.filter(p -> p.toString().endsWith("c.5.7.mcc")).toList()).singleElement()
                    .satisfies(copy -> assertThat(copy).hasBinaryContent(bytes));
        }
        try (AnvilRegionReader reader = AnvilRegionReader.open(mca)) {
            assertThat(reader.has(TestWorlds.OVERSIZED_X, TestWorlds.OVERSIZED_Z)).isFalse();
        }
    }
}
