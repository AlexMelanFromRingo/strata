package org.alex_melan.strata.cli;

import static org.alex_melan.strata.cli.ConvertExportTest.NO_SYNC;
import static org.alex_melan.strata.cli.ConvertExportTest.REGION;
import static org.alex_melan.strata.cli.ConvertExportTest.file;
import static org.alex_melan.strata.cli.ConvertExportTest.glob;
import static org.assertj.core.api.Assertions.assertThat;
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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

/**
 * Ruling R17-c. An {@code .mcc} is needed iff the current {@code .mca} header lists its slot as external, or the slot is
 * not listed and the {@code .strata} has nothing (no record, no tombstone) for that chunk: then it may be the only copy.
 * Every other {@code .mcc} is dead data (a record or tombstone covers its chunk, or the header lists the slot as
 * internal): the leftover of an interrupted export or convert, or a stale vanilla artifact. It never blocks a region and
 * is deleted after the merged proof.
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
        Disk.force(file); // opened for writing where that is allowed (Windows needs it), else for reading
    }
}
