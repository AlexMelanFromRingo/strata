package org.alex_melan.strata.cli;

import static org.alex_melan.strata.cli.ConvertExportTest.NO_SYNC;
import static org.alex_melan.strata.cli.ConvertExportTest.REGION;
import static org.alex_melan.strata.cli.ConvertExportTest.file;
import static org.alex_melan.strata.cli.ConvertExportTest.glob;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assumptions.assumeThat;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Map;
import java.util.Random;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.alex_melan.strata.cli.TestWorlds.Chunk;
import org.alex_melan.strata.format.anvil.AnvilRegionReader;
import org.alex_melan.strata.format.codec.ChunkCodec;
import org.alex_melan.strata.format.codec.CodecId;
import org.alex_melan.strata.format.container.RegionContainer;
import org.alex_melan.strata.format.guard.WorldGuard;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

/**
 * Ruling R17-c. An {@code .mcc} is needed iff the current {@code .mca} header lists its slot as external, or the slot
 * is not listed and the {@code .strata} has nothing (no record, no tombstone) for that chunk: then it may be the only
 * copy. Every other {@code .mcc} is dead data (a record or tombstone covers its chunk, or the header lists the slot as
 * internal): the leftover of an interrupted export or convert, or a stale vanilla artifact. It never blocks a region
 * and is deleted after the merged proof. Round 3: nothing the commands do may turn a dead file into a needed one.
 */
class DeadMccLeftoversTest {

    private static final int NEWER = 1_800_000_000;
    private static final int OVERSIZED = TestWorlds.OVERSIZED_Z * 32 + TestWorlds.OVERSIZED_X;

    private String out = "";
    private String err = "";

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

    /** A hook that throws leaves the files of a crash at that point. */
    private static final Consumer<Path> CRASH = path -> {
        throw new UncheckedIOException(new IOException("simulated crash"));
    };

    // ---- fixtures ------------------------------------------------------------------------------------------------

    /** What a server with Strata reads, and the slot that holds a new oversized record (or -1). */
    private record Lazy(Map<String, Chunk> effective, int bigSlot) {}

    private static String key(int rx, int rz, int index) {
        return REGION + "/r." + rx + "." + rz + ".mca#" + (index & 31) + "," + (index >> 5);
    }

    private static Path mccOf(Path w, int rx, int rz, int index) {
        return w.resolve(REGION).resolve("c." + (rx * 32 + (index & 31)) + "." + (rz * 32 + (index >> 5)) + ".mcc");
    }

    private static int freeSlot(Path mca) throws IOException {
        try (AnvilRegionReader reader = AnvilRegionReader.open(mca)) {
            int slot = 0;
            while (reader.has(slot & 31, slot >> 5)) {
                slot++;
            }
            return slot;
        }
    }

    private static int internalSlot(Path mca) throws IOException {
        try (AnvilRegionReader reader = AnvilRegionReader.open(mca)) {
            return reader.presentIndexes().filter(i -> i != OVERSIZED).findFirst().orElseThrow();
        }
    }

    /**
     * The synthetic world with a {@code .strata} for region (0, 0): optionally a tombstone for its oversized chunk
     * (5, 7), optionally a record of a new incompressible 1.3 MB chunk in a slot the {@code .mca} does not have (it is
     * oversized, so an export needs a new {@code .mcc} file for it).
     */
    private static Lazy world(Path w, boolean tombstoneOversized, boolean bigRecord) throws IOException {
        TestWorlds.synthetic(w);
        Map<String, Chunk> effective = TestWorlds.allRawChunks(w);
        Path mca = file(w, REGION, 0, 0, "mca");
        int big = bigRecord ? freeSlot(mca) : -1;
        try (RegionContainer container = RegionContainer.open(file(w, REGION, 0, 0, "strata"), 0, 0, NO_SYNC)) {
            if (tombstoneOversized) {
                container.delete(TestWorlds.OVERSIZED_X, TestWorlds.OVERSIZED_Z, NEWER);
                effective.remove(key(0, 0, OVERSIZED));
            }
            if (bigRecord) {
                byte[] raw = new byte[1_300_000];
                new Random(7).nextBytes(raw);
                container.write(big & 31, big >> 5, ChunkCodec.encode(raw, 0, raw.length, CodecId.ZSTD, 3, null),
                        NEWER + 1);
                effective.put(key(0, 0, big), new Chunk(NEWER + 1, raw));
            }
        }
        return new Lazy(effective, big);
    }

