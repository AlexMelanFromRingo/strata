package org.alex_melan.strata.format.anvil;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.stream.Stream;
import org.alex_melan.strata.format.StrataFormatException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestReporter;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

class AnvilRoundTripTest {

    /** Random bytes, or (for odd seeds) a repetitive and so compressible pattern. */
    static byte[] payload(Random rnd, int length) {
        byte[] data = new byte[length];
        if (rnd.nextBoolean()) {
            rnd.nextBytes(data);
        } else {
            for (int i = 0; i < length; i++) {
                data[i] = (byte) (i % 61);
            }
        }
        return data;
    }

    @Test
    void writerOutputIsReadByReader(@TempDir Path d) throws IOException {
        Path mca = d.resolve("r.0.0.mca");
        Random rnd = new Random(42);
        List<Integer> all = new ArrayList<>();
        for (int i = 0; i < 1024; i++) {
            all.add(i);
        }
        Collections.shuffle(all, rnd);
        List<Integer> slots = all.subList(0, 50);
        Map<Integer, byte[]> data = new HashMap<>();
        Map<Integer, Integer> stamps = new HashMap<>();

        try (AnvilRegionWriter w = AnvilRegionWriter.create(mca)) {
            for (int index : slots) {
                byte[] raw = payload(rnd, 1 + rnd.nextInt(40 * 1024));
                int ts = rnd.nextInt();
                data.put(index, raw);
                stamps.put(index, ts);
                w.write(index % 32, index / 32, raw, ts);
            }
        }

        try (AnvilRegionReader r = AnvilRegionReader.open(mca)) {
            assertThat(r.presentIndexes().boxed()).containsExactlyInAnyOrderElementsOf(slots);
            for (int index = 0; index < 1024; index++) {
                int x = index % 32;
                int z = index / 32;
                if (data.containsKey(index)) {
                    assertThat(r.has(x, z)).isTrue();
                    assertThat(r.readRaw(x, z)).as("chunk %d,%d", x, z).isEqualTo(data.get(index));
                    assertThat(r.timestamp(x, z)).isEqualTo(stamps.get(index));
                } else {
                    assertThat(r.has(x, z)).isFalse();
                    assertThat(r.readRaw(x, z)).isNull();
                }
            }
        }
        try (Stream<Path> files = Files.list(d)) {
            assertThat(files.map(p -> p.getFileName().toString())).containsExactly("r.0.0.mca");
        }
    }

    @Test
    void oversizedChunkGoesToMcc(@TempDir Path d) throws IOException {
        Path mca = d.resolve("r.-1.2.mca");
        byte[] big = new byte[2 * 1024 * 1024];
        new Random(7).nextBytes(big);
        byte[] small = payload(new Random(8), 5000);

        try (AnvilRegionWriter w = AnvilRegionWriter.create(mca)) {
            w.write(0, 0, small, 11);
            w.write(5, 7, big, 12);
        }

        // region (-1, 2) local (5, 7): chunk x = -1 * 32 + 5, chunk z = 2 * 32 + 7
        Path mcc = d.resolve("c.-27.71.mcc");
        assertThat(mcc).isRegularFile();
        assertThat(AnvilRegionReader.externalFiles(mca)).containsExactly(mcc);
        try (Stream<Path> files = Files.list(d)) {
            assertThat(files.map(p -> p.getFileName().toString()))
                    .containsExactlyInAnyOrder("r.-1.2.mca", "c.-27.71.mcc");
        }

        byte[] file = Files.readAllBytes(mca);
        int entry = ByteBuffer.wrap(file).getInt(4 * (7 * 32 + 5));
        int sector = entry >>> 8;
        assertThat(entry & 0xFF).as("a stub takes one sector").isEqualTo(1);
        ByteBuffer stub = ByteBuffer.wrap(file, sector * 4096, 5);
        assertThat(stub.getInt()).as("stub stream length").isEqualTo(1);
        assertThat(stub.get() & 0xFF).as("zlib | external flag").isEqualTo(2 | 128);

        try (AnvilRegionReader r = AnvilRegionReader.open(mca)) {
            assertThat(r.readRaw(5, 7)).isEqualTo(big);
            assertThat(r.readRaw(0, 0)).isEqualTo(small);
        }
    }

