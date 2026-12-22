package org.alex_melan.strata.cli;

import static org.alex_melan.strata.cli.ConvertExportTest.NO_SYNC;
import static org.alex_melan.strata.cli.ConvertExportTest.POI;
import static org.alex_melan.strata.cli.ConvertExportTest.REGION;
import static org.alex_melan.strata.cli.ConvertExportTest.contentsOf;
import static org.alex_melan.strata.cli.ConvertExportTest.file;
import static org.alex_melan.strata.cli.ConvertExportTest.flipBodyByte;
import static org.alex_melan.strata.cli.ConvertExportTest.glob;
import static org.alex_melan.strata.cli.ConvertExportTest.zeroTheLengthOfAChunk;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.alex_melan.strata.cli.TestWorlds.Chunk;
import org.alex_melan.strata.format.anvil.AnvilRegionReader;
import org.alex_melan.strata.format.codec.ChunkCodec;
import org.alex_melan.strata.format.codec.CodecId;
import org.alex_melan.strata.format.container.RegionContainer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

/**
 * Regions that have both an {@code .mca} and a {@code .strata} file are the normal state of a world that the plugin
 * migrates in LAZY mode (controller ruling R17): per slot, a live Strata record wins, a tombstone hides the chunk, and
 * otherwise the {@code .mca} chunk is used. {@code verify}, {@code convert} and {@code export} work on that merged
 * view.
 */
class LazyMigrationTest {

    private static final int NEWER = 1_800_000_000;

    private String out = "";
    private String err = "";

    private int run(String... args) {
        return runWith(cli -> {}, args);
    }

