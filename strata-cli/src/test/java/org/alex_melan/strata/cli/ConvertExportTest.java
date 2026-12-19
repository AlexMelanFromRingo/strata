package org.alex_melan.strata.cli;

import static java.nio.file.StandardOpenOption.READ;
import static java.nio.file.StandardOpenOption.WRITE;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.alex_melan.strata.cli.TestWorlds.Chunk;
import org.alex_melan.strata.format.StorageType;
import org.alex_melan.strata.format.anvil.AnvilRegionReader;
import org.alex_melan.strata.format.codec.ChunkCodec;
import org.alex_melan.strata.format.codec.CodecId;
import org.alex_melan.strata.format.codec.EncodedChunk;
import org.alex_melan.strata.format.codec.ZstdDictionary;
import org.alex_melan.strata.format.container.ChunkEntry;
import org.alex_melan.strata.format.container.ContainerOptions;
import org.alex_melan.strata.format.container.RegionContainer;
import org.alex_melan.strata.format.dict.DictionaryStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

class ConvertExportTest {

    private static final String REGION = TestWorlds.OVERWORLD + "/region";
    private static final String ENTITIES = TestWorlds.OVERWORLD + "/entities";
    private static final String POI = TestWorlds.OVERWORLD + "/poi";
    private static final ContainerOptions NO_SYNC = new ContainerOptions(false, 256, 0.25, 262_144);

    private String out = "";
    private String err = "";

    /** Runs the CLI in this JVM; the exit code is returned, what it printed is in {@link #out} and {@link #err}. */
    private int run(String... args) {
        return runWith(cli -> {}, args);
    }

    private int runWith(Consumer<CommandLine> setup, String... args) {
        StringWriter stdout = new StringWriter();
        StringWriter stderr = new StringWriter();
        CommandLine cli = StrataCli.commandLine();
        setup.accept(cli);
        cli.setOut(new PrintWriter(stdout, true));
        cli.setErr(new PrintWriter(stderr, true));
        int exit = cli.execute(args);
        out = stdout.toString();
        err = stderr.toString();
        return exit;
    }

    private static List<Path> glob(Path w, String suffix) throws IOException {
        return TestWorlds.files(w, suffix);
    }

    private static Path file(Path w, String dir, int x, int z, String ext) {
        return w.resolve(dir).resolve("r." + x + "." + z + "." + ext);
    }

    // ---- the round trip ------------------------------------------------------------------------------------------

    @Test
    void convertThenExportRestoresIdenticalChunkBytes(@TempDir Path w) throws IOException {
        TestWorlds.synthetic(w);
        Map<String, Chunk> recorded = TestWorlds.allRawChunks(w);
        assertThat(glob(w, ".mcc")).as("the fixture has an oversized chunk").hasSize(1);
        int mcaFiles = glob(w, ".mca").size();

        assertThat(run("convert", w.toString())).as(err).isZero();
        assertThat(glob(w, ".mca")).isEmpty();
        assertThat(glob(w, ".mcc")).isEmpty();
        assertThat(glob(w, ".strata")).hasSize(mcaFiles);
        assertThat(glob(w, ".tmp")).isEmpty();
        assertThat(run("verify", w.toString())).as(err).isZero();
        assertThat(run("export", w.toString())).as(err).isZero();

        assertThat(glob(w, ".strata")).isEmpty();
        assertThat(glob(w, ".mca")).hasSize(mcaFiles);
        assertThat(glob(w, ".mcc")).hasSize(1);
        assertThat(glob(w, ".tmp")).isEmpty();
        assertThat(TestWorlds.allRawChunks(w)).isEqualTo(recorded);
    }

    @Test
    void keepOriginalLeavesMca(@TempDir Path w) throws IOException {
        TestWorlds.synthetic(w);
        Map<String, Chunk> recorded = TestWorlds.allRawChunks(w);
        int mcaFiles = glob(w, ".mca").size();

        assertThat(run("convert", "--keep-original", w.toString())).as(err).isZero();

        assertThat(glob(w, ".mca")).hasSize(mcaFiles);
        assertThat(glob(w, ".mcc")).hasSize(1);
        assertThat(glob(w, ".strata")).hasSize(mcaFiles);
        assertThat(TestWorlds.allRawChunks(w)).isEqualTo(recorded);
        assertThat(run("verify", w.toString())).as(err).isZero();

        // a second run without the flag finishes the job: the .strata files are proven against the .mca files first
        assertThat(run("convert", w.toString())).as(err).isZero();
        assertThat(glob(w, ".mca")).isEmpty();
        assertThat(glob(w, ".mcc")).isEmpty();
        assertThat(run("export", w.toString())).as(err).isZero();
        assertThat(TestWorlds.allRawChunks(w)).isEqualTo(recorded);
    }

    @Test
    void convertingTwiceChangesNothing(@TempDir Path w) throws IOException {
        TestWorlds.synthetic(w);
        assertThat(run("convert", w.toString())).as(err).isZero();
        Map<Path, Long> sizes = sizes(w);

        assertThat(run("convert", w.toString())).as(err).isZero();

        assertThat(sizes(w)).isEqualTo(sizes);
    }

    @Test
    void aRegionFileWithoutChunksIsRemovedAndNothingIsStoredForIt(@TempDir Path w) throws IOException {
        TestWorlds.synthetic(w);
        Path empty = Files.createFile(file(w, REGION, 9, 9, "mca")); // vanilla leaves such files behind
        Path emptyEntities = file(w, ENTITIES, 9, 9, "mca");
        Files.write(emptyEntities, new byte[8192]); // a header that holds no chunk

        assertThat(run("convert", w.toString())).as(err).isZero();

        assertThat(empty).doesNotExist();
        assertThat(emptyEntities).doesNotExist();
        assertThat(file(w, REGION, 9, 9, "strata")).doesNotExist();
        assertThat(file(w, ENTITIES, 9, 9, "strata")).doesNotExist();
    }