    private static void copyTree(Path from, Path to) throws IOException {
        try (Stream<Path> walk = Files.walk(from)) {
            for (Path p : walk.toList()) {
                Path target = to.resolve(from.relativize(p).toString());
                if (Files.isDirectory(p)) {
                    Files.createDirectories(target);
                } else {
                    Files.copy(p, target, StandardCopyOption.COPY_ATTRIBUTES);
                }
            }
        }
    }

    private static Path copyOf(Path w) throws IOException {
        Path copy = w.resolveSibling(w.getFileName() + "-copy");
        copyTree(w, copy);
        return copy;
    }

    // ---- window A: a crash after the new .mcc files were moved in, before the .mca ---------------------------------

    @Test
    void aCrashAfterTheMccMoveIsRecoveredByTheNextExportAndConvert(@TempDir Path w) throws IOException {
        Lazy lazy = world(w, false, true);
        Path leftover = mccOf(w, 0, 0, lazy.bigSlot());
        assertThat(leftover).doesNotExist();

        int exit = runWith(cli -> ((ExportCommand) cli.getSubcommands().get("export").getCommand())
                .afterExternalsMoved = CRASH, "export", w.toString());
        assertThat(exit).isEqualTo(1);
        assertThat(leftover).as("the new .mcc of a chunk that only the .strata has").exists();
        assertThat(file(w, REGION, 0, 0, "strata")).exists();
        Path crashed = copyOf(w);

        // export finds the leftover where it needs a file of that name anyway
        assertThat(run("export", w.toString())).as(err).isZero();
        assertThat(TestWorlds.allRawChunks(w)).isEqualTo(lazy.effective());
        assertThat(glob(w, ".strata")).isEmpty();
        assertThat(glob(w, ".tmp")).isEmpty();

        // convert deletes it with the .mca: a .strata record covers its chunk, so it is dead data
        assertThat(run("convert", crashed.toString())).as(err).isZero();
        assertThat(out).contains("info:").contains(leftover.getFileName().toString());
        assertThat(glob(crashed, ".mca")).isEmpty();
        assertThat(glob(crashed, ".mcc")).isEmpty();
        assertThat(run("export", crashed.toString())).as(err).isZero();
        assertThat(TestWorlds.allRawChunks(crashed)).isEqualTo(lazy.effective());
    }

    // ---- window B: a crash after the .mca move, before the old .mcc files go ---------------------------------------

    @Test
    void aCrashAfterTheMcaMoveIsRecoveredByTheNextExportAndConvert(@TempDir Path w) throws IOException {
        Lazy lazy = world(w, true, false);
        Path leftover = mccOf(w, 0, 0, OVERSIZED);
        assertThat(leftover).exists();

        int exit = runWith(cli -> ((ExportCommand) cli.getSubcommands().get("export").getCommand())
                .afterMcaMoved = CRASH, "export", w.toString());
        assertThat(exit).isEqualTo(1);
        try (AnvilRegionReader reader = AnvilRegionReader.open(file(w, REGION, 0, 0, "mca"))) {
            assertThat(reader.has(TestWorlds.OVERSIZED_X, TestWorlds.OVERSIZED_Z)).as("the new .mca").isFalse();
        }
        assertThat(leftover).as("the old .mcc that nothing refers to any more").exists();
        assertThat(file(w, REGION, 0, 0, "strata")).exists();
        Path crashed = copyOf(w);

        assertThat(run("export", w.toString())).as(err).isZero();
        assertThat(out).contains("info:").contains(leftover.getFileName().toString());
        assertThat(leftover).doesNotExist();
        assertThat(glob(w, ".strata")).isEmpty();
        assertThat(TestWorlds.allRawChunks(w)).isEqualTo(lazy.effective());

        assertThat(run("convert", crashed.toString())).as(err).isZero();
        assertThat(glob(crashed, ".mca")).isEmpty();
        assertThat(glob(crashed, ".mcc")).isEmpty();
        assertThat(run("export", crashed.toString())).as(err).isZero();
        assertThat(TestWorlds.allRawChunks(crashed)).isEqualTo(lazy.effective());
    }

