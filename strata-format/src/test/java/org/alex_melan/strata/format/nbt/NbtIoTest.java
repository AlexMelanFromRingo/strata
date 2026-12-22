package org.alex_melan.strata.format.nbt;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;
import java.util.zip.GZIPOutputStream;
import org.alex_melan.strata.format.StrataFormatException;
import org.alex_melan.strata.format.nbt.ArrayTags.ByteArrayTag;
import org.alex_melan.strata.format.anvil.AnvilRegionReader;
import org.alex_melan.strata.format.nbt.NumericTags.DoubleTag;
import org.alex_melan.strata.format.nbt.NumericTags.FloatTag;
import org.alex_melan.strata.format.nbt.NumericTags.IntTag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestReporter;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

class NbtIoTest {

    private static final int REAL_CHUNK_SAMPLE = 200;

    // ---- the cases the task brief names --------------------------------------------------------------------------

    @Test
    void roundTripsEveryTagType() throws IOException {
        CompoundTag original = NbtSamples.everyTagType();

        CompoundTag copy = reparse(write("", original));

        assertThat(NbtEquality.semanticEquals(original, copy)).isTrue();
        // raw bits survive, including NaN payloads and the sign of zero
        assertThat(Float.floatToRawIntBits(((FloatTag) copy.get("nanFloat")).value())).isEqualTo(0x7fc01234);
        assertThat(Double.doubleToRawLongBits(((DoubleTag) copy.get("nanDouble")).value()))
                .isEqualTo(0x7ff8000000001234L);
        assertThat(Double.doubleToRawLongBits(((DoubleTag) copy.get("double")).value()))
                .isEqualTo(Double.doubleToRawLongBits(-0.0d));
        // an empty list keeps its declared element type
        assertThat(((ListTag) copy.get("emptyListOfStrings")).elementType()).isEqualTo(Tag.TYPE_STRING);
        assertThat(((ListTag) copy.get("emptyListOfEnd")).elementType()).isEqualTo(Tag.TYPE_END);
    }

    @Test
    @EnabledIfSystemProperty(named = "strata.it.world", matches = ".+")
    void bytesMatchMinecraftForRealChunks(TestReporter reporter) throws IOException {
        Path world = Path.of(System.getProperty("strata.it.world"));
        List<Path> files = mcaFiles(world);
        List<RealChunk> all = new ArrayList<>();
        for (Path mca : files) {
            try (AnvilRegionReader r = AnvilRegionReader.open(mca)) {
                for (int index : r.presentIndexes().toArray()) {
                    all.add(new RealChunk(mca, index));
                }
            }
        }
        assertThat(all).as("chunks in %s", world).isNotEmpty();

        // an even spread over every region file (region, entities, poi, all dimensions), not just the first folder
        int wanted = Math.min(REAL_CHUNK_SAMPLE, all.size());
        List<RealChunk> sample = new ArrayList<>(wanted);
        for (int i = 0; i < wanted; i++) {
            sample.add(all.get((int) ((long) i * all.size() / wanted)));
        }

        int checked = 0;
        long bytes = 0;
        for (RealChunk chunk : sample) {
            byte[] raw;
            try (AnvilRegionReader r = AnvilRegionReader.open(chunk.mca())) {
                raw = r.readRaw(chunk.index() % 32, chunk.index() / 32);
            }
            assertThat(raw).as("%s", chunk).isNotNull();

            DataInputStream in = new DataInputStream(new ByteArrayInputStream(raw));
            CompoundTag parsed = NbtIo.readNamedRoot(in);
            assertThat(in.read()).as("trailing bytes after the root of %s", chunk).isEqualTo(-1);

            byte[] written = write("", parsed);
            assertThat(written).as("serialised bytes of %s", chunk).isEqualTo(raw);
            assertThat(NbtEquality.semanticEquals(parsed, reparse(written)))
                    .as("reparse of %s", chunk)
                    .isTrue();
            checked++;
            bytes += raw.length;
        }
        reporter.publishEntry("real chunks checked", String.valueOf(checked));
        reporter.publishEntry("real chunk bytes", String.valueOf(bytes));
        assertThat(checked).isEqualTo(wanted);
    }

    @Test
    void levelDatGzipRoundTrip(@TempDir Path d) throws IOException {
        Path levelDat = d.resolve("level.dat");
        CompoundTag original = new CompoundTag()
                .put("Data", new CompoundTag().put("LevelName", new StringTag("world")).put("version", new IntTag(4671)));

        NbtIo.writeGzipAtomic(levelDat, original);

        assertThat(Files.readAllBytes(levelDat)).startsWith((byte) 0x1f, (byte) 0x8b);
        assertThat(NbtEquality.semanticEquals(NbtIo.readGzip(levelDat), original)).isTrue();
        try (Stream<Path> files = Files.list(d)) {
            assertThat(files.map(p -> p.getFileName().toString())).containsExactly("level.dat");
        }
    }