    private int runWith(java.util.function.Consumer<CommandLine> setup, String... args) {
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

    /** What {@link #lazyWorld} left in the world: what a server with Strata reads, and the slots that were touched. */
    private record Lazy(Map<String, Chunk> effective, int newerA, int deletedB, int newC, int deletedOversized,
            int newerInRegionZero) {}

    private static String key(String dir, int rx, int rz, int index) {
        return dir + "/r." + rx + "." + rz + ".mca#" + (index & 31) + "," + (index >> 5);
    }

    private static int[] indexes(Path mca) throws IOException {
        try (AnvilRegionReader reader = AnvilRegionReader.open(mca)) {
            return reader.presentIndexes().toArray();
        }
    }

    private static void write(RegionContainer container, int index, byte[] raw, int timestamp) throws IOException {
        container.write(index & 31, index >> 5, ChunkCodec.encode(raw, 0, raw.length, CodecId.ZSTD, 3, null),
                timestamp);
    }

    /**
     * The synthetic world with the leftovers of LAZY mode:
     * <ul>
     *   <li>region (-1,0): a newer record of chunk A, a tombstone for chunk B (both are in the {@code .mca}), a new
     *       chunk C that the {@code .mca} does not have; all other chunks only in the {@code .mca};
     *   <li>region (0,0), which has an oversized chunk in a {@code .mcc} file: a newer record of another chunk and, if
     *       {@code deleteOversized}, a tombstone for the oversized one;
     *   <li>poi (0,0): only a tombstone and a newer record (no chunk is left that only the {@code .mca} has, except
     *       the untouched ones).
     * </ul>
     * Every other region file has no {@code .strata}.
     */
    private static Lazy lazyWorld(Path w, boolean deleteOversized) throws IOException {
        TestWorlds.synthetic(w);
        TreeMap<String, Chunk> effective = TestWorlds.allRawChunks(w);

        int[] present = indexes(file(w, REGION, -1, 0, "mca"));
        int a = present[0];
        int b = present[1];
        int c = 0;
        while (java.util.Arrays.binarySearch(present, c) >= 0) {
            c++;
        }
        try (RegionContainer container = RegionContainer.open(file(w, REGION, -1, 0, "strata"), -1, 0, NO_SYNC)) {
            byte[] newerA = TestWorlds.payload(9001);
            write(container, a, newerA, NEWER + 1);
            container.delete(b & 31, b >> 5, NEWER + 2);
            byte[] newC = TestWorlds.payload(9002);
            write(container, c, newC, NEWER + 3);
            effective.put(key(REGION, -1, 0, a), new Chunk(NEWER + 1, newerA));
            effective.remove(key(REGION, -1, 0, b));
            effective.put(key(REGION, -1, 0, c), new Chunk(NEWER + 3, newC));
        }

        int oversized = TestWorlds.OVERSIZED_Z * 32 + TestWorlds.OVERSIZED_X;
        int[] zero = indexes(file(w, REGION, 0, 0, "mca"));
        int other = java.util.Arrays.stream(zero).filter(i -> i != oversized).findFirst().orElseThrow();
        try (RegionContainer container = RegionContainer.open(file(w, REGION, 0, 0, "strata"), 0, 0, NO_SYNC)) {
            byte[] newer = TestWorlds.payload(9003);
            write(container, other, newer, NEWER + 4);
            effective.put(key(REGION, 0, 0, other), new Chunk(NEWER + 4, newer));
            if (deleteOversized) {
                container.delete(oversized & 31, oversized >> 5, NEWER + 5);
                effective.remove(key(REGION, 0, 0, oversized));
            }
        }

        int[] poi = indexes(file(w, POI, 0, 0, "mca"));
        try (RegionContainer container = RegionContainer.open(file(w, POI, 0, 0, "strata"), 0, 0, NO_SYNC)) {
            container.delete(poi[2] & 31, poi[2] >> 5, NEWER + 6);
            effective.remove(key(POI, 0, 0, poi[2]));
        }
        return new Lazy(effective, a, b, c, deleteOversized ? oversized : -1, other);
    }

    /** Every file below {@code dimensions}, with its bytes. */
    private static Map<Path, byte[]> dimensions(Path w) throws IOException {
        Map<Path, byte[]> data = contentsOf(w);
        data.keySet().removeIf(p -> !p.startsWith(w.resolve("dimensions")));
        return data;
    }

    /**
     * Everything the region folder holds for region (-1, 0), staging folders and temporary files included, as bytes
     * (a folder as null): what a failed command must leave exactly as it was while it converts or exports the others.
     */
    private static Map<String, byte[]> regionData(Path w) throws IOException {
        Map<String, byte[]> data = new TreeMap<>();
        try (java.util.stream.Stream<Path> files = Files.list(w.resolve(REGION))) {
            for (Path p : files.filter(f -> f.getFileName().toString().startsWith("r.-1.0.")).toList()) {
                data.put(p.getFileName().toString(), Files.isRegularFile(p) ? Files.readAllBytes(p) : null);
            }
        }
        return data;
    }

    // ---- verify --------------------------------------------------------------------------------------------------

    @Test
    void verifyAcceptsAWorldThatIsPartlyMigrated(@TempDir Path w) throws IOException {
        lazyWorld(w, true);

        assertThat(run("verify", w.toString())).as(err).isZero();

        assertThat(out).contains("OK");
        assertThat(err).isEmpty();
    }

    @Test
    void aStrataFileThatIsNewerThanItsMcaIsNoMismatch(@TempDir Path w) throws IOException {
        TestWorlds.synthetic(w);
        Map<String, Chunk> recorded = TestWorlds.allRawChunks(w);
        assertThat(run("convert", "--keep-original", w.toString())).as(err).isZero();
        Path strata = file(w, POI, 0, 0, "strata");
        int index = indexes(file(w, POI, 0, 0, "mca"))[0];
        byte[] newer = TestWorlds.payload(77);
        try (RegionContainer container = RegionContainer.open(strata, 0, 0, NO_SYNC)) {
            write(container, index, newer, NEWER);
        }
        recorded.put(key(POI, 0, 0, index), new Chunk(NEWER, newer));

        assertThat(run("verify", w.toString())).as(err).isZero();
        assertThat(run("convert", w.toString())).as(err).isZero();
        assertThat(glob(w, ".mca")).isEmpty();
        assertThat(run("export", w.toString())).as(err).isZero();

        assertThat(TestWorlds.allRawChunks(w)).isEqualTo(recorded);
    }

    // ---- export --------------------------------------------------------------------------------------------------

    @Test
    void exportWritesWhatAServerWithStrataReads(@TempDir Path w) throws IOException {
        Lazy lazy = lazyWorld(w, true);
        assertThat(glob(w, ".mcc")).hasSize(1);

        assertThat(run("export", w.toString())).as(err).isZero();

        assertThat(TestWorlds.allRawChunks(w)).isEqualTo(lazy.effective());
        assertThat(glob(w, ".strata")).isEmpty();
        assertThat(glob(w, ".mcc")).as("the oversized chunk was deleted: its .mcc goes after the proof").isEmpty();
        assertThat(glob(w, ".tmp")).isEmpty();
        assertThat(Files.list(w.resolve(REGION)).map(p -> p.getFileName().toString())
                .filter(n -> !n.matches("r\\.-?\\d+\\.-?\\d+\\.mca")).toList()).isEmpty();
    }

    @Test
    void exportKeepsAnOversizedChunkThatTheStrataDoesNotOverride(@TempDir Path w) throws IOException {
        Lazy lazy = lazyWorld(w, false);
        Path mcc = glob(w, ".mcc").get(0);

        assertThat(run("export", w.toString())).as(err).isZero();

        assertThat(TestWorlds.allRawChunks(w)).isEqualTo(lazy.effective());
        assertThat(glob(w, ".mcc")).containsExactly(mcc);
        assertThat(glob(w, ".strata")).isEmpty();
    }

    @Test
    void exportDoesNotRewriteAnMcaThatAlreadyHoldsTheMergedChunks(@TempDir Path w) throws IOException {
        Lazy lazy = lazyWorld(w, true);
        assertThat(run("export", "--keep-strata", w.toString())).as(err).isZero();
        Map<Path, byte[]> before = dimensions(w);
        Path exported = file(w, REGION, -1, 0, "mca");
        FileTime modified = Files.getLastModifiedTime(exported);
        assertThat(glob(w, ".strata")).hasSize(3);
        sleep(50);

        // an export that was interrupted before it removed the .strata files: the next run only removes them
        assertThat(run("export", w.toString())).as(err).isZero();

        assertThat(glob(w, ".strata")).isEmpty();
        Map<Path, byte[]> after = dimensions(w);
        before.keySet().removeIf(p -> p.getFileName().toString().endsWith(".strata"));
        assertThat(after.keySet()).isEqualTo(before.keySet());
        before.forEach((path, bytes) -> assertThat(after.get(path)).as(path.toString()).isEqualTo(bytes));
        assertThat(TestWorlds.allRawChunks(w)).isEqualTo(lazy.effective());
        assertThat(Files.getLastModifiedTime(exported)).as("the .mca was not replaced").isEqualTo(modified);
    }

    @Test
    void aStaleStagingFolderOfACrashedExportIsRemoved(@TempDir Path w) throws IOException {
        Lazy lazy = lazyWorld(w, true);
        Path staging = Files.createDirectories(w.resolve(REGION).resolve("r.-1.0.export.tmp"));
        Files.writeString(staging.resolve("r.-1.0.mca"), "half of a region file");
        Files.writeString(staging.resolve("r.-1.0.mca.tmp"), "and another half");

        assertThat(run("export", w.toString())).as(err).isZero();

        assertThat(staging).doesNotExist();
        assertThat(TestWorlds.allRawChunks(w)).isEqualTo(lazy.effective());
    }

    // ---- convert -------------------------------------------------------------------------------------------------

    @Test
    void convertMovesTheMcaOnlyChunksIntoTheStrataAndKeepsRecordsAndTombstones(@TempDir Path w) throws IOException {
        Lazy lazy = lazyWorld(w, true);

        assertThat(run("convert", w.toString())).as(err).isZero();

        assertThat(glob(w, ".mca")).isEmpty();
        assertThat(glob(w, ".mcc")).isEmpty();
        assertThat(glob(w, ".tmp")).isEmpty();
        assertThat(run("verify", w.toString())).as(err).isZero();
        assertThat(run("export", w.toString())).as(err).isZero();
        assertThat(TestWorlds.allRawChunks(w)).isEqualTo(lazy.effective());
    }

    @Test
    void convertWithKeepOriginalKeepsHidingTheChunksThatWereDeleted(@TempDir Path w) throws IOException {
        Lazy lazy = lazyWorld(w, true);
        Path mca = file(w, REGION, -1, 0, "mca");
        byte[] mcaBefore = Files.readAllBytes(mca);

        assertThat(run("convert", "--keep-original", w.toString())).as(err).isZero();

        assertThat(mca).hasBinaryContent(mcaBefore);
        try (RegionContainer container = RegionContainer.openReadOnly(file(w, REGION, -1, 0, "strata"), -1, 0)) {
            // the .mca still has chunk B: only the tombstone keeps it deleted, until the .mca is removed
            assertThat(container.entry(lazy.deletedB() & 31, lazy.deletedB() >> 5).orElseThrow().tombstone())
                    .isTrue();
        }
        assertThat(run("verify", w.toString())).as(err).isZero();
        assertThat(run("export", w.toString())).as(err).isZero();
        assertThat(TestWorlds.allRawChunks(w)).isEqualTo(lazy.effective());
    }

    @Test
    void aConvertThatWasInterruptedAfterTheStrataWasReplacedIsFinishedWithoutRewritingIt(@TempDir Path w)
            throws IOException {
        Lazy lazy = lazyWorld(w, true);
        assertThat(run("convert", "--keep-original", w.toString())).as(err).isZero();
        Path strata = file(w, REGION, -1, 0, "strata");
        byte[] strataBefore = Files.readAllBytes(strata);
        assertThat(glob(w, ".mca")).isNotEmpty();

        assertThat(run("convert", w.toString())).as(err).isZero();

        assertThat(glob(w, ".mca")).isEmpty();
        assertThat(glob(w, ".mcc")).isEmpty();
        assertThat(strata).hasBinaryContent(strataBefore);
        assertThat(run("export", w.toString())).as(err).isZero();
        assertThat(TestWorlds.allRawChunks(w)).isEqualTo(lazy.effective());
    }

    @Test
    void aStaleTemporaryStrataFileOfACrashedConvertIsReplaced(@TempDir Path w) throws IOException {
        Lazy lazy = lazyWorld(w, true);
        Files.writeString(file(w, REGION, -1, 0, "strata.tmp"), "left over from a crashed run");

        assertThat(run("convert", w.toString())).as(err).isZero();

        assertThat(glob(w, ".tmp")).isEmpty();
        assertThat(run("export", w.toString())).as(err).isZero();
        assertThat(TestWorlds.allRawChunks(w)).isEqualTo(lazy.effective());
    }

    @Test
    void aStrataFileThatChangesWhileItIsBeingMergedIsNotReplaced(@TempDir Path w) throws IOException {
        lazyWorld(w, true);
        Path strata = file(w, REGION, -1, 0, "strata");
        byte[] strataBefore = Files.readAllBytes(strata);
        Path mca = file(w, REGION, -1, 0, "mca");
        byte[] mcaBefore = Files.readAllBytes(mca);

        int exit = runWith(cli -> ((ConvertCommand) cli.getSubcommands().get("convert").getCommand()).beforeProof =
                tmp -> {
                    if (tmp.getFileName().toString().equals("r.-1.0.strata.tmp")) {
                        try {
                            Files.setLastModifiedTime(strata,
                                    FileTime.fromMillis(Files.getLastModifiedTime(strata).toMillis() + 60_000));
                        } catch (IOException e) {
                            throw new java.io.UncheckedIOException(e);
                        }
                    }
                }, "convert", w.toString());

        assertThat(exit).isEqualTo(1);
        assertThat(err).contains("r.-1.0.strata").contains("changed while");
        assertThat(strata).hasBinaryContent(strataBefore);
        assertThat(mca).hasBinaryContent(mcaBefore);
        assertThat(glob(w, ".tmp")).isEmpty();
    }

    // ---- what is not proven is not touched -----------------------------------------------------------------------

    @Test
    void aCorruptedStrataSlotIsReportedAndNothingIsTouched(@TempDir Path w) throws IOException {
        lazyWorld(w, true);
        Path strata = file(w, REGION, -1, 0, "strata");
        flipBodyByte(strata, -1, 0); // the first record: chunk A or C, whichever has the lower slot
        Map<String, byte[]> before = regionData(w);

        for (String command : List.of("verify", "convert", "export")) {
            assertThat(run(command, w.toString())).as(command).isEqualTo(1);
            assertThat(err).as(command).contains(REGION + "/r.-1.0.strata chunk (");
            Map<String, byte[]> after = regionData(w);
            assertThat(after.keySet()).as(command).isEqualTo(before.keySet());
            before.forEach((p, bytes) -> assertThat(after.get(p)).as(command + " " + p).isEqualTo(bytes));
        }
    }

    @Test
    void anUnreadableMcaChunkThatTheStrataDoesNotCoverIsReportedAndNothingIsTouched(@TempDir Path w)
            throws IOException {
        Lazy lazy = lazyWorld(w, true);
        Path mca = file(w, REGION, -1, 0, "mca");
        int[] covered = {lazy.newerA(), lazy.deletedB(), lazy.newC()};
        int[] bad = zeroTheLengthOfAChunk(mca, new int[] {covered[0] & 31, covered[0] >> 5},
                new int[] {covered[1] & 31, covered[1] >> 5});
        Map<String, byte[]> before = regionData(w);

        for (String command : List.of("verify", "convert", "export")) {
            assertThat(run(command, w.toString())).as(command).isEqualTo(1);
            assertThat(err).as(command).contains(REGION + "/r.-1.0.mca chunk (" + bad[0] + "," + bad[1] + "): ");
            Map<String, byte[]> after = regionData(w);
            assertThat(after.keySet()).as(command).isEqualTo(before.keySet());
            before.forEach((p, bytes) -> assertThat(after.get(p)).as(command + " " + p).isEqualTo(bytes));
        }
    }

    @Test
    void anUnreadableMcaChunkThatTheStrataCoversIsOnlyAWarningForVerifyAndStopsConvertAndExport(@TempDir Path w)
            throws IOException {
        Lazy lazy = lazyWorld(w, true);
        Path mca = file(w, REGION, -1, 0, "mca");
        // the strata has a newer record of this chunk, so a server never reads the .mca one, but removing the .mca
        // would throw it away
        int index = lazy.newerA();
        zeroTheLengthOf(mca, index);
        Map<String, byte[]> before = regionData(w);

        assertThat(run("verify", w.toString())).as(err).isZero();
        assertThat(err).contains("warning").contains(REGION + "/r.-1.0.mca chunk (" + (index & 31) + ","
                + (index >> 5) + "): ").contains("--quarantine-unreadable");
        for (String command : List.of("convert", "export")) {
            assertThat(run(command, w.toString())).as(command).isEqualTo(1);
            assertThat(err).as(command).contains(REGION + "/r.-1.0.mca chunk (" + (index & 31) + "," + (index >> 5)
                    + "): ").contains("--quarantine-unreadable");
            Map<String, byte[]> after = regionData(w);
            assertThat(after.keySet()).as(command).isEqualTo(before.keySet());
            before.forEach((p, bytes) -> assertThat(after.get(p)).as(command + " " + p).isEqualTo(bytes));
        }
    }

    // ---- ruling R28: --quarantine-unreadable --------------------------------------------------------------------

    /** The files below {@code <world>/strata/quarantine}, relative to it, with their bytes. */
    private static Map<String, byte[]> quarantine(Path w) throws IOException {
        Map<String, byte[]> files = new TreeMap<>();
        Path dir = w.resolve("strata").resolve("quarantine");
        if (!Files.isDirectory(dir)) {
            return files;
        }
        try (java.util.stream.Stream<Path> walk = Files.walk(dir)) {
            for (Path p : walk.filter(Files::isRegularFile).toList()) {
                files.put(dir.relativize(p).toString().replace('\\', '/'), Files.readAllBytes(p));
            }
        }
        return files;
    }

    private static byte[] only(Map<String, byte[]> files, String suffix) {
        List<byte[]> matches = files.entrySet().stream().filter(e -> e.getKey().endsWith(suffix))
                .map(Map.Entry::getValue).toList();
        assertThat(matches).as(suffix + " in " + files.keySet()).hasSize(1);
        return matches.get(0);
    }

    @Test
    void withQuarantineUnreadableConvertKeepsACopyOfTheOldMcaAndGoesOn(@TempDir Path w) throws IOException {
        Lazy lazy = lazyWorld(w, true);
        Path mca = file(w, REGION, -1, 0, "mca");
        zeroTheLengthOf(mca, lazy.newerA()); // covered by a newer record: a server never reads it
        byte[] old = Files.readAllBytes(mca);

        assertThat(run("convert", "--quarantine-unreadable", w.toString())).as(err).isZero();

        assertThat(mca).doesNotExist();
        Map<String, byte[]> kept = quarantine(w);
        assertThat(only(kept, REGION + "/r.-1.0.mca")).isEqualTo(old);
        assertThat(new String(only(kept, REGION + "/r.-1.0.mca.txt"), java.nio.charset.StandardCharsets.UTF_8))
                .contains("chunk (" + (lazy.newerA() & 31) + "," + (lazy.newerA() >> 5) + ")");
        assertThat(out).contains("quarantine");
        assertThat(run("export", w.toString())).as(err).isZero();
        assertThat(TestWorlds.allRawChunks(w)).isEqualTo(lazy.effective());
    }

    @Test
    void withQuarantineUnreadableExportKeepsACopyOfTheOldMcaAndItsMccFiles(@TempDir Path w) throws IOException {
        Lazy lazy = lazyWorld(w, true); // region (0, 0): its oversized chunk is tombstoned, its .mcc dead
        Path mca = file(w, REGION, 0, 0, "mca");
        zeroTheLengthOf(mca, lazy.newerInRegionZero());
        byte[] old = Files.readAllBytes(mca);
        Path mcc = w.resolve(REGION).resolve("c." + TestWorlds.OVERSIZED_X + "." + TestWorlds.OVERSIZED_Z + ".mcc");
        byte[] oldMcc = Files.readAllBytes(mcc);

        assertThat(run("export", "--quarantine-unreadable", w.toString())).as(err).isZero();

        Map<String, byte[]> kept = quarantine(w);
        assertThat(only(kept, REGION + "/r.0.0.mca")).isEqualTo(old);
        assertThat(only(kept, REGION + "/" + mcc.getFileName())).isEqualTo(oldMcc);
        assertThat(glob(w, ".strata")).isEmpty();
        Map<String, Chunk> now = TestWorlds.allRawChunks(w);
        assertThat(now).isEqualTo(lazy.effective());
    }

    @Test
    void quarantineUnreadableNeverCoversAChunkThatAServerReads(@TempDir Path w) throws IOException {
        Lazy lazy = lazyWorld(w, true);
        Path mca = file(w, REGION, -1, 0, "mca");
        int[] bad = zeroTheLengthOfAChunk(mca, new int[] {lazy.newerA() & 31, lazy.newerA() >> 5},
                new int[] {lazy.deletedB() & 31, lazy.deletedB() >> 5}); // a chunk only the .mca has
        Map<String, byte[]> before = regionData(w);

        for (String command : List.of("convert", "export")) {
            assertThat(run(command, "--quarantine-unreadable", w.toString())).as(command).isEqualTo(1);
            assertThat(err).as(command).contains(REGION + "/r.-1.0.mca chunk (" + bad[0] + "," + bad[1] + "): ");
            Map<String, byte[]> after = regionData(w);
            assertThat(after.keySet()).as(command).isEqualTo(before.keySet());
            before.forEach((p, bytes) -> assertThat(after.get(p)).as(command + " " + p).isEqualTo(bytes));
        }
        assertThat(quarantine(w)).isEmpty();
    }

    @Test
    void aTruncatedMcaWithoutMccFilesIsQuarantinedWithTheFlagAndRefusedWithoutIt(@TempDir Path w)
            throws IOException {
        Lazy lazy = lazyWorld(w, true);
        Path truncated = file(w, POI, 0, 0, "mca"); // the poi region has a .strata (a tombstone) too
        Files.write(truncated, new byte[100]);
        byte[] old = Files.readAllBytes(truncated);

        assertThat(run("export", w.toString())).isEqualTo(1);
        assertThat(err).contains(POI + "/r.0.0.mca: ").contains("--quarantine-unreadable");
        assertThat(truncated).hasBinaryContent(old);

        assertThat(run("export", "--quarantine-unreadable", w.toString())).as(err).isZero();
        assertThat(only(quarantine(w), POI + "/r.0.0.mca")).isEqualTo(old);
        assertThat(glob(w, ".strata")).isEmpty();
        Map<String, Chunk> expected = new TreeMap<>(lazy.effective());
        expected.keySet().removeIf(k -> k.startsWith(POI + "/r.0.0.mca#")); // only the .strata's chunks are left
        Map<String, Chunk> now = TestWorlds.allRawChunks(w);
        now.keySet().removeIf(k -> k.startsWith(POI + "/r.0.0.mca#"));
        assertThat(now).isEqualTo(expected);
    }

    @Test
    void convertQuarantinesATruncatedMcaOnlyRegionWithTheFlag(@TempDir Path w) throws IOException {
        TestWorlds.synthetic(w);
        Path truncated = file(w, POI, -1, 0, "mca");
        Files.write(truncated, new byte[] {1, 2, 3});

        assertThat(run("convert", w.toString())).isEqualTo(1);
        assertThat(err).contains("--quarantine-unreadable");
        assertThat(truncated).exists();

        assertThat(run("convert", "--quarantine-unreadable", w.toString())).as(err).isZero();
        assertThat(truncated).doesNotExist();
        assertThat(file(w, POI, -1, 0, "strata")).doesNotExist();
        assertThat(only(quarantine(w), POI + "/r.-1.0.mca")).containsExactly(1, 2, 3);
    }

    @Test
    void anMcaThatIsCoveredEntirelyStillIsNotRemovedWithAnUnreadableChunk(@TempDir Path w) throws IOException {
        TestWorlds.synthetic(w);
        Path mca = file(w, POI, -1, 0, "mca");
        Path strata = file(w, POI, -1, 0, "strata");
        int[] all = indexes(mca);
        try (RegionContainer container = RegionContainer.open(strata, -1, 0, NO_SYNC)) {
            for (int index : all) {
                write(container, index, TestWorlds.payload(index + 500L), NEWER);
            }
        }
        zeroTheLengthOf(mca, all[1]); // covered by a record: no server reads it, but deleting the .mca would lose it
        byte[] mcaBefore = Files.readAllBytes(mca);
        byte[] strataBefore = Files.readAllBytes(strata);

        assertThat(run("convert", w.toString())).isEqualTo(1);

        assertThat(err).contains(POI + "/r.-1.0.mca chunk (" + (all[1] & 31) + "," + (all[1] >> 5) + "): ");
        assertThat(mca).hasBinaryContent(mcaBefore);
        assertThat(strata).hasBinaryContent(strataBefore);
    }

    @Test
    void anMcaWithAWipedOrTruncatedHeaderIsNotReplacedByExportOrConvert(@TempDir Path w) throws IOException {
        Lazy lazy = lazyWorld(w, true);
        Path wiped = file(w, REGION, -1, 0, "mca");
        zeroTheHeader(wiped, 8192); // the sectors behind it still hold chunks
        Path truncated = file(w, POI, 0, 0, "mca");
        Files.write(truncated, new byte[100]);
        Map<Path, byte[]> before = dimensions(w);

        for (String command : List.of("export", "convert")) {
            assertThat(run(command, w.toString())).as(command).isEqualTo(1);
            assertThat(err).as(command).contains(REGION + "/r.-1.0.mca: the header lists no chunks, but the file has"
                    + " data").contains(POI + "/r.0.0.mca: ");
            Map<Path, byte[]> after = dimensions(w);
            // the regions of the two damaged files are untouched (the others were exported or converted)
            for (Path file : List.of(wiped, truncated, file(w, REGION, -1, 0, "strata"),
                    file(w, POI, 0, 0, "strata"))) {
                assertThat(after.get(file)).as(command + " " + file).isEqualTo(before.get(file));
            }
        }
        assertThat(lazy.effective()).isNotEmpty();
    }

    @Test
    void aStrataFileThatChangesWhileItIsBeingExportedIsNotDeleted(@TempDir Path w) throws IOException {
        Lazy lazy = lazyWorld(w, true);
        Path strata = file(w, REGION, -1, 0, "strata");

        int exit = runWith(cli -> ((ExportCommand) cli.getSubcommands().get("export").getCommand()).beforeProof =
                staged -> {
                    if (staged.getFileName().toString().equals("r.-1.0.mca")) {
                        try {
                            Files.setLastModifiedTime(strata,
                                    FileTime.fromMillis(Files.getLastModifiedTime(strata).toMillis() + 60_000));
                        } catch (IOException e) {
                            throw new java.io.UncheckedIOException(e);
                        }
                    }
                }, "export", w.toString());

        assertThat(exit).isEqualTo(1);
        assertThat(err).contains("r.-1.0.strata").contains("changed while it was being exported");
        assertThat(strata).exists();
        // the .mca is in place and holds the merged chunks; the next run finds that and removes the .strata
        assertThat(run("export", w.toString())).as(err).isZero();
        assertThat(strata).doesNotExist();
        assertThat(TestWorlds.allRawChunks(w)).isEqualTo(lazy.effective());
    }

    @Test
    void theAdviceToMoveOneOfTheTwoFilesAwayIsGone(@TempDir Path w) throws IOException {
        lazyWorld(w, true);
        flipBodyByte(file(w, REGION, -1, 0, "strata"), -1, 0);

        run("export", w.toString());

        assertThat(err).doesNotContain("move one of the two files");
    }

    // ---- the other commands --------------------------------------------------------------------------------------

    @Test
    void statsAndTrainDictCountTheMergedChunks(@TempDir Path w) throws IOException {
        Lazy lazy = lazyWorld(w, true);
        long regionChunks = lazy.effective().keySet().stream().filter(k -> k.contains("/region/")).count();

        assertThat(run("stats", w.toString())).as(err).isZero();
        assertThat(out).containsPattern("(?m)^region\\s+4\\s+" + regionChunks + "\\s");

        assertThat(run("train-dict", w.toString(), "--type", "region", "--size", "8192")).as(err).isZero();
        assertThat(out).contains("from " + regionChunks + " chunks");
    }

    @Test
    void anExistingMcaOfAnEmptyRegionIsReplacedByTheMergedChunks(@TempDir Path w) throws IOException {
        // every chunk of the .mca was deleted in the .strata: the exported region has no chunk
        TestWorlds.synthetic(w);
        Path mca = file(w, POI, -1, 0, "mca");
        int[] all = indexes(mca);
        try (RegionContainer container = RegionContainer.open(file(w, POI, -1, 0, "strata"), -1, 0, NO_SYNC)) {
            for (int index : all) {
                container.delete(index & 31, index >> 5, NEWER);
            }
        }
        Map<String, Chunk> expected = TestWorlds.allRawChunks(w);
        expected.keySet().removeIf(k -> k.startsWith(POI + "/r.-1.0.mca#"));

        assertThat(run("verify", w.toString())).as(err).isZero();
        assertThat(run("export", w.toString())).as(err).isZero();

        assertThat(TestWorlds.allRawChunks(w)).isEqualTo(expected);
        assertThat(file(w, POI, -1, 0, "strata")).doesNotExist();
    }

    private static void zeroTheHeader(Path file, int bytes) throws IOException {
        try (java.nio.channels.FileChannel channel = java.nio.channels.FileChannel.open(file,
                java.nio.file.StandardOpenOption.WRITE)) {
            channel.write(java.nio.ByteBuffer.allocate(bytes), 0);
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /** Sets the stream length of the chunk at {@code index} to 0. */
    private static void zeroTheLengthOf(Path mca, int index) throws IOException {
        try (java.nio.channels.FileChannel channel = java.nio.channels.FileChannel.open(mca,
                java.nio.file.StandardOpenOption.READ, java.nio.file.StandardOpenOption.WRITE)) {
            java.nio.ByteBuffer entry = java.nio.ByteBuffer.allocate(4);
            channel.read(entry, 4L * index);
            long sector = entry.getInt(0) >>> 8;
            channel.write(java.nio.ByteBuffer.allocate(4), sector * 4096);
        }
    }
}