    // ---- window C: a convert that crashed between the .mca and its .mcc files ---------------------------------------

    @Test
    void aConvertThatCrashedBetweenTheMcaAndItsMccFilesIsRecovered(@TempDir Path w) throws IOException {
        Lazy lazy = world(w, true, false);
        Path leftover = mccOf(w, 0, 0, OVERSIZED);

        int exit = runWith(cli -> ((ConvertCommand) cli.getSubcommands().get("convert").getCommand())
                .afterMcaDeleted = mca -> {
                    if (mca.getFileName().toString().equals("r.0.0.mca")
                            && mca.getParent().getFileName().toString().equals("region")
                            && mca.toString().contains("overworld")) {
                        throw new UncheckedIOException(new IOException("simulated crash"));
                    }
                }, "convert", w.toString());
        assertThat(exit).isEqualTo(1);
        assertThat(file(w, REGION, 0, 0, "mca")).doesNotExist();
        assertThat(leftover).as("the .mcc of the deleted .mca").exists();
        assertThat(file(w, REGION, 0, 0, "strata")).exists();
        Path crashed = copyOf(w);

        assertThat(run("convert", w.toString())).as(err).isZero();
        assertThat(out).contains("info:").contains(leftover.getFileName().toString());
        assertThat(leftover).doesNotExist();
        assertThat(glob(w, ".mcc")).isEmpty();
        assertThat(run("export", w.toString())).as(err).isZero();
        assertThat(TestWorlds.allRawChunks(w)).isEqualTo(lazy.effective());

        // export does not need convert to run first
        assertThat(run("export", crashed.toString())).as(err).isZero();
        assertThat(mccOf(crashed, 0, 0, OVERSIZED)).doesNotExist();
        assertThat(TestWorlds.allRawChunks(crashed)).isEqualTo(lazy.effective());
    }

    // ---- other dead files ----------------------------------------------------------------------------------------

    /** A newer record of the second internal chunk of region (0, 0), so that the region has a {@code .strata}. */
    private static Map<String, Chunk> addRecord(Path w, Map<String, Chunk> effective, int slot) throws IOException {
        byte[] raw = TestWorlds.payload(31);
        try (RegionContainer container = RegionContainer.open(file(w, REGION, 0, 0, "strata"), 0, 0, NO_SYNC)) {
            container.write(slot & 31, slot >> 5, ChunkCodec.encode(raw, 0, raw.length, CodecId.ZSTD, 3, null), NEWER);
        }
        effective.put(key(0, 0, slot), new Chunk(NEWER, raw));
        return effective;
    }

    private static int secondInternalSlot(Path mca, int not) throws IOException {
        try (AnvilRegionReader reader = AnvilRegionReader.open(mca)) {
            return reader.presentIndexes().filter(i -> i != OVERSIZED && i != not).findFirst().orElseThrow();
        }
    }

    @Test
    void aStaleMccNextToAnInternalStubIsDeletedAfterTheProof(@TempDir Path w) throws IOException {
        Lazy lazy = world(w, false, false);
        int slot = internalSlot(file(w, REGION, 0, 0, "mca"));
        addRecord(w, lazy.effective(), secondInternalSlot(file(w, REGION, 0, 0, "mca"), slot));
        Path stale = mccOf(w, 0, 0, slot);
        Files.writeString(stale, "left by a vanilla server that shrank this chunk");
        Path other = copyOf(w);

        assertThat(run("export", w.toString())).as(err).isZero();
        assertThat(out).contains("info:").contains(stale.getFileName().toString()).contains("internal");
        assertThat(stale).doesNotExist();
        assertThat(TestWorlds.allRawChunks(w)).isEqualTo(lazy.effective());

        assertThat(run("convert", other.toString())).as(err).isZero();
        assertThat(out).contains("info:").contains(stale.getFileName().toString());
        assertThat(glob(other, ".mcc")).isEmpty();
        assertThat(glob(other, ".mca")).isEmpty();
    }