    // ---- wire format ---------------------------------------------------------------------------------------------

    @Test
    void writesBigEndianNbtInInsertionOrder() throws IOException {
        CompoundTag root = new CompoundTag().put("z", new IntTag(1)).put("a", new StringTag("hi"));

        byte[] expected = {
            10, 0, 4, 'r', 'o', 'o', 't', // root compound, name "root"
            3, 0, 1, 'z', 0, 0, 0, 1, // int z = 1
            8, 0, 1, 'a', 0, 2, 'h', 'i', // string a = "hi"
            0 // end
        };
        assertThat(write("root", root)).isEqualTo(expected);
    }

    @Test
    void stringsUseJavasModifiedUtf8() throws IOException {
        String tricky = "nul\u0000 \u00e9 \u4e16 \ud83d\ude00";
        ByteArrayOutputStream expected = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(expected);
        out.writeByte(10);
        out.writeUTF("");
        out.writeByte(8);
        out.writeUTF(tricky);
        out.writeUTF(tricky);
        out.writeByte(0);

        CompoundTag root = new CompoundTag().put(tricky, new StringTag(tricky));

        assertThat(write("", root)).isEqualTo(expected.toByteArray());
        assertThat(reparse(expected.toByteArray()).getString(tricky)).hasValue(tricky);
    }

    @Test
    void readNamedRootConsumesExactlyOneRoot() throws IOException {
        byte[] one = write("", new CompoundTag().put("a", new IntTag(1)));
        byte[] two = new byte[one.length + 3];
        System.arraycopy(one, 0, two, 0, one.length);
        two[one.length] = 42;

        DataInputStream in = new DataInputStream(new ByteArrayInputStream(two));
        NbtIo.readNamedRoot(in);

        assertThat(in.readByte()).isEqualTo((byte) 42);
    }

    @Test
    void duplicateKeysLastOneWins() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(bytes);
        out.writeByte(10);
        out.writeUTF("");
        out.writeByte(3);
        out.writeUTF("k");
        out.writeInt(1);
        out.writeByte(3);
        out.writeUTF("k");
        out.writeInt(2);
        out.writeByte(0);

        CompoundTag root = reparse(bytes.toByteArray());