    @Test
    void interruptedConvertIsCompleted(@TempDir Path w) throws IOException {
        TestWorlds.synthetic(w);
        Map<String, Chunk> recorded = TestWorlds.allRawChunks(w);
        // what a crash after the rename but before the .mca was removed leaves behind: a valid .strata next to its .mca
        Path mca = file(w, REGION, -1, 0, "mca");
        Path strata = file(w, REGION, -1, 0, "strata");
        writeStrataFrom(mca, strata, -1, 0);

        assertThat(run("convert", w.toString())).as(err).isZero();

        assertThat(glob(w, ".mca")).isEmpty();
        assertThat(glob(w, ".mcc")).isEmpty();
        assertThat(run("export", w.toString())).as(err).isZero();
        assertThat(TestWorlds.allRawChunks(w)).isEqualTo(recorded);
    }

    @Test
    void mismatchedLeftoverIsReportedNotDeleted(@TempDir Path w) throws IOException {
        TestWorlds.synthetic(w);
        assertThat(run("convert", "--keep-original", w.toString())).as(err).isZero();
        Path mca = file(w, REGION, 0, 0, "mca");
        Path strata = file(w, REGION, 0, 0, "strata");
        alterOneChunk(w, strata, 0, 0);
        byte[] mcaBefore = Files.readAllBytes(mca);
        byte[] strataBefore = Files.readAllBytes(strata);

        assertThat(run("convert", w.toString())).isEqualTo(1);

        assertThat(err).contains("r.0.0.strata").contains(REGION);
        assertThat(mca).exists().hasBinaryContent(mcaBefore);
        assertThat(strata).exists().hasBinaryContent(strataBefore);
        assertThat(glob(w, ".mcc")).as("the oversized chunk lives in the unconverted region").hasSize(1);
        // the other regions did match, so their originals are gone
        assertThat(file(w, REGION, -1, 0, "mca")).doesNotExist();
        assertThat(file(w, ENTITIES, 0, 0, "mca")).doesNotExist();
    }

    // ---- verify --------------------------------------------------------------------------------------------------

    @Test
    void verifyReportsASoundWorld(@TempDir Path w) throws IOException {
        TestWorlds.synthetic(w);
        assertThat(run("convert", w.toString())).as(err).isZero();

        assertThat(run("verify", w.toString())).as(err).isZero();

        assertThat(out).contains("OK").contains("8 regions");
        assertThat(err).isEmpty();
    }

    @Test
    void verifyDetectsCorruption(@TempDir Path w) throws IOException {
        TestWorlds.synthetic(w);
        assertThat(run("convert", w.toString())).as(err).isZero();
        flipBodyByte(file(w, REGION, 0, 0, "strata"), 0, 0);

        assertThat(run("verify", w.toString())).isEqualTo(1);

        assertThat(err).contains(REGION + "/r.0.0.strata").contains("chunk (");
        assertThat(out).doesNotContain("OK");
    }

    @Test
    void verifyReportsAChunkWhoseDictionaryIsMissing(@TempDir Path w) throws IOException {
        TestWorlds.synthetic(w);
        assertThat(run("train-dict", w.toString(), "--type", "region", "--size", "8192", "--set-default")).as(err)
                .isZero();
        assertThat(run("convert", w.toString())).as(err).isZero();
        try (Stream<Path> dicts = Files.list(w.resolve("strata/dicts"))) {
            for (Path dict : dicts.filter(p -> p.toString().endsWith(".zdict")).toList()) {
                Files.delete(dict);
            }
        }

        assertThat(run("verify", w.toString())).isEqualTo(1);

        assertThat(err).contains(REGION + "/r.").contains("dictionary");
    }

    @Test
    void verifyReportsAStrataFileThatDiffersFromItsMca(@TempDir Path w) throws IOException {
        TestWorlds.synthetic(w);
        assertThat(run("convert", "--keep-original", w.toString())).as(err).isZero();
        assertThat(run("verify", w.toString())).as(err).isZero();
        alterOneChunk(w, file(w, POI, 0, 0, "strata"), 0, 0);

        assertThat(run("verify", w.toString())).isEqualTo(1);

        assertThat(err).contains(POI + "/r.0.0.strata");
    }

    // ---- unreadable input ----------------------------------------------------------------------------------------

    @Test
    void anUnreadableRegionIsReportedSkippedAndLeftAloneWhileTheRestIsConverted(@TempDir Path w) throws IOException {
        TestWorlds.synthetic(w);
        Path bad = file(w, ENTITIES, -1, -2, "mca");
        int[] slot = zeroTheLengthOfAChunk(bad);
        byte[] badBytes = Files.readAllBytes(bad);

        assertThat(run("convert", w.toString())).isEqualTo(1);

        assertThat(err).contains(ENTITIES + "/r.-1.-2.mca chunk (" + slot[0] + "," + slot[1] + "): ");
        assertThat(bad).exists().hasBinaryContent(badBytes);
        assertThat(file(w, ENTITIES, -1, -2, "strata")).doesNotExist();
        assertThat(glob(w, ".tmp")).isEmpty();
        assertThat(glob(w, ".mca")).containsExactly(bad);
        assertThat(glob(w, ".strata")).hasSize(7);
    }

    @Test
    void everyUnreadableChunkOfARegionIsNamed(@TempDir Path w) throws IOException {
        TestWorlds.synthetic(w);
        Path bad = file(w, POI, 0, 0, "mca");
        int[] first = zeroTheLengthOfAChunk(bad);
        int[] second = zeroTheLengthOfAChunk(bad, first);

        assertThat(run("convert", w.toString())).isEqualTo(1);

        assertThat(err).contains("chunk (" + first[0] + "," + first[1] + "): ")
                .contains("chunk (" + second[0] + "," + second[1] + "): ");
    }