    @Test
    void aStaleMccIsKeptWithKeepOriginal(@TempDir Path w) throws IOException {
        Lazy lazy = world(w, false, false);
        int slot = internalSlot(file(w, REGION, 0, 0, "mca"));
        addRecord(w, lazy.effective(), secondInternalSlot(file(w, REGION, 0, 0, "mca"), slot));
        Path stale = mccOf(w, 0, 0, slot);
        Files.writeString(stale, "left by a vanilla server that shrank this chunk");

        assertThat(run("convert", "--keep-original", w.toString())).as(err).isZero();

        assertThat(stale).exists();
        assertThat(glob(w, ".mca")).isNotEmpty();
        assertThat(out).doesNotContain(stale.getFileName().toString());
    }

    // ---- an .mcc that may be the only copy is still refused and kept -----------------------------------------------

    @Test
    void anMccInAnUnlistedSlotThatTheStrataDoesNotCoverIsStillRefusedAndKept(@TempDir Path w) throws IOException {
        TestWorlds.synthetic(w);
        assertThat(run("convert", w.toString())).as(err).isZero(); // everything is in .strata files now
        Path strata = file(w, REGION, 0, 0, "strata");
        int slot = 0;
        try (RegionContainer container = RegionContainer.openReadOnly(strata, 0, 0)) {
            while (container.entry(slot & 31, slot >> 5).isPresent()) {
                slot++;
            }
        }
        Path stray = mccOf(w, 0, 0, slot); // no .mca, no record, no tombstone: it may be the only copy of a chunk
        Files.writeString(stray, "maybe the only copy");
        byte[] strataBytes = Files.readAllBytes(strata);

        for (String command : new String[] {"convert", "export"}) {
            assertThat(run(command, w.toString())).as(command).isEqualTo(1);
            assertThat(err).as(command).contains(stray.getFileName().toString()).contains("only copy");
            assertThat(stray).as(command).exists();
            assertThat(strata).as(command).hasBinaryContent(strataBytes);
            assertThat(file(w, REGION, 0, 0, "mca")).as(command).doesNotExist();
        }
    }

    // ---- round 3: nothing may turn a leftover into a stray ----------------------------------------------------------

    /** Window B: the new {@code .mca} (without the deleted oversized chunk), the {@code .strata}, the old .mcc. */
    private static void windowB(DeadMccLeftoversTest test, Path w) throws IOException {
        Path leftover = mccOf(w, 0, 0, OVERSIZED);
        byte[] old = Files.readAllBytes(leftover);
        assertThat(test.run("export", "--keep-strata", w.toString())).as(test.err).isZero();
        Files.write(leftover, old);
        assertThat(file(w, REGION, 0, 0, "strata")).exists();
    }

    private static final Disk.Deleter FAILS = file -> {
        throw new IOException("disk error");
    };

    @Test
    void aConvertThatCrashesAfterTheMcaWasDeletedStillKnowsWhyTheMccIsDead(@TempDir Path w) throws IOException {
        Lazy lazy = world(w, true, false);
        Path leftover = mccOf(w, 0, 0, OVERSIZED);
        windowB(this, w);

        // the .strata is rewritten (the new .mca has chunks that it has no entry for), and then convert crashes
        int exit = runWith(cli -> ((ConvertCommand) cli.getSubcommands().get("convert").getCommand())
                .afterMcaDeleted = mca -> {
                    if (mca.toString().contains("overworld") && mca.getFileName().toString().equals("r.0.0.mca")
                            && mca.getParent().getFileName().toString().equals("region")) {
                        throw new UncheckedIOException(new IOException("simulated crash"));
                    }
                }, "convert", w.toString());
        assertThat(exit).isEqualTo(1);
        Path strata = file(w, REGION, 0, 0, "strata");
        assertThat(file(w, REGION, 0, 0, "mca")).doesNotExist();
        assertThat(leftover).exists();
        try (RegionContainer container = RegionContainer.openReadOnly(strata, 0, 0)) {
            assertThat(container.entry(TestWorlds.OVERSIZED_X, TestWorlds.OVERSIZED_Z))
                    .as("the tombstone that makes the leftover dead data is in the new .strata")
                    .hasValueSatisfying(entry -> assertThat(entry.tombstone()).isTrue());
        }
        Path crashed = copyOf(w);

        assertThat(run("convert", w.toString())).as(err).isZero();
        assertThat(leftover).doesNotExist();
        assertThat(run("export", crashed.toString())).as(err).isZero();
        assertThat(mccOf(crashed, 0, 0, OVERSIZED)).doesNotExist();
        assertThat(TestWorlds.allRawChunks(crashed)).isEqualTo(lazy.effective());
    }