        assertThat(root.size()).isEqualTo(1);
        assertThat(root.get("k")).isEqualTo(new IntTag(2));
    }

    // ---- writing limits ------------------------------------------------------------------------------------------

    @Test
    void stringLimitIs65535ModifiedUtf8Bytes() throws IOException {
        // 3-byte chars: 21845 * 3 = 65535 fits, one more does not
        String fits = "\u0800".repeat(21845);
        CompoundTag ok = new CompoundTag().put("s", new StringTag(fits));
        assertThat(reparse(write("", ok)).getString("s")).hasValue(fits);

        assertThatThrownBy(() -> write("", new CompoundTag().put("s", new StringTag("\u0800".repeat(21846)))))
                .isInstanceOf(StrataFormatException.class)
                .hasMessageContaining("65535");
        // NUL takes two bytes in modified UTF-8: 32768 * 2 = 65536
        assertThatThrownBy(() -> write("", new CompoundTag().put("s", new StringTag("\u0000".repeat(32768)))))
                .isInstanceOf(StrataFormatException.class);
        // the same limit applies to keys and to the root name
        assertThatThrownBy(() -> write("", new CompoundTag().put("k".repeat(65536), new IntTag(1))))
                .isInstanceOf(StrataFormatException.class);
        assertThatThrownBy(() -> write("n".repeat(65536), new CompoundTag())).isInstanceOf(StrataFormatException.class);
    }

    @Test
    void writerRejectsNestingDeeperThanTheReaderAccepts() throws IOException {
        CompoundTag ok = nestedCompounds(NbtIo.MAX_DEPTH);
        assertThat(NbtEquality.semanticEquals(reparse(write("", ok)), ok)).isTrue();

        assertThatThrownBy(() -> write("", nestedCompounds(NbtIo.MAX_DEPTH + 1)))
                .isInstanceOf(StrataFormatException.class)
                .hasMessageContaining("depth");
    }

    // ---- gzip / atomic file replacement --------------------------------------------------------------------------

    @Test
    void writeGzipAtomicReplacesAnExistingFileAndSurvivesAStaleTmp(@TempDir Path d) throws IOException {
        Path levelDat = d.resolve("level.dat");
        Files.writeString(levelDat, "old contents");
        Files.writeString(d.resolve("level.dat.strata.tmp"), "stale garbage from a crashed run");
        CompoundTag replacement = new CompoundTag().put("a", new IntTag(7));

        NbtIo.writeGzipAtomic(levelDat, replacement);

        assertThat(NbtEquality.semanticEquals(NbtIo.readGzip(levelDat), replacement)).isTrue();
        // never written into: it may belong to another writer
        assertThat(d.resolve("level.dat.strata.tmp")).hasContent("stale garbage from a crashed run");
        try (Stream<Path> files = Files.list(d)) {
            assertThat(files.map(p -> p.getFileName().toString()))
                    .containsExactlyInAnyOrder("level.dat", "level.dat.strata.tmp");
        }
    }

    /**
     * Live finding (Task 13, /reload): after a reload two copies of the plugin's classes arm the same level.dat, each
     * under its own class's lock. With one shared temporary file name, one writer truncated the other's file or moved
     * it away under it (NoSuchFileException "level.dat.strata.tmp -> level.dat"). Writers without a common lock must
     * never fail and never leave a torn file.
     */
    @Test
    void writersThatShareNoLockNeverCollide(@TempDir Path d) throws Exception {
        Path levelDat = d.resolve("level.dat");
        NbtIo.writeGzipAtomic(levelDat, new CompoundTag().put("a", new IntTag(-1)));
        int threads = 4;
        int rounds = 150;
        List<Throwable> failures = java.util.Collections.synchronizedList(new ArrayList<>());
        java.util.concurrent.CyclicBarrier start = new java.util.concurrent.CyclicBarrier(threads);
        List<Thread> writers = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            int id = t;
            Thread writer = new Thread(() -> {
                try {
                    start.await();
                    for (int i = 0; i < rounds; i++) {
                        NbtIo.writeGzipAtomic(levelDat, new CompoundTag().put("a", new IntTag(id * 1000 + i))
                                .put("pad", new StringTag("x".repeat(20_000 + id * 997 + i))));
                        NbtIo.readGzip(levelDat); // always a whole file
                    }
                } catch (Throwable e) {
                    failures.add(e);
                }
            });
            writers.add(writer);
            writer.start();
        }
        for (Thread writer : writers) {
            writer.join();
        }
        assertThat(failures).isEmpty();
        try (Stream<Path> files = Files.list(d)) {
            assertThat(files.map(p -> p.getFileName().toString())).containsExactly("level.dat");
        }
    }

    @Test
    void writeGzipAtomicKeepsThePermissionsOfTheFileItReplaces(@TempDir Path d) throws IOException {
        org.junit.jupiter.api.Assumptions.assumeTrue(
                d.getFileSystem().supportedFileAttributeViews().contains("posix"));
        Path levelDat = d.resolve("level.dat");
        NbtIo.writeGzipAtomic(levelDat, new CompoundTag().put("a", new IntTag(1)));
        for (String mode : List.of("rw-------", "rw-rw-r--", "r--r-----")) {
            Files.setPosixFilePermissions(levelDat, PosixFilePermissions.fromString(mode));
            Object owner = Files.getOwner(levelDat);

            NbtIo.writeGzipAtomic(levelDat, new CompoundTag().put("a", new IntTag(2)));

            assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(levelDat))).isEqualTo(mode);
            assertThat(Files.getOwner(levelDat)).isEqualTo(owner);
            try (Stream<Path> files = Files.list(d)) {
                assertThat(files.map(p -> p.getFileName().toString())).containsExactly("level.dat");
            }
        }
    }

    @Test
    void failedGzipWriteLeavesTheTargetUntouchedAndRemovesTheTmp(@TempDir Path d) throws IOException {
        Path levelDat = d.resolve("level.dat");
        CompoundTag good = new CompoundTag().put("a", new IntTag(1));
        NbtIo.writeGzipAtomic(levelDat, good);
        byte[] before = Files.readAllBytes(levelDat);

        CompoundTag bad = new CompoundTag().put("s", new StringTag("x".repeat(70_000)));
        assertThatThrownBy(() -> NbtIo.writeGzipAtomic(levelDat, bad)).isInstanceOf(StrataFormatException.class);

        assertThat(Files.readAllBytes(levelDat)).isEqualTo(before);
        try (Stream<Path> files = Files.list(d)) {
            assertThat(files.map(p -> p.getFileName().toString())).containsExactly("level.dat");
        }
    }

    @Test
    void aMoveThatFailsLeavesTheTargetUntouchedAndRemovesTheTmp(@TempDir Path d) throws IOException {
        Path target = Files.createDirectory(d.resolve("level.dat")); // no file can be moved over a folder with contents
        Files.writeString(target.resolve("keep"), "x");

        assertThatThrownBy(() -> NbtIo.writeGzipAtomic(target, new CompoundTag().put("a", new IntTag(1))))
                .isInstanceOf(IOException.class);

        assertThat(target.resolve("keep")).hasContent("x");
        try (Stream<Path> files = Files.list(d)) {
            assertThat(files.map(p -> p.getFileName().toString())).containsExactly("level.dat");
        }
    }

    @Test
    void readGzipStopsAtItsSizeBudget(@TempDir Path d) throws IOException {
        Path file = d.resolve("level.dat");
        NbtIo.writeGzipAtomic(file, new CompoundTag().put("zeros", new ByteArrayTag(new byte[1_000_000])));
        assertThat(Files.size(file)).as("a small file that needs much memory").isLessThan(5_000);

        assertThatThrownBy(() -> NbtIo.readGzip(file, 500_000))
                .isInstanceOf(StrataFormatException.class)
                .hasMessageContaining("500000");
        assertThat(NbtIo.readGzip(file, 1_100_000).keys()).containsExactly("zeros");
    }

    /** As Minecraft reads it: refusing the file would keep the server from a world that it can open. */
    @Test
    void bytesAfterTheGzipStreamAreIgnored(@TempDir Path d) throws IOException {
        CompoundTag root = new CompoundTag().put("a", new IntTag(1));
        byte[] gz = gzip(write("", root));
        Path file = d.resolve("level.dat");
        for (byte[] tail : new byte[][] {new byte[4096], "garbage after the stream".getBytes()}) {
            byte[] bytes = Arrays.copyOf(gz, gz.length + tail.length);
            System.arraycopy(tail, 0, bytes, gz.length, tail.length);
            Files.write(file, bytes);

            assertThat(NbtEquality.semanticEquals(NbtIo.readGzip(file), root)).isTrue();
        }
    }

    @Test
    void readGzipRejectsNonGzipTruncatedCorruptAndTrailingData(@TempDir Path d) throws IOException {
        byte[] plain = write("", NbtSamples.everyTagType());
        byte[] gz = gzip(plain);

        Path notGzip = d.resolve("plain.dat");
        Files.write(notGzip, plain);
        assertThatThrownBy(() -> NbtIo.readGzip(notGzip)).isInstanceOf(StrataFormatException.class);

        Path truncated = d.resolve("truncated.dat");
        Files.write(truncated, Arrays.copyOf(gz, gz.length / 2));
        assertThatThrownBy(() -> NbtIo.readGzip(truncated)).isInstanceOf(StrataFormatException.class);

        byte[] badCrc = gz.clone();
        badCrc[badCrc.length - 8] ^= 0x55; // CRC32 in the gzip trailer
        Path corrupt = d.resolve("corrupt.dat");
        Files.write(corrupt, badCrc);
        assertThatThrownBy(() -> NbtIo.readGzip(corrupt)).isInstanceOf(StrataFormatException.class);

        // bytes after the root would be silently dropped by a later rewrite, so they are an error
        byte[] withTrailing = new byte[plain.length + 1];
        System.arraycopy(plain, 0, withTrailing, 0, plain.length);
        Path trailing = d.resolve("trailing.dat");
        Files.write(trailing, gzip(withTrailing));
        assertThatThrownBy(() -> NbtIo.readGzip(trailing))
                .isInstanceOf(StrataFormatException.class)
                .hasMessageContaining("trailing");
    }

    @Test
    void readGzipOfAMissingFileIsAPlainIoErrorNotACorruptionError(@TempDir Path d) {
        assertThatThrownBy(() -> NbtIo.readGzip(d.resolve("level.dat"))).isInstanceOf(NoSuchFileException.class);
    }

    // ---- helpers -------------------------------------------------------------------------------------------------

    private record RealChunk(Path mca, int index) {}

    static byte[] write(String name, CompoundTag root) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        NbtIo.writeNamedRoot(new DataOutputStream(bytes), name, root);
        return bytes.toByteArray();
    }

    static CompoundTag reparse(byte[] bytes) throws IOException {
        return NbtIo.readNamedRoot(new DataInputStream(new ByteArrayInputStream(bytes)));
    }

    private static byte[] gzip(byte[] data) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (GZIPOutputStream gz = new GZIPOutputStream(bytes)) {
            gz.write(data);
        }
        return bytes.toByteArray();
    }

    /** A chain of {@code levels} compounds (the root counts as level 1). */
    static CompoundTag nestedCompounds(int levels) {
        CompoundTag current = new CompoundTag();
        for (int i = 1; i < levels; i++) {
            current = new CompoundTag().put("a", current);
        }
        return current;
    }

    private static List<Path> mcaFiles(Path world) throws IOException {
        try (Stream<Path> walk = Files.walk(world)) {
            return walk.filter(p -> p.getFileName().toString().endsWith(".mca")).sorted().toList();
        }
    }
}