    @Test
    void aTruncatedRegionHeaderIsReportedForThatFileOnly(@TempDir Path w) throws IOException {
        TestWorlds.synthetic(w);
        Path bad = file(w, POI, -1, 0, "mca");
        Files.write(bad, new byte[100]);

        assertThat(run("convert", w.toString())).isEqualTo(1);

        assertThat(err).contains(POI + "/r.-1.0.mca");
        assertThat(bad).exists();
        assertThat(glob(w, ".mca")).containsExactly(bad);
    }

    @Test
    void staleTemporaryFilesAreReplaced(@TempDir Path w) throws IOException {
        TestWorlds.synthetic(w);
        Map<String, Chunk> recorded = TestWorlds.allRawChunks(w);
        Files.writeString(file(w, REGION, 0, 0, "strata.tmp"), "left over from a crashed run");

        assertThat(run("convert", w.toString())).as(err).isZero();

        assertThat(glob(w, ".tmp")).isEmpty();
        assertThat(run("export", w.toString())).as(err).isZero();
        assertThat(TestWorlds.allRawChunks(w)).isEqualTo(recorded);
    }

    // ---- the proof gates the deletion ----------------------------------------------------------------------------

    @Test
    void aTemporaryFileThatFailsItsProofIsDiscardedAndNothingIsDeleted(@TempDir Path w) throws IOException {
        TestWorlds.synthetic(w);
        Map<String, Chunk> recorded = TestWorlds.allRawChunks(w);
        int mcaFiles = glob(w, ".mca").size();

        // damage every temporary file after it was written and before it is proven
        int exit = runWith(cli -> ((ConvertCommand) cli.getSubcommands().get("convert").getCommand()).beforeProof =
                tmp -> {
                    try {
                        int[] region = regionOf(tmp);
                        flipBodyByte(tmp, region[0], region[1], true);
                    } catch (IOException e) {
                        throw new java.io.UncheckedIOException(e);
                    }
                }, "convert", w.toString());

        assertThat(exit).isEqualTo(1);
        assertThat(err).contains(".strata chunk (");
        assertThat(glob(w, ".strata")).isEmpty();
        assertThat(glob(w, ".tmp")).isEmpty();
        assertThat(glob(w, ".mca")).hasSize(mcaFiles);
        assertThat(glob(w, ".mcc")).hasSize(1);
        assertThat(TestWorlds.allRawChunks(w)).isEqualTo(recorded);
    }

    @Test
    void anMcaThatChangesDuringConversionIsKeptAndTheNextRunProvesIt(@TempDir Path w) throws IOException {
        TestWorlds.synthetic(w);
        Map<String, Chunk> recorded = TestWorlds.allRawChunks(w);

        // "a server touched the file": same bytes, newer modification time
        int exit = runWith(cli -> ((ConvertCommand) cli.getSubcommands().get("convert").getCommand()).beforeProof =
                tmp -> {
                    try {
                        int[] region = regionOf(tmp);
                        Path mca = tmp.resolveSibling("r." + region[0] + "." + region[1] + ".mca");
                        Files.setLastModifiedTime(mca, java.nio.file.attribute.FileTime.fromMillis(
                                Files.getLastModifiedTime(mca).toMillis() + 60_000));
                    } catch (IOException e) {
                        throw new java.io.UncheckedIOException(e);
                    }
                }, "convert", w.toString());

        assertThat(exit).isEqualTo(1);
        assertThat(err).contains("changed while it was being converted");
        assertThat(glob(w, ".mca")).hasSize(glob(w, ".strata").size()); // everything proven, nothing deleted
        assertThat(glob(w, ".mcc")).hasSize(1);

        assertThat(run("convert", w.toString())).as(err).isZero();
        assertThat(glob(w, ".mca")).isEmpty();
        assertThat(run("export", w.toString())).as(err).isZero();
        assertThat(TestWorlds.allRawChunks(w)).isEqualTo(recorded);
    }

    @Test
    void aMissingMccFileStopsThatRegionOnly(@TempDir Path w) throws IOException {
        TestWorlds.synthetic(w);
        Path mcc = glob(w, ".mcc").get(0);
        Files.delete(mcc);

        assertThat(run("convert", w.toString())).isEqualTo(1);

        assertThat(err).contains(REGION + "/r.0.0.mca chunk (" + TestWorlds.OVERSIZED_X + "," + TestWorlds.OVERSIZED_Z
                + "): ").contains("missing");
        assertThat(file(w, REGION, 0, 0, "mca")).exists();
        assertThat(glob(w, ".mca")).containsExactly(file(w, REGION, 0, 0, "mca"));
        assertThat(glob(w, ".strata")).hasSize(7);
    }

    @Test
    void aDefaultDictionaryThatCannotBeLoadedStopsThatStorageTypeAndIsReportedOnce(@TempDir Path w)
            throws IOException {
        TestWorlds.synthetic(w);
        Files.createDirectories(w.resolve("strata/dicts"));
        Files.writeString(w.resolve("strata/dicts/default.properties"), "region=deadbeef\n");

        assertThat(run("convert", w.toString())).isEqualTo(1);

        assertThat(err.lines().filter(l -> l.contains("default dictionary")).count()).isEqualTo(1);
        assertThat(glob(w, ".mca")).hasSize(4); // the four region files
        assertThat(glob(w, ".strata")).hasSize(4); // entities and poi were converted
        assertThat(glob(w, ".tmp")).isEmpty();
    }