    @Test
    void aConvertWhoseMccDeletionFailsLeavesAFileThatTheNextRunDeletes(@TempDir Path w) throws IOException {
        Lazy lazy = world(w, true, false);
        Path leftover = mccOf(w, 0, 0, OVERSIZED);
        windowB(this, w);

        int exit = runWith(cli -> ((ConvertCommand) cli.getSubcommands().get("convert").getCommand()).deleter =
                file -> file.toString().endsWith(".mcc") ? FAILS.delete(file) : Files.deleteIfExists(file),
                "convert", w.toString());

        assertThat(exit).isEqualTo(1);
        assertThat(err).contains("disk error").contains(leftover.getFileName().toString());
        assertThat(file(w, REGION, 0, 0, "mca")).doesNotExist();
        assertThat(leftover).exists();
        assertThat(run("convert", w.toString())).as(err).isZero();
        assertThat(leftover).doesNotExist();
        assertThat(run("export", w.toString())).as(err).isZero();
        assertThat(TestWorlds.allRawChunks(w)).isEqualTo(lazy.effective());
    }

    @Test
    void aLeftoverThatCannotBeDeletedKeepsTheStrataAndTheProtection(@TempDir Path w) throws IOException {
        Lazy lazy = world(w, true, false);
        Path leftover = mccOf(w, 0, 0, OVERSIZED);
        Path strata = file(w, REGION, 0, 0, "strata");
        windowB(this, w); // the .mca already holds the merged chunks: only the dead .mcc is left to remove

        int exit = runWith(cli -> ((ExportCommand) cli.getSubcommands().get("export").getCommand()).deleter = FAILS,
                "export", w.toString());

        assertThat(exit).isEqualTo(1);
        assertThat(err).contains("disk error").contains(leftover.getFileName().toString()).contains(".strata was kept");
        assertThat(strata).as("the tombstone is what makes the leftover dead").exists();
        assertThat(leftover).exists();
        assertThat(WorldGuard.isArmed(w)).as("the world stays protected while .strata files remain").isTrue();

        assertThat(run("export", w.toString())).as(err).isZero();
        assertThat(leftover).doesNotExist();
        assertThat(strata).doesNotExist();
        assertThat(WorldGuard.isArmed(w)).isFalse();
        assertThat(TestWorlds.allRawChunks(w)).isEqualTo(lazy.effective());
    }

    @Test
    void anOldMccThatCannotBeDeletedAfterThePublishKeepsTheStrata(@TempDir Path w) throws IOException {
        Lazy lazy = world(w, true, false);
        Path leftover = mccOf(w, 0, 0, OVERSIZED);
        Path strata = file(w, REGION, 0, 0, "strata");

        int exit = runWith(cli -> ((ExportCommand) cli.getSubcommands().get("export").getCommand()).deleter = FAILS,
                "export", w.toString());

        assertThat(exit).isEqualTo(1);
        assertThat(file(w, REGION, 0, 0, "mca")).as("the new .mca is in place").exists();
        assertThat(strata).exists();
        assertThat(leftover).exists();
        assertThat(WorldGuard.isArmed(w)).isTrue();

        assertThat(run("export", w.toString())).as(err).isZero();
        assertThat(leftover).doesNotExist();
        assertThat(strata).doesNotExist();
        assertThat(TestWorlds.allRawChunks(w)).isEqualTo(lazy.effective());
    }