    @Test
    @org.junit.jupiter.api.Tag("exhaustive")
    void externalThresholdIsVanillas255Sectors(@TempDir Path d) throws IOException {
        // Find the shortest payload whose chunk needs 256 sectors; one byte less needs 255 and stays internal.
        byte[] pool = new byte[1_100_000];
        new Random(99).nextBytes(pool);
        int lo = 1_000_000;
        int hi = pool.length;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (sectorsNeeded(Arrays.copyOf(pool, mid)) >= 256) {
                hi = mid;
            } else {
                lo = mid + 1;
            }
        }
        byte[] atLimit = Arrays.copyOf(pool, lo);
        byte[] justBelow = Arrays.copyOf(pool, lo - 1);
        assertThat(sectorsNeeded(justBelow)).isEqualTo(255);
        assertThat(sectorsNeeded(atLimit)).isEqualTo(256);

        Path mca = d.resolve("r.0.0.mca");
        try (AnvilRegionWriter w = AnvilRegionWriter.create(mca)) {
            w.write(1, 0, justBelow, 1);
            w.write(2, 0, atLimit, 2);
        }
        assertThat(AnvilRegionReader.externalFiles(mca)).containsExactly(d.resolve("c.2.0.mcc"));
        int entry = ByteBuffer.wrap(Files.readAllBytes(mca)).getInt(4);
        assertThat(entry & 0xFF).isEqualTo(255);
        try (AnvilRegionReader r = AnvilRegionReader.open(mca)) {
            assertThat(r.readRaw(1, 0)).isEqualTo(justBelow);
            assertThat(r.readRaw(2, 0)).isEqualTo(atLimit);
        }
    }

    private static int sectorsNeeded(byte[] raw) throws IOException {
        return (McaBuilder.zlib(raw).length + 5 + 4095) / 4096;
    }

    @Test
    void lz4CompressedChunksAreReadable(@TempDir Path d) throws IOException {
        byte[] raw = payload(new Random(3), 150_000); // several LZ4 blocks
        byte[] mixed = new byte[100_000];
        new Random(4).nextBytes(mixed);
        System.arraycopy(raw, 0, mixed, 0, 60_000);
        Path mca = new McaBuilder()
                .chunk(3, 4, 4, McaBuilder.lz4(raw), 77)
                .chunk(9, 9, 4, McaBuilder.lz4(mixed), 78)
                .writeTo(d.resolve("r.0.0.mca"));

        try (AnvilRegionReader r = AnvilRegionReader.open(mca)) {
            assertThat(r.readRaw(3, 4)).isEqualTo(raw);
            assertThat(r.readRaw(9, 9)).isEqualTo(mixed);
            assertThat(r.timestamp(3, 4)).isEqualTo(77);
        }
    }

    @Test
    void gzipZlibAndUncompressedChunksAreReadable(@TempDir Path d) throws IOException {
        byte[] a = payload(new Random(1), 30_000);
        byte[] b = payload(new Random(2), 30_001);
        byte[] c = payload(new Random(3), 12_345);
        Path mca = new McaBuilder()
                .chunk(0, 0, 1, McaBuilder.gzip(a), 1)
                .chunk(1, 0, 2, McaBuilder.zlib(b), 2)
                .chunk(2, 0, 3, c, 3)
                .writeTo(d.resolve("r.0.0.mca"));

        try (AnvilRegionReader r = AnvilRegionReader.open(mca)) {
            assertThat(r.readRaw(0, 0)).isEqualTo(a);
            assertThat(r.readRaw(1, 0)).isEqualTo(b);
            assertThat(r.readRaw(2, 0)).isEqualTo(c);
        }
    }

    @Test
    void externalChunksOfEveryCompressionAreReadable(@TempDir Path d) throws IOException {
        // region (-1, -1), local (31, 0) = chunk (-1, -32); local (0, 31) = chunk (-32, -1)
        byte[] a = payload(new Random(5), 20_000);
        byte[] b = payload(new Random(6), 20_000);
        Path mca = new McaBuilder()
                .chunk(31, 0, 4 | 128, new byte[0], 1)
                .chunk(0, 31, 1 | 128, new byte[0], 1)
                .writeTo(d.resolve("r.-1.-1.mca"));
        Files.write(d.resolve("c.-1.-32.mcc"), McaBuilder.lz4(a));
        Files.write(d.resolve("c.-32.-1.mcc"), McaBuilder.gzip(b));

        try (AnvilRegionReader r = AnvilRegionReader.open(mca)) {
            assertThat(r.readRaw(31, 0)).isEqualTo(a);
            assertThat(r.readRaw(0, 31)).isEqualTo(b);
        }
        assertThat(AnvilRegionReader.externalFiles(mca))
                .containsExactlyInAnyOrder(d.resolve("c.-1.-32.mcc"), d.resolve("c.-32.-1.mcc"));
    }

    @Test
    void customCompressionIsAnError(@TempDir Path d) throws IOException {
        ByteArrayOutputStream stream = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(stream)) {
            out.writeUTF("example:zstd");
            out.write(new byte[] {1, 2, 3, 4});
        }
        Path mca = new McaBuilder().chunk(6, 2, 127, stream.toByteArray(), 5).writeTo(d.resolve("r.0.0.mca"));

        try (AnvilRegionReader r = AnvilRegionReader.open(mca)) {
            assertThat(r.has(6, 2)).isTrue();
            assertThatThrownBy(() -> r.readRaw(6, 2))
                    .isInstanceOf(StrataFormatException.class)
                    .hasMessageContaining("custom compression")
                    .hasMessageContaining("example:zstd")
                    .hasMessageContaining("r.0.0.mca")
                    .hasMessageContaining("(6, 2)");
        }
    }

    @Test
    void sectorLayoutIsValid(@TempDir Path d) throws IOException {
        Path mca = d.resolve("r.3.-5.mca");
        Random rnd = new Random(11);
        try (AnvilRegionWriter w = AnvilRegionWriter.create(mca)) {
            for (int i = 0; i < 120; i++) {
                int length = i == 60 ? 1_500_000 : 1 + rnd.nextInt(60_000);
                byte[] raw = new byte[length];
                rnd.nextBytes(raw);
                w.write(i % 32, i / 32, raw, i);
            }
        }

        byte[] file = Files.readAllBytes(mca);
        assertThat(file.length % 4096).isZero();
        ByteBuffer header = ByteBuffer.wrap(file, 0, 8192);
        List<int[]> ranges = new ArrayList<>();
        for (int i = 0; i < 1024; i++) {
            int entry = header.getInt(4 * i);
            if (entry == 0) {
                continue;
            }
            int sector = entry >>> 8;
            int count = entry & 0xFF;
            assertThat(sector).as("sector of %d", i).isGreaterThanOrEqualTo(2);
            assertThat(count).as("count of %d", i).isGreaterThanOrEqualTo(1);
            assertThat((sector + count) * 4096L).as("end of %d", i).isLessThanOrEqualTo(file.length);
            ranges.add(new int[] {sector, sector + count});
        }
        assertThat(ranges).hasSize(120);
        ranges.sort((p, q) -> Integer.compare(p[0], q[0]));
        for (int i = 1; i < ranges.size(); i++) {
            assertThat(ranges.get(i)[0]).as("overlap").isGreaterThanOrEqualTo(ranges.get(i - 1)[1]);
        }
    }

    @Test
    void emptyWriterProducesEmptyValidRegion(@TempDir Path d) throws IOException {
        Path mca = d.resolve("r.0.0.mca");
        AnvilRegionWriter.create(mca).close();

        assertThat(mca).hasSize(8192);
        try (AnvilRegionReader r = AnvilRegionReader.open(mca)) {
            assertThat(r.presentIndexes().count()).isZero();
        }
    }

    // ---- opt-in: needs a real vanilla world -----------------------------------------------------------------------

    @Test
    @EnabledIfSystemProperty(named = "strata.it.world", matches = ".+")
    void realWorldRegionsAreReadable(TestReporter reporter) throws IOException {
        Path world = Path.of(System.getProperty("strata.it.world"));
        Map<String, Integer> perFolder = new TreeMap<>();
        int total = 0;
        for (Path mca : mcaFiles(world)) {
            try (AnvilRegionReader r = AnvilRegionReader.open(mca)) {
                int n = 0;
                for (int index : r.presentIndexes().toArray()) {
                    byte[] raw = r.readRaw(index % 32, index / 32);
                    assertThat(raw).as("%s chunk %d", mca, index).isNotNull().isNotEmpty();
                    assertThat(raw[0]).as("NBT root tag type of %s chunk %d", mca, index).isEqualTo((byte) 10);
                    n++;
                }
                assertThat(r.headerWarning()).as("every chunk of %s is where the header says", mca).isEmpty();
                perFolder.merge(world.relativize(mca.getParent()).toString(), n, Integer::sum);
                total += n;
            }
        }
        perFolder.forEach((folder, n) -> reporter.publishEntry("chunks in " + folder, String.valueOf(n)));
        reporter.publishEntry("chunks total", String.valueOf(total));
        assertThat(total).isPositive();
    }

    @Test
    @EnabledIfSystemProperty(named = "strata.it.world", matches = ".+")
    void realWorldRegionsRoundTripThroughWriter(@TempDir Path out) throws IOException {
        Path world = Path.of(System.getProperty("strata.it.world"));
        int regions = 0;
        for (Path mca : mcaFiles(world)) {
            Path copy = out.resolve(mca.getFileName());
            try (AnvilRegionReader r = AnvilRegionReader.open(mca);
                    AnvilRegionWriter w = AnvilRegionWriter.create(copy)) {
                try {
                    for (int index : r.presentIndexes().toArray()) {
                        int x = index % 32;
                        int z = index / 32;
                        w.write(x, z, r.readRaw(x, z), r.timestamp(x, z));
                    }
                } catch (Throwable t) {
                    w.abort(); // close() would commit the chunks written so far
                    throw t;
                }
            }
            try (AnvilRegionReader before = AnvilRegionReader.open(mca);
                    AnvilRegionReader after = AnvilRegionReader.open(copy)) {
                assertThat(after.presentIndexes().toArray()).isEqualTo(before.presentIndexes().toArray());
                for (int index : before.presentIndexes().toArray()) {
                    int x = index % 32;
                    int z = index / 32;
                    assertThat(after.readRaw(x, z)).as("%s chunk %d", mca, index).isEqualTo(before.readRaw(x, z));
                    assertThat(after.timestamp(x, z)).isEqualTo(before.timestamp(x, z));
                }
            }
            // keep the temp directory small: only one region copy at a time
            Files.delete(copy);
            for (Path mcc : AnvilRegionReader.externalFiles(copy)) {
                Files.delete(mcc);
            }
            regions++;
        }
        assertThat(regions).isPositive();
    }

    private static List<Path> mcaFiles(Path world) throws IOException {
        try (Stream<Path> walk = Files.walk(world)) {
            return walk.filter(p -> p.getFileName().toString().endsWith(".mca")).sorted().toList();
        }
    }
}