    @Test
    void aRunningServerBlocksConvertAndExport(@TempDir Path w) throws IOException {
        TestWorlds.synthetic(w);
        Path lock = w.resolve("session.lock");
        Files.writeString(lock, "\u2603");
        int mcaFiles = glob(w, ".mca").size();

        try (FileChannel channel = FileChannel.open(lock, WRITE); FileLock held = channel.tryLock()) {
            assertThat(held).isNotNull();

            assertThat(run("convert", w.toString())).isEqualTo(1);
            assertThat(err).contains("in use").contains("session.lock");
            assertThat(run("export", w.toString())).isEqualTo(1);
            assertThat(glob(w, ".mca")).hasSize(mcaFiles);
            assertThat(glob(w, ".strata")).isEmpty();

            // reading commands do not care
            assertThat(run("stats", w.toString())).isZero();
        }
        assertThat(run("convert", w.toString())).as(err).isZero();
    }

    @Test
    void anExportThatFailsItsProofRemovesWhatItWroteAndKeepsTheStrata(@TempDir Path w) throws IOException {
        TestWorlds.synthetic(w);
        assertThat(run("convert", w.toString())).as(err).isZero();

        int exit = runWith(cli -> ((ExportCommand) cli.getSubcommands().get("export").getCommand()).beforeProof =
                mca -> {
                    try {
                        damageMca(mca);
                    } catch (IOException e) {
                        throw new java.io.UncheckedIOException(e);
                    }
                }, "export", w.toString());

        assertThat(exit).isEqualTo(1);
        assertThat(err).contains("does not match");
        assertThat(glob(w, ".mca")).isEmpty();
        assertThat(glob(w, ".mcc")).isEmpty();
        assertThat(glob(w, ".tmp")).isEmpty();
        assertThat(glob(w, ".strata")).hasSize(8);
    }

    @Test
    void anExportThatFailsAfterWritingAbortsTheWriterAndLeavesNoTemporaryFiles(@TempDir Path w)
            throws IOException {
        TestWorlds.synthetic(w);
        assertThat(run("convert", w.toString())).as(err).isZero();
        Path strata = file(w, REGION, 0, 0, "strata");
        // the last record is damaged, so nearly every chunk (and the oversized one, which goes to a .mcc.tmp) has
        // been handed to the writer when the problem turns up
        flipBodyByte(strata, 0, 0, true);

        assertThat(run("export", w.toString())).isEqualTo(1);

        assertThat(err).contains(REGION + "/r.0.0.strata chunk (");
        assertThat(file(w, REGION, 0, 0, "mca")).doesNotExist();
        assertThat(glob(w, ".mcc")).isEmpty();
        assertThat(glob(w, ".tmp")).isEmpty();
        assertThat(strata).exists();
    }

    // ---- export --------------------------------------------------------------------------------------------------

    @Test
    void exportOmitsTombstonedChunks(@TempDir Path w) throws IOException {
        TestWorlds.synthetic(w);
        Map<String, Chunk> recorded = TestWorlds.allRawChunks(w);
        assertThat(run("convert", w.toString())).as(err).isZero();
        Path strata = file(w, REGION, -1, -2, "strata");
        int deleted;
        try (RegionContainer c = RegionContainer.open(strata, -1, -2, ContainerOptions.DEFAULT)) {
            deleted = c.presentIndexes().findFirst().orElseThrow();
            c.delete(deleted & 31, deleted >> 5, 1_800_000_000);
        }

        assertThat(run("export", w.toString())).as(err).isZero();

        String key = REGION + "/r.-1.-2.mca#" + (deleted & 31) + "," + (deleted >> 5);
        assertThat(recorded).containsKey(key);
        recorded.remove(key);
        assertThat(TestWorlds.allRawChunks(w)).isEqualTo(recorded);
        assertThat(glob(w, ".strata")).isEmpty();
    }

    @Test
    void exportReportsACorruptedRecordAndWritesNothingForThatRegion(@TempDir Path w) throws IOException {
        TestWorlds.synthetic(w);
        Map<String, Chunk> recorded = TestWorlds.allRawChunks(w);
        assertThat(run("convert", w.toString())).as(err).isZero();
        Path strata = file(w, REGION, 0, 0, "strata");
        flipBodyByte(strata, 0, 0);
        byte[] strataBefore = Files.readAllBytes(strata);

        assertThat(run("export", w.toString())).isEqualTo(1);

        assertThat(err).contains(REGION + "/r.0.0.strata chunk (");
        assertThat(file(w, REGION, 0, 0, "mca")).doesNotExist();
        assertThat(glob(w, ".mcc")).isEmpty();
        assertThat(glob(w, ".tmp")).isEmpty();
        assertThat(strata).exists().hasBinaryContent(strataBefore);
        // every other region was exported
        Map<String, Chunk> exported = TestWorlds.allRawChunks(w);
        recorded.keySet().removeIf(key -> key.startsWith(REGION + "/r.0.0.mca#"));
        assertThat(exported).isEqualTo(recorded);
        assertThat(glob(w, ".strata")).containsExactly(strata);
    }