    @Test
    void aLeftoverOfARegionThatOnlyHasTombstonesIsNotLeftWithoutItsStrata(@TempDir Path w) throws IOException {
        TestWorlds.synthetic(w);
        Map<String, Chunk> effective = TestWorlds.allRawChunks(w);
        Path strata = file(w, REGION, 0, 0, "strata");
        try (RegionContainer container = RegionContainer.open(strata, 0, 0, NO_SYNC)) {
            container.delete(TestWorlds.OVERSIZED_X, TestWorlds.OVERSIZED_Z, NEWER);
        }
        Files.delete(file(w, REGION, 0, 0, "mca")); // only the tombstone is left of the region, and its .mcc
        effective.keySet().removeIf(k -> k.startsWith(REGION + "/r.0.0.mca#"));
        Path leftover = mccOf(w, 0, 0, OVERSIZED);
        assertThat(leftover).exists();

        int exit = runWith(cli -> ((ExportCommand) cli.getSubcommands().get("export").getCommand()).deleter = FAILS,
                "export", w.toString());

        assertThat(exit).isEqualTo(1);
        assertThat(strata).exists();
        assertThat(leftover).exists();
        assertThat(WorldGuard.isArmed(w)).isTrue();

        assertThat(run("export", w.toString())).as(err).isZero();
        assertThat(leftover).doesNotExist();
        assertThat(strata).doesNotExist();
        assertThat(TestWorlds.allRawChunks(w)).isEqualTo(effective);
    }

    // ---- C-I2: an export of a region whose every chunk is deleted leaves an empty .mca and a dead .mcc ----------

    /** Every chunk of r.0.0.mca, the oversized one in its .mcc included, has a tombstone in the .strata. */
    private static Map<String, Chunk> everyChunkTombstoned(Path w) throws IOException {
        TestWorlds.synthetic(w);
        Map<String, Chunk> effective = TestWorlds.allRawChunks(w);
        Path mca = file(w, REGION, 0, 0, "mca");
        int[] all;
        try (AnvilRegionReader reader = AnvilRegionReader.open(mca)) {
            all = reader.presentIndexes().toArray();
        }
        try (RegionContainer container = RegionContainer.open(file(w, REGION, 0, 0, "strata"), 0, 0, NO_SYNC)) {
            for (int index : all) {
                container.delete(index & 31, index >> 5, NEWER);
            }
        }
        effective.keySet().removeIf(k -> k.startsWith(REGION + "/r.0.0.mca#"));
        return effective;
    }

    @Test
    void anEmptiedRegionWhoseOldMccCouldNotBeDeletedIsFinishedByTheNextExport(@TempDir Path w) throws IOException {
        Map<String, Chunk> effective = everyChunkTombstoned(w);
        Path leftover = mccOf(w, 0, 0, OVERSIZED);
        Path strata = file(w, REGION, 0, 0, "strata");

        int exit = runWith(cli -> ((ExportCommand) cli.getSubcommands().get("export").getCommand()).deleter = FAILS,
                "export", w.toString());

        assertThat(exit).isEqualTo(1);
        assertThat(leftover).exists();
        assertThat(strata).exists();
        assertThat(out).as("the .mca was replaced: not 'left as they were'")
                .doesNotContain("left as they were")
                .contains("could not be removed");

        assertThat(run("export", w.toString())).as(err).isZero();
        assertThat(err).doesNotContain("header lists no chunks");
        assertThat(leftover).doesNotExist();
        assertThat(strata).doesNotExist();
        assertThat(WorldGuard.isArmed(w)).as("the world can be disarmed").isFalse();
        assertThat(TestWorlds.allRawChunks(w)).isEqualTo(effective);
    }

