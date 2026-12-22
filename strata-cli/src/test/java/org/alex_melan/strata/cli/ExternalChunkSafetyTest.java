package org.alex_melan.strata.cli;

import static org.alex_melan.strata.cli.ConvertExportTest.NO_SYNC;
import static org.alex_melan.strata.cli.ConvertExportTest.REGION;
import static org.alex_melan.strata.cli.ConvertExportTest.contentsOf;
import static org.alex_melan.strata.cli.ConvertExportTest.file;
import static org.alex_melan.strata.cli.ConvertExportTest.glob;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.function.Consumer;
import java.util.stream.Stream;
import java.util.zip.GZIPOutputStream;
import net.jpountz.lz4.LZ4BlockOutputStream;
import org.alex_melan.strata.cli.TestWorlds.Chunk;
import org.alex_melan.strata.format.anvil.AnvilRegionReader;
import org.alex_melan.strata.format.anvil.AnvilRegionReader.Storage;
import org.alex_melan.strata.format.codec.ChunkCodec;
import org.alex_melan.strata.format.codec.CodecId;
import org.alex_melan.strata.format.container.RegionContainer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import picocli.CommandLine;

/**
 * Review round of R17 (controller ruling R17-b): {@code .mcc} files belong to the chunk whose header slot refers to
 * them and are read with the compression version of that slot's stub. Neither a {@code .mcc} that no slot refers to
 * nor one that a crash would leave under a stub with another compression may be touched or produced.
 */
class ExternalChunkSafetyTest {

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

    // ---- fixtures ------------------------------------------------------------------------------------------------

    private record Oversized(Map<String, Chunk> effective, byte[] mccBefore, int other) {}

    /** The compressed stream of {@code raw} as the stub version says (1 gzip, 2 zlib, 3 none, 4 lz4). */
    private static byte[] compress(int version, byte[] raw) throws IOException {
        if (version == 3) {
            return raw;
        }
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (OutputStream out = switch (version) {
            case 1 -> new GZIPOutputStream(bytes);
            case 2 -> new java.util.zip.DeflaterOutputStream(bytes);
            case 4 -> new LZ4BlockOutputStream(bytes);
            default -> throw new IllegalArgumentException("version " + version);
        }) {
            out.write(raw);
        }
        return bytes.toByteArray();
    }

    private static String key(String dir, int rx, int rz, int index) {
        return dir + "/r." + rx + "." + rz + ".mca#" + (index & 31) + "," + (index >> 5);
    }