    @Test
    void exportReportsAChunkRecordMarkedCorruptedByAnEarlierScan(@TempDir Path w) throws IOException {
        TestWorlds.synthetic(w);
        assertThat(run("convert", w.toString())).as(err).isZero();
        Path strata = file(w, POI, 0, 0, "strata");
        // A damaged record in front of intact ones is opened as a corrupted entry (not merely failing on read):
        // drop the checkpoint so that open() scans the file record by record.
        flipBodyByte(strata, 0, 0);
        dropCheckpoint(strata, 0, 0);
        try (RegionContainer c = RegionContainer.open(strata, 0, 0, ContainerOptions.DEFAULT)) {
            assertThat(c.presentIndexes().mapToObj(i -> c.entry(i & 31, i >> 5).orElseThrow()).anyMatch(
                            ChunkEntry::corrupted))
                    .as("fixture: a corrupted slot")
                    .isTrue();
        }

        assertThat(run("export", w.toString())).isEqualTo(1);
        assertThat(err).contains(POI + "/r.0.0.strata chunk (").contains("corrupt");
        assertThat(file(w, POI, 0, 0, "mca")).doesNotExist();
        assertThat(strata).exists();

        assertThat(run("verify", w.toString())).isEqualTo(1);
        assertThat(err).contains(POI + "/r.0.0.strata chunk (");
    }

    @Test
    void exportRegionSelectorExportsOnlyTheNamedRegions(@TempDir Path w) throws IOException {
        TestWorlds.synthetic(w);
        assertThat(run("convert", w.toString())).as(err).isZero();

        assertThat(run("export", w.toString(), "--region", "region:-1,0", "--region", "poi:0,0")).as(err).isZero();

        assertThat(glob(w, ".mca")).containsExactlyInAnyOrder(file(w, REGION, -1, 0, "mca"), file(w, POI, 0, 0, "mca"));
        assertThat(file(w, REGION, -1, 0, "strata")).doesNotExist();
        assertThat(file(w, POI, 0, 0, "strata")).doesNotExist();
        assertThat(glob(w, ".strata")).hasSize(6);
    }

    @Test
    void exportRegionSelectorWithoutAMatchIsAnError(@TempDir Path w) throws IOException {
        TestWorlds.synthetic(w);
        assertThat(run("convert", w.toString())).as(err).isZero();

        assertThat(run("export", w.toString(), "--region", "region:40,40")).isEqualTo(1);

        assertThat(err).contains("region:40,40");
        assertThat(glob(w, ".mca")).isEmpty();
    }

    @Test
    void aMalformedRegionSelectorIsAUsageError(@TempDir Path w) throws IOException {
        TestWorlds.synthetic(w);

        assertThat(run("export", w.toString(), "--region", "chunks:1,2")).isEqualTo(2);
        assertThat(err).contains("--region");
        assertThat(run("export", w.toString(), "--region", "region:1")).isEqualTo(2);
        assertThat(run("export", w.toString(), "--region", "region:a,b")).isEqualTo(2);
    }

    @Test
    void keepStrataLeavesTheStrataFiles(@TempDir Path w) throws IOException {
        TestWorlds.synthetic(w);
        Map<String, Chunk> recorded = TestWorlds.allRawChunks(w);
        assertThat(run("convert", w.toString())).as(err).isZero();

        assertThat(run("export", "--keep-strata", w.toString())).as(err).isZero();

        assertThat(glob(w, ".strata")).hasSize(8);
        assertThat(TestWorlds.allRawChunks(w)).isEqualTo(recorded);

        // exporting again finds .mca and .strata equal, and now removes the .strata
        assertThat(run("export", w.toString())).as(err).isZero();
        assertThat(glob(w, ".strata")).isEmpty();
        assertThat(TestWorlds.allRawChunks(w)).isEqualTo(recorded);
    }

    @Test
    void exportNeverReplacesAnMcaThatDiffersFromTheStrata(@TempDir Path w) throws IOException {
        TestWorlds.synthetic(w);
        assertThat(run("convert", "--keep-original", w.toString())).as(err).isZero();
        Path mca = file(w, REGION, 0, 0, "mca");
        Path strata = file(w, REGION, 0, 0, "strata");
        alterOneChunk(w, strata, 0, 0);
        byte[] mcaBefore = Files.readAllBytes(mca);
        byte[] strataBefore = Files.readAllBytes(strata);

        assertThat(run("export", w.toString())).isEqualTo(1);

        assertThat(err).contains(REGION + "/r.0.0.");
        assertThat(mca).hasBinaryContent(mcaBefore);
        assertThat(strata).hasBinaryContent(strataBefore);
    }

    // ---- dictionaries --------------------------------------------------------------------------------------------

    @Test
    void trainDictSetsWorldDefault(@TempDir Path w) throws IOException {
        TestWorlds.synthetic(w);

        assertThat(run("train-dict", w.toString(), "--type", "region", "--size", "8192", "--set-default")).as(err)
                .isZero();

        Path defaults = w.resolve("strata/dicts/default.properties");
        assertThat(defaults).exists();
        String text = Files.readString(defaults);
        assertThat(text).containsPattern("(?m)^region=[0-9a-f]{8}$");
        String id = text.lines().filter(l -> l.startsWith("region=")).findFirst().orElseThrow().substring(7);
        assertThat(w.resolve("strata/dicts/region-" + id + ".zdict")).isNotEmptyFile();
        assertThat(out).contains(id);
    }

    @Test
    void trainDictWithoutSetDefaultOnlyInstallsTheDictionary(@TempDir Path w) throws IOException {
        TestWorlds.synthetic(w);

        assertThat(run("train-dict", w.toString(), "--type", "region", "--size", "8192")).as(err).isZero();

        assertThat(w.resolve("strata/dicts/default.properties")).doesNotExist();
        try (Stream<Path> dicts = Files.list(w.resolve("strata/dicts"))) {
            assertThat(dicts.map(p -> p.getFileName().toString()))
                    .anyMatch(n -> n.matches("region-[0-9a-f]{8}\\.zdict"));
        }
    }