    @Test
    void anEmptiedRegionThatCrashedAfterTheMcaMoveIsFinishedByTheNextExport(@TempDir Path w) throws IOException {
        Map<String, Chunk> effective = everyChunkTombstoned(w);
        Path leftover = mccOf(w, 0, 0, OVERSIZED);

        int exit = runWith(cli -> ((ExportCommand) cli.getSubcommands().get("export").getCommand()).afterMcaMoved =
                CRASH, "export", w.toString());
        assertThat(exit).isEqualTo(1);
        assertThat(leftover).exists();
        assertThat(Files.size(file(w, REGION, 0, 0, "mca"))).as("the new, empty .mca is in place").isLessThan(8193);

        assertThat(run("export", w.toString())).as(err).isZero();
        assertThat(leftover).doesNotExist();
        assertThat(file(w, REGION, 0, 0, "strata")).doesNotExist();
        assertThat(WorldGuard.isArmed(w)).isFalse();
        assertThat(TestWorlds.allRawChunks(w)).isEqualTo(effective);
    }

    @Test
    void anEmptiedRegionLeftWithADeadMccIsAlsoFinishedByConvert(@TempDir Path w) throws IOException {
        everyChunkTombstoned(w);
        Path leftover = mccOf(w, 0, 0, OVERSIZED);
        runWith(cli -> ((ExportCommand) cli.getSubcommands().get("export").getCommand()).deleter = FAILS,
                "export", w.toString());
        assertThat(leftover).exists();

        assertThat(run("convert", w.toString())).as(err).isZero();

        assertThat(err).doesNotContain("header lists no chunks");
        assertThat(leftover).doesNotExist();
        assertThat(file(w, REGION, 0, 0, "mca")).doesNotExist();
    }

    @Test
    void anEmptyHeaderNextToAnMccThatNothingCoversIsStillRefused(@TempDir Path w) throws IOException {
        everyChunkTombstoned(w);
        runWith(cli -> ((ExportCommand) cli.getSubcommands().get("export").getCommand()).deleter = FAILS,
                "export", w.toString());
        int unknown = 0;
        try (RegionContainer container = RegionContainer.openReadOnly(file(w, REGION, 0, 0, "strata"), 0, 0)) {
            while (container.entry(unknown & 31, unknown >> 5).isPresent()) {
                unknown++;
            }
        }
        Path stray = mccOf(w, 0, 0, unknown); // the .strata knows nothing about its chunk: it may be the only copy
        Files.write(stray, new byte[] {1, 2, 3});

        assertThat(run("export", w.toString())).isEqualTo(1);
        assertThat(stray).exists();
        assertThat(file(w, REGION, 0, 0, "strata")).exists();
    }

    // ---- N3: --quarantine-unreadable settles an .mcc whose stub cannot be read --------------------------------------