    /**
     * The synthetic world whose region (0, 0) has its oversized chunk stored with the given compression (as Paper's
     * {@code region-file-compression} makes it), and a {@code .strata} with a newer record of ANOTHER chunk, so that
     * the oversized one is only in the {@code .mca}. Optionally the {@code .strata} also holds {@code coverWith} as a
     * newer version of the oversized chunk.
     */
    private static Oversized world(Path w, int version, byte[] coverWith) throws IOException {
        TestWorlds.synthetic(w);
        Path dir = w.resolve(REGION);
        Path mca = file(w, REGION, 0, 0, "mca");
        Path mcc = dir.resolve("c.5.7.mcc");
        byte[] raw;
        int other;
        try (AnvilRegionReader reader = AnvilRegionReader.open(mca)) {
            raw = reader.readRaw(TestWorlds.OVERSIZED_X, TestWorlds.OVERSIZED_Z);
            other = reader.presentIndexes().filter(i -> i != OVERSIZED).findFirst().orElseThrow();
        }
        if (version != 2) {
            Files.write(mcc, compress(version, raw));
            try (FileChannel channel = FileChannel.open(mca, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
                ByteBuffer entry = ByteBuffer.allocate(4);
                channel.read(entry, 4L * OVERSIZED);
                long sector = entry.getInt(0) >>> 8;
                channel.write(ByteBuffer.wrap(new byte[] {(byte) (version | 128)}), sector * 4096 + 4);
            }
            try (AnvilRegionReader reader = AnvilRegionReader.open(mca)) {
                assertThat(reader.storage(TestWorlds.OVERSIZED_X, TestWorlds.OVERSIZED_Z))
                        .isEqualTo(new Storage(version, true));
                assertThat(reader.readRaw(TestWorlds.OVERSIZED_X, TestWorlds.OVERSIZED_Z)).isEqualTo(raw);
            }
        }
        Map<String, Chunk> effective = TestWorlds.allRawChunks(w);
        byte[] newer = TestWorlds.payload(4242);
        try (RegionContainer container = RegionContainer.open(file(w, REGION, 0, 0, "strata"), 0, 0, NO_SYNC)) {
            container.write(other & 31, other >> 5, ChunkCodec.encode(newer, 0, newer.length, CodecId.ZSTD, 3, null),
                    NEWER);
            effective.put(key(REGION, 0, 0, other), new Chunk(NEWER, newer));
            if (coverWith != null) {
                container.write(TestWorlds.OVERSIZED_X, TestWorlds.OVERSIZED_Z,
                        ChunkCodec.encode(coverWith, 0, coverWith.length, CodecId.ZSTD, 3, null), NEWER + 1);
                effective.put(key(REGION, 0, 0, OVERSIZED), new Chunk(NEWER + 1, coverWith));
            }
        }
        return new Oversized(effective, Files.readAllBytes(mcc), other);
    }

    private static Map<Path, byte[]> dimensions(Path w) throws IOException {
        Map<Path, byte[]> data = contentsOf(w);
        data.keySet().removeIf(p -> !p.startsWith(w.resolve("dimensions")));
        return data;
    }

    private static void assertUnchanged(String what, Map<Path, byte[]> before, Map<Path, byte[]> after) {
        assertThat(after.keySet()).as(what).isEqualTo(before.keySet());
        before.forEach((path, bytes) -> assertThat(after.get(path)).as(what + " " + path).isEqualTo(bytes));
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

    private static Storage storageOfOversized(Path w) throws IOException {
        try (AnvilRegionReader reader = AnvilRegionReader.open(file(w, REGION, 0, 0, "mca"))) {
            return reader.storage(TestWorlds.OVERSIZED_X, TestWorlds.OVERSIZED_Z);
        }
    }

    // ---- an .mcc that the header does not refer to is never deleted -----------------------------------------------

    private static void wipeSlot(Path mca, int index) throws IOException {
        try (FileChannel channel = FileChannel.open(mca, StandardOpenOption.WRITE)) {
            channel.write(ByteBuffer.allocate(4), 4L * index);
        }
    }

    @Test
    void anMccThatNoHeaderSlotRefersToIsReportedAndEverythingIsKept(@TempDir Path w) throws IOException {
        world(w, 2, null);
        wipeSlot(file(w, REGION, 0, 0, "mca"), OVERSIZED); // the .mcc still holds that chunk
        Path mcc = w.resolve(REGION).resolve("c.5.7.mcc");
        assertThat(mcc).exists();

        for (String command : List.of("export", "convert")) {
            Map<Path, byte[]> before = dimensions(w);
            assertThat(run(command, w.toString())).as(command).isEqualTo(1);
            assertThat(err).as(command).contains(REGION + "/c.5.7.mcc").contains("no chunk")
                    .contains("as external");
            Map<Path, byte[]> after = dimensions(w);
            for (Path kept : List.of(mcc, file(w, REGION, 0, 0, "mca"), file(w, REGION, 0, 0, "strata"))) {
                assertThat(after.get(kept)).as(command + " " + kept).isEqualTo(before.get(kept));
            }
        }
    }

    @Test
    void aPartlyWipedHeaderStopsConvertEvenWithoutAStrata(@TempDir Path w) throws IOException {
        TestWorlds.synthetic(w);
        Path mca = file(w, REGION, 0, 0, "mca");
        wipeSlot(mca, OVERSIZED);
        Path mcc = w.resolve(REGION).resolve("c.5.7.mcc");
        byte[] mccBytes = Files.readAllBytes(mcc);
        byte[] mcaBytes = Files.readAllBytes(mca);

        assertThat(run("convert", w.toString())).isEqualTo(1);

        assertThat(err).contains(REGION + "/c.5.7.mcc");
        assertThat(mcc).hasBinaryContent(mccBytes);
        assertThat(mca).hasBinaryContent(mcaBytes);
        assertThat(file(w, REGION, 0, 0, "strata")).doesNotExist();
        assertThat(glob(w, ".tmp")).isEmpty();

        // nothing is deleted with --keep-original, so there is nothing to protect: the region is converted
        assertThat(run("convert", "--keep-original", w.toString())).as(err).isZero();
        assertThat(mcc).hasBinaryContent(mccBytes);
        assertThat(mca).hasBinaryContent(mcaBytes);
    }

    @Test
    void anMccThatTheHeaderRefersToIsStillDeletedWithItsMca(@TempDir Path w) throws IOException {
        TestWorlds.synthetic(w);

        assertThat(run("convert", w.toString())).as(err).isZero();

        assertThat(glob(w, ".mcc")).isEmpty();
        assertThat(glob(w, ".mca")).isEmpty();
    }

    // ---- an external chunk is carried over with its own compression -----------------------------------------------

    @ParameterizedTest
    @ValueSource(ints = {1, 3, 4})
    void aNonZlibExternalChunkIsCarriedOverByteForByte(int version, @TempDir Path w) throws IOException {
        Oversized fixture = world(w, version, null);
        Path mcc = w.resolve(REGION).resolve("c.5.7.mcc");

        assertThat(run("export", w.toString())).as(err).isZero();

        assertThat(TestWorlds.allRawChunks(w)).isEqualTo(fixture.effective());
        assertThat(storageOfOversized(w)).isEqualTo(new Storage(version, true));
        assertThat(mcc).hasBinaryContent(fixture.mccBefore());
        assertThat(glob(w, ".strata")).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 3, 4})
    void aCrashAfterTheMccFilesWereMovedLeavesEveryChunkReadable(int version, @TempDir Path w) throws IOException {
        Oversized fixture = world(w, version, null);
        Path mcc = w.resolve(REGION).resolve("c.5.7.mcc");

        // the files of a crash between the moves of the .mcc files and the move of the .mca
        int exit = runWith(cli -> ((ExportCommand) cli.getSubcommands().get("export").getCommand())
                .afterExternalsMoved = mca -> {
                    throw new UncheckedIOException(new IOException("simulated crash"));
                }, "export", w.toString());
        assertThat(exit).isEqualTo(1);
        assertThat(file(w, REGION, 0, 0, "strata")).as("not deleted before the .mca is in place").exists();
        assertThat(storageOfOversized(w)).as("the old .mca is still the one in place").isEqualTo(
                new Storage(version, true));
        assertThat(mcc).as("the .mcc that is on disk reads with the stub that refers to it")
                .hasBinaryContent(fixture.mccBefore());
        Path crashed = w.resolveSibling(w.getFileName() + "-crashed");
        copyTree(w, crashed);

        // every command works on that state
        assertThat(run("verify", w.toString())).as(err).isZero();
        assertThat(run("export", w.toString())).as(err).isZero();
        assertThat(TestWorlds.allRawChunks(w)).isEqualTo(fixture.effective());

        assertThat(run("convert", crashed.toString())).as(err).isZero();
        assertThat(glob(crashed, ".mca")).isEmpty();
        assertThat(run("export", crashed.toString())).as(err).isZero();
        assertThat(TestWorlds.allRawChunks(crashed)).isEqualTo(fixture.effective());
    }

    // ---- a chunk from the .strata never overwrites an .mcc of another compression ---------------------------------

    @Test
    void aNewExternalChunkThatWouldOverwriteANonZlibMccRefusesTheRegion(@TempDir Path w) throws IOException {
        byte[] bigger = new byte[1_300_000];
        new Random(5).nextBytes(bigger);
        Oversized fixture = world(w, 4, bigger);
        Map<Path, byte[]> before = dimensions(w);

        assertThat(run("export", w.toString())).isEqualTo(1);

        assertThat(err).contains(REGION + "/c.5.7.mcc").contains("lz4");
        assertUnchanged("export", before, dimensions(w));
        assertThat(w.resolve(REGION).resolve("r.0.0.export.tmp")).doesNotExist();

        // convert does not write .mcc files: it moves the newer record into the .strata and removes the old ones
        assertThat(run("convert", w.toString())).as(err).isZero();
        assertThat(glob(w, ".mcc")).isEmpty();
        assertThat(run("verify", w.toString())).as(err).isZero();
        assertThat(fixture.effective()).containsKey(key(REGION, 0, 0, OVERSIZED));
    }

    @Test
    void aNewExternalChunkMayOverwriteAnMccThatIsZlibAlready(@TempDir Path w) throws IOException {
        byte[] bigger = new byte[1_300_000];
        new Random(5).nextBytes(bigger);
        Oversized fixture = world(w, 2, bigger);

        assertThat(run("export", w.toString())).as(err).isZero();

        assertThat(TestWorlds.allRawChunks(w)).isEqualTo(fixture.effective());
        assertThat(storageOfOversized(w)).isEqualTo(new Storage(2, true));
    }

    @Test
    void theOldMccFilesGoOnlyAfterTheNewMcaIsProven(@TempDir Path w) throws IOException {
        // the oversized chunk is deleted in the .strata: its .mcc is an orphan once the new .mca is in place
        TestWorlds.synthetic(w);
        try (RegionContainer container = RegionContainer.open(file(w, REGION, 0, 0, "strata"), 0, 0, NO_SYNC)) {
            container.delete(TestWorlds.OVERSIZED_X, TestWorlds.OVERSIZED_Z, NEWER);
        }
        Path mcc = w.resolve(REGION).resolve("c.5.7.mcc");
        byte[] mccBytes = Files.readAllBytes(mcc);
        Map<Path, byte[]> before = dimensions(w);

        int exit = runWith(cli -> ((ExportCommand) cli.getSubcommands().get("export").getCommand()).beforeProof =
                staged -> {
                    try (FileChannel channel = FileChannel.open(staged, StandardOpenOption.WRITE)) {
                        channel.write(ByteBuffer.wrap(new byte[] {1, 2, 3, 4, 5, 6, 7, 8}), 8192 + 7);
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                }, "export", w.toString());

        assertThat(exit).isEqualTo(1);
        assertThat(mcc).hasBinaryContent(mccBytes);
        assertUnchanged("a failed export", before, dimensions(w));

        assertThat(run("export", w.toString())).as(err).isZero();
        assertThat(mcc).doesNotExist();
    }

    // ---- the .strata is on disk before the .mca goes --------------------------------------------------------------

    @Test
    void theStrataIsForcedToDiskBeforeItsMcaIsDeleted(@TempDir Path w) throws IOException {
        TestWorlds.synthetic(w);
        assertThat(run("convert", "--keep-original", w.toString())).as(err).isZero();
        List<String> forced = new ArrayList<>();
        List<Boolean> mcaStillThere = new ArrayList<>();

        // every chunk of every .mca is covered now: the .strata files are not rewritten, only the .mca files go
        int exit = runWith(cli -> ((ConvertCommand) cli.getSubcommands().get("convert").getCommand()).sync = file -> {
            forced.add(file.getFileName().toString());
            mcaStillThere.add(Files.exists(file.resolveSibling(file.getFileName().toString()
                    .replace(".strata", ".mca"))));
            Disk.force(file);
        }, "convert", w.toString());

        assertThat(exit).as(err).isZero();
        assertThat(glob(w, ".mca")).isEmpty();
        assertThat(forced).hasSize(8).allMatch(name -> name.endsWith(".strata"));
        assertThat(mcaStillThere).as("the .strata was forced while its .mca was still there").doesNotContain(false);
    }

    @Test
    void aStrataThatCannotBeForcedKeepsItsMca(@TempDir Path w) throws IOException {
        TestWorlds.synthetic(w);
        assertThat(run("convert", "--keep-original", w.toString())).as(err).isZero();
        int mcaFiles = glob(w, ".mca").size();

        int exit = runWith(cli -> ((ConvertCommand) cli.getSubcommands().get("convert").getCommand()).sync = file -> {
            throw new IOException("disk error");
        }, "convert", w.toString());

        assertThat(exit).isEqualTo(1);
        assertThat(err).contains("disk error");
        assertThat(glob(w, ".mca")).hasSize(mcaFiles);
    }
}