    @Test
    void trainDictAlsoLearnsFromConvertedRegions(@TempDir Path w) throws IOException {
        TestWorlds.synthetic(w);
        assertThat(run("convert", w.toString())).as(err).isZero();
        assertThat(glob(w, ".mca")).isEmpty();

        assertThat(run("train-dict", w.toString(), "--type", "region", "--size", "8192", "--set-default")).as(err)
                .isZero();

        assertThat(out).contains("from 99 chunks");
        assertThat(w.resolve("strata/dicts/default.properties")).exists();
    }

    @Test
    void trainDictNeedsEnoughSamples(@TempDir Path w) throws IOException {
        TestWorlds.synthetic(w);

        // 14 poi chunks exist, but only 5 are asked for: too few to train on
        assertThat(run("train-dict", w.toString(), "--type", "poi", "--sample", "5")).isEqualTo(1);

        assertThat(err).contains("samples");
        assertThat(w.resolve("strata")).doesNotExist();
    }

    @Test
    void convertEncodesWithTheWorldsDefaultDictionaryAndExportRestoresTheBytes(@TempDir Path w) throws IOException {
        TestWorlds.synthetic(w);
        Map<String, Chunk> recorded = TestWorlds.allRawChunks(w);
        assertThat(run("train-dict", w.toString(), "--type", "region", "--size", "8192", "--set-default")).as(err)
                .isZero();
        int dictId = defaultRegionDictId(w);

        assertThat(run("convert", w.toString())).as(err).isZero();

        assertThat(dictIdsIn(file(w, REGION, -1, 0, "strata"), -1, 0)).containsOnly(dictId);
        assertThat(dictIdsIn(file(w, POI, 0, 0, "strata"), 0, 0)).containsOnly(0); // no default for poi
        assertThat(run("verify", w.toString())).as(err).isZero();
        assertThat(run("export", w.toString())).as(err).isZero();
        assertThat(TestWorlds.allRawChunks(w)).isEqualTo(recorded);
    }

    @Test
    void theDefaultDictionaryIsResolvedOncePerStorageTypeAndRun(@TempDir Path w) throws IOException {
        TestWorlds.synthetic(w);
        assertThat(run("train-dict", w.toString(), "--type", "region", "--size", "8192", "--set-default")).as(err)
                .isZero();
        int first = defaultRegionDictId(w);
        assertThat(run("train-dict", w.toString(), "--type", "region", "--size", "4096", "--sample", "30")).as(err)
                .isZero();
        Path other = glob(w.resolve("strata/dicts"), ".zdict").stream()
                .filter(p -> !p.getFileName().toString().equals(String.format("region-%08x.zdict", first)))
                .findFirst()
                .orElseThrow();
        ZstdDictionary second = ZstdDictionary.fromBytes(Files.readAllBytes(other));
        assertThat(second.id()).isNotEqualTo(first);

        // While the first region file is converted, the world's default changes. Only the dictionary resolved at the
        // start of the run may be used for the rest of it.
        boolean[] switched = {false};
        int exit = runWith(cli -> ((ConvertCommand) cli.getSubcommands().get("convert").getCommand()).beforeProof =
                tmp -> {
                    if (!switched[0] && tmp.getParent().getFileName().toString().equals("region")) {
                        switched[0] = true;
                        try {
                            DictionaryStore.forWorld(w).install(StorageType.CHUNK, second, true);
                        } catch (IOException e) {
                            throw new java.io.UncheckedIOException(e);
                        }
                    }
                }, "convert", w.toString());

        assertThat(exit).as(err).isZero();
        assertThat(switched[0]).isTrue();
        assertThat(defaultRegionDictId(w)).isEqualTo(second.id());
        assertThat(dictIdsIn(file(w, REGION, -1, -2, "strata"), -1, -2)).containsOnly(first);
        assertThat(dictIdsIn(file(w, REGION, -1, 0, "strata"), -1, 0)).containsOnly(first);
        assertThat(dictIdsIn(file(w, REGION, 0, 0, "strata"), 0, 0)).containsOnly(first);
        assertThat(dictIdsIn(file(w, TestWorlds.NETHER + "/region", 0, 0, "strata"), 0, 0)).containsOnly(first);
        assertThat(run("verify", w.toString())).as(err).isZero();
    }

    @Test
    void noDictConvertsWithoutTheDefaultDictionary(@TempDir Path w) throws IOException {
        TestWorlds.synthetic(w);
        assertThat(run("train-dict", w.toString(), "--type", "region", "--size", "8192", "--set-default")).as(err)
                .isZero();

        assertThat(run("convert", "--no-dict", "--level", "5", w.toString())).as(err).isZero();

        assertThat(dictIdsIn(file(w, REGION, -1, 0, "strata"), -1, 0)).containsOnly(0);
    }

    // ---- stats ---------------------------------------------------------------------------------------------------

    @Test
    void statsPrintsATablePerStorageType(@TempDir Path w) throws IOException {
        TestWorlds.synthetic(w);
        assertThat(run("stats", w.toString())).as(err).isZero();
        assertThat(out).containsPattern("(?m)^region\\s+4\\s+99\\s")
                .containsPattern("(?m)^entities\\s+2\\s+18\\s")
                .containsPattern("(?m)^poi\\s+2\\s+14\\s")
                .contains("mca");

        assertThat(run("convert", "--keep-original", w.toString())).as(err).isZero();
        assertThat(run("stats", w.toString())).as(err).isZero();
        assertThat(out).containsPattern("(?m)^region\\s+4\\s+99\\s")
                .contains("zstd=99")
                .containsPattern("\\d+\\.\\d\\dx");
    }

    // ---- usage ---------------------------------------------------------------------------------------------------

    @Test
    void notAWorldFolder(@TempDir Path w) throws IOException {
        Files.createDirectories(w.resolve("region"));

        for (String command : List.of("convert", "export", "verify", "stats")) {
            assertThat(run(command, w.toString())).as(command).isEqualTo(2);
            assertThat(err).as(command).contains("not a world folder");
        }
        assertThat(run("train-dict", w.toString(), "--type", "region")).isEqualTo(2);
        assertThat(err).contains("not a world folder");
        assertThat(run("convert", w.resolve("missing").toString())).isEqualTo(2);
    }