    /** Sets the compression byte of the stub of slot {@code index} in {@code mca} to an unknown value. */
    private static void damageStub(Path mca, int index) throws IOException {
        try (FileChannel ch = FileChannel.open(mca, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            ByteBuffer entry = ByteBuffer.allocate(4);
            ch.read(entry, 4L * index);
            long sector = entry.getInt(0) >>> 8;
            ch.write(ByteBuffer.wrap(new byte[] {77}), sector * 4096 + 4);
        }
    }

    @Test
    void anMccWhoseStubCannotBeReadIsSettledByTheQuarantinedCopy(@TempDir Path w) throws IOException {
        Lazy lazy = world(w, true, false); // the oversized chunk (its c.5.7.mcc) has a tombstone: no server reads it
        Path mca = file(w, REGION, 0, 0, "mca");
        Path mcc = mccOf(w, 0, 0, OVERSIZED);
        damageStub(mca, OVERSIZED); // its compression can no longer be told: which .mcc is in use is unknown
        byte[] oldMca = Files.readAllBytes(mca);
        byte[] oldMcc = Files.readAllBytes(mcc);

        assertThat(run("convert", w.toString())).isEqualTo(1);
        assertThat(err).contains("--quarantine-unreadable");
        assertThat(mca).hasBinaryContent(oldMca);

        assertThat(run("convert", "--quarantine-unreadable", w.toString())).as(err).isZero();

        assertThat(mca).doesNotExist();
        assertThat(mcc).doesNotExist();
        Path kept;
        try (Stream<Path> runs = Files.list(w.resolve("strata/quarantine"))) {
            kept = runs.findFirst().orElseThrow().resolve(REGION);
        }
        assertThat(kept.resolve("r.0.0.mca")).hasBinaryContent(oldMca);
        assertThat(kept.resolve(mcc.getFileName())).hasBinaryContent(oldMcc);
        assertThat(out).contains(mcc.getFileName().toString());
        assertThat(run("convert", "--quarantine-unreadable", w.toString())).as("settled for good: " + err).isZero();
        assertThat(run("export", w.toString())).as(err).isZero();
        assertThat(TestWorlds.allRawChunks(w)).isEqualTo(lazy.effective());
    }

    @Test
    void aStrayMccNextToACorruptedRecordSaysSo(@TempDir Path w) throws IOException {
        TestWorlds.synthetic(w);
        Path mca = file(w, REGION, 0, 0, "mca");
        Path strata = file(w, REGION, 0, 0, "strata");
        int big = freeSlot(mca);
        int other = internalSlot(mca);
        byte[] raw = new byte[1_300_000];
        new Random(7).nextBytes(raw);
        byte[] small = TestWorlds.payload(31);
        try (RegionContainer container = RegionContainer.open(strata, 0, 0, NO_SYNC)) {
            container.write(big & 31, big >> 5, ChunkCodec.encode(raw, 0, raw.length, CodecId.ZSTD, 3, null), NEWER);
            container.write(other & 31, other >> 5, ChunkCodec.encode(small, 0, small.length, CodecId.ZSTD, 3, null),
                    NEWER);
        }
        Path leftover = mccOf(w, 0, 0, big);
        Files.writeString(leftover, "what a crashed export left");
        long position;
        try (RegionContainer container = RegionContainer.openReadOnly(strata, 0, 0)) {
            var entry = container.entry(big & 31, big >> 5).orElseThrow();
            position = entry.offset() + 32 + entry.bodyLength() / 2;
        }
        try (FileChannel channel = FileChannel.open(strata, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            ByteBuffer one = ByteBuffer.allocate(1);
            channel.read(one, position);
            channel.write(ByteBuffer.wrap(new byte[] {(byte) (one.get(0) ^ 1)}), position);
        }
        ConvertExportTest.dropCheckpoint(strata, 0, 0); // the scan on open then finds the damaged record in the middle

        assertThat(run("export", w.toString())).isEqualTo(1);

        assertThat(err).contains(leftover.getFileName().toString()).contains("corrupted").contains("only copy");
        assertThat(leftover).exists();
    }

    // ---- the minor items ------------------------------------------------------------------------------------------

    @Test
    void keepOriginalWarnsAboutAnMccThatMayBeTheOnlyCopy(@TempDir Path w) throws IOException {
        TestWorlds.synthetic(w);
        try (FileChannel channel = FileChannel.open(file(w, REGION, 0, 0, "mca"), StandardOpenOption.WRITE)) {
            channel.write(ByteBuffer.allocate(4), 4L * OVERSIZED); // the header forgot the oversized chunk
        }
        Path mcc = mccOf(w, 0, 0, OVERSIZED);

        assertThat(run("convert", "--keep-original", w.toString())).as(err).isZero();

        assertThat(err).contains("warning").contains(mcc.getFileName().toString());
        assertThat(mcc).exists();
        assertThat(file(w, REGION, 0, 0, "mca")).exists();
    }

    @Test
    void forcingAFileWorksOnAFileThatCannotBeWritten(@TempDir Path dir) throws IOException {
        Path file = Files.writeString(dir.resolve("r.0.0.strata"), "data");
        Disk.force(file);

        assumeThat(file.getFileSystem().supportedFileAttributeViews()).contains("posix");
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("r--r--r--"));
        assumeThat(Files.isWritable(file)).as("running as root, permissions do not apply").isFalse();
        Disk.force(file, true); // opened for writing where that is allowed, else for reading
        // Windows flushes nothing through a read-only handle, and Java reports success: that must not pass for a sync.
        assertThatThrownBy(() -> Disk.force(file, false)).isInstanceOf(IOException.class)
                .hasMessageContaining("cannot be opened for writing");
    }
}