    @Test
    void usageErrorsExitWithTwo(@TempDir Path w) throws IOException {
        TestWorlds.synthetic(w);

        assertThat(run()).isEqualTo(2);
        assertThat(run("frobnicate", w.toString())).isEqualTo(2);
        assertThat(run("convert")).isEqualTo(2);
        assertThat(run("convert", "--bogus", w.toString())).isEqualTo(2);
        assertThat(run("convert", "--level", "0", w.toString())).isEqualTo(2);
        assertThat(run("convert", "--level", "99", w.toString())).isEqualTo(2);
        assertThat(run("train-dict", w.toString())).isEqualTo(2); // --type is required
        assertThat(run("train-dict", w.toString(), "--type", "chunks")).isEqualTo(2);
        assertThat(run("train-dict", w.toString(), "--type", "region", "--size", "0")).isEqualTo(2);
        assertThat(glob(w, ".strata")).isEmpty();
    }

    @Test
    void helpExitsWithZero() {
        assertThat(run("--help")).isZero();
        assertThat(out).contains("convert").contains("export").contains("verify").contains("stats")
                .contains("train-dict");
    }

    // ---- a real world (opt-in) -----------------------------------------------------------------------------------

    /** {@code ./gradlew :strata-cli:test -Dstrata.it.world=<world directory> --tests '*realWorld*'} */
    @Test
    @EnabledIfSystemProperty(named = "strata.it.world", matches = ".+")
    void realWorldRoundTrip(@TempDir Path tmp) throws IOException {
        Path source = Path.of(System.getProperty("strata.it.world"));
        Path w = tmp.resolve("world");
        copyTree(source, w);
        Map<String, TestWorlds.Digest> recorded = TestWorlds.allDigests(w);
        assertThat(recorded).as("the world has chunks").isNotEmpty();
        long mcaBytes = totalBytes(w, ".mca") + totalBytes(w, ".mcc");

        assertThat(run("convert", w.toString())).as(err).isZero();
        assertThat(glob(w, ".mca")).isEmpty();
        assertThat(glob(w, ".mcc")).isEmpty();
        assertThat(glob(w, ".tmp")).isEmpty();
        long strataBytes = totalBytes(w, ".strata");
        assertThat(strataBytes).isLessThan(mcaBytes);
        assertThat(run("verify", w.toString())).as(err).isZero();
        assertThat(run("stats", w.toString())).as(err).isZero();

        assertThat(run("export", w.toString())).as(err).isZero();
        assertThat(glob(w, ".strata")).isEmpty();
        assertThat(TestWorlds.allDigests(w)).isEqualTo(recorded);
    }

    /** The same with dictionaries trained on the world itself, as a user would do before converting. */
    @Test
    @EnabledIfSystemProperty(named = "strata.it.world", matches = ".+")
    void realWorldRoundTripWithTrainedDictionaries(@TempDir Path tmp) throws IOException {
        Path source = Path.of(System.getProperty("strata.it.world"));
        Path w = tmp.resolve("world");
        copyTree(source, w);
        Map<String, TestWorlds.Digest> recorded = TestWorlds.allDigests(w);
        long mcaBytes = totalBytes(w, ".mca") + totalBytes(w, ".mcc");
        // the world has only a few entities and poi chunks: train on what there is
        assertThat(run("train-dict", w.toString(), "--type", "region", "--set-default")).as(err).isZero();
        assertThat(run("train-dict", w.toString(), "--type", "entities", "--size", "16384", "--set-default"))
                .as(err).isZero();

        assertThat(run("convert", w.toString())).as(err).isZero();
        assertThat(glob(w, ".mca")).isEmpty();
        assertThat(totalBytes(w, ".strata")).isLessThan(mcaBytes);
        assertThat(run("verify", w.toString())).as(err).isZero();

        assertThat(run("export", w.toString())).as(err).isZero();
        assertThat(glob(w, ".strata")).isEmpty();
        assertThat(TestWorlds.allDigests(w)).isEqualTo(recorded);
    }

    // ---- helpers -------------------------------------------------------------------------------------------------

    private static Map<Path, Long> sizes(Path w) throws IOException {
        Map<Path, Long> sizes = new java.util.TreeMap<>();
        try (Stream<Path> walk = Files.walk(w)) {
            for (Path p : walk.filter(Files::isRegularFile).toList()) {
                sizes.put(p, Files.size(p));
            }
        }
        return sizes;
    }

    private static long totalBytes(Path w, String suffix) throws IOException {
        long total = 0;
        for (Path p : glob(w, suffix)) {
            total += Files.size(p);
        }
        return total;
    }

    private static void copyTree(Path from, Path to) throws IOException {
        Files.walkFileTree(from, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                Files.createDirectories(to.resolve(from.relativize(dir).toString()));
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Files.copy(file, to.resolve(from.relativize(file).toString()));
                return FileVisitResult.CONTINUE;
            }
        });
    }

    /** Writes {@code strata} with every chunk of {@code mca}, as a finished conversion would have. */
    private static void writeStrataFrom(Path mca, Path strata, int rx, int rz) throws IOException {
        try (AnvilRegionReader reader = AnvilRegionReader.open(mca);
                RegionContainer container = RegionContainer.open(strata, rx, rz, NO_SYNC)) {
            for (int index : reader.presentIndexes().toArray()) {
                byte[] raw = reader.readRaw(index & 31, index >> 5);
                int x = index & 31;
                int z = index >> 5;
                container.write(x, z, ChunkCodec.encode(raw, 0, raw.length, CodecId.ZSTD, 3, null),
                        reader.timestamp(x, z));
            }
        }
    }

    /** Appends a different version of the first chunk of the region: same slot and timestamp, one byte changed. */
    private static void alterOneChunk(Path world, Path strata, int rx, int rz) throws IOException {
        try (RegionContainer container = RegionContainer.open(strata, rx, rz, ContainerOptions.DEFAULT)) {
            int index = container.presentIndexes().findFirst().orElseThrow();
            int x = index & 31;
            int z = index >> 5;
            EncodedChunk stored = container.read(x, z);
            byte[] raw = ChunkCodec.decode(stored, DictionaryStore.forWorld(world));
            raw[raw.length / 2] ^= 0x55;
            int timestamp = container.entry(x, z).orElseThrow().timestamp();
            container.write(x, z, ChunkCodec.encode(raw, 0, raw.length, CodecId.ZSTD, 3, null), timestamp);
        }
    }

    /** Flips a byte in the middle of the body of the region's first chunk record. */
    private static void flipBodyByte(Path strata, int rx, int rz) throws IOException {
        flipBodyByte(strata, rx, rz, false);
    }

    /** Flips a byte in the middle of the body of the region's first (or, if {@code last}, last) chunk record. */
    private static int flipBodyByte(Path strata, int rx, int rz, boolean last) throws IOException {
        ChunkEntry entry;
        int index;
        try (RegionContainer container = RegionContainer.open(strata, rx, rz, ContainerOptions.DEFAULT)) {
            int[] present = container.presentIndexes().toArray();
            index = last ? present[present.length - 1] : present[0];
            entry = container.entry(index & 31, index >> 5).orElseThrow();
        }
        long position = entry.offset() + 32 + entry.bodyLength() / 2;
        try (FileChannel channel = FileChannel.open(strata, READ, WRITE)) {
            ByteBuffer one = ByteBuffer.allocate(1);
            channel.read(one, position);
            one.flip();
            byte flipped = (byte) (one.get() ^ 0x01);
            channel.write(ByteBuffer.wrap(new byte[] {flipped}), position);
        }
        return index;
    }

    /** Damages the compressed stream of the first chunk of the region file. */
    private static void damageMca(Path mca) throws IOException {
        int index;
        try (AnvilRegionReader reader = AnvilRegionReader.open(mca)) {
            index = reader.presentIndexes().findFirst().orElseThrow();
        }
        try (FileChannel channel = FileChannel.open(mca, READ, WRITE)) {
            ByteBuffer entry = ByteBuffer.allocate(4);
            channel.read(entry, 4L * index);
            long start = (entry.getInt(0) >>> 8) * 4096L;
            channel.write(ByteBuffer.wrap(new byte[] {0x13, 0x37, 0x13, 0x37, 0x13, 0x37}), start + 7);
        }
    }

    /** The slot coordinates in the name of a temporary file {@code r.<x>.<z>.strata.tmp}. */
    private static int[] regionOf(Path tmp) {
        String[] parts = tmp.getFileName().toString().split("\\.");
        return new int[] {Integer.parseInt(parts[1]), Integer.parseInt(parts[2])};
    }

    /**
     * Cuts the file off right after its last chunk record, i.e. removes the trailing checkpoint that the file header
     * still points to: open() then scans the records one by one instead of reading the chunk table.
     */
    private static void dropCheckpoint(Path strata, int rx, int rz) throws IOException {
        long end;
        try (RegionContainer container = RegionContainer.open(strata, rx, rz, ContainerOptions.DEFAULT)) {
            end = container.presentIndexes()
                    .mapToLong(i -> {
                        ChunkEntry e = container.entry(i & 31, i >> 5).orElseThrow();
                        return e.offset() + 32 + e.bodyLength();
                    })
                    .max()
                    .orElseThrow();
        }
        assertThat(end).isLessThan(Files.size(strata));
        try (FileChannel channel = FileChannel.open(strata, WRITE)) {
            channel.truncate(end);
        }
    }

    /** Sets the stream length of the first chunk of the file to 0 (a chunk that is allocated but empty). */
    private static int[] zeroTheLengthOfAChunk(Path mca, int[]... except) throws IOException {
        int index;
        try (AnvilRegionReader reader = AnvilRegionReader.open(mca)) {
            index = reader.presentIndexes()
                    .filter(i -> java.util.Arrays.stream(except).noneMatch(e -> e[0] == (i & 31) && e[1] == (i >> 5)))
                    .findFirst()
                    .orElseThrow();
        }
        try (FileChannel channel = FileChannel.open(mca, READ, WRITE)) {
            ByteBuffer entry = ByteBuffer.allocate(4);
            channel.read(entry, 4L * index);
            long sector = (entry.getInt(0) >>> 8);
            channel.write(ByteBuffer.allocate(4), sector * 4096);
        }
        return new int[] {index & 31, index >> 5};
    }

    private static int defaultRegionDictId(Path w) throws IOException {
        return (int) Long.parseLong(Files.readAllLines(w.resolve("strata/dicts/default.properties")).stream()
                .filter(l -> l.startsWith("region="))
                .findFirst()
                .orElseThrow()
                .substring(7), 16);
    }

    private static java.util.Set<Integer> dictIdsIn(Path strata, int rx, int rz) throws IOException {
        java.util.Set<Integer> ids = new java.util.TreeSet<>();
        try (RegionContainer container = RegionContainer.open(strata, rx, rz, ContainerOptions.DEFAULT)) {
            container.presentIndexes().forEach(i -> ids.add(container.entry(i & 31, i >> 5).orElseThrow().dictId()));
        }
        return ids;
    }
}
