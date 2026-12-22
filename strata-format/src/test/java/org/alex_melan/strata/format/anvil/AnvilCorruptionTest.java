package org.alex_melan.strata.format.anvil;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.alex_melan.strata.format.StrataFormatException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Whatever is wrong with a region file, a chunk that has a header entry is either returned whole or reported as
 * {@link StrataFormatException}; it never reads as "absent" and never comes back partial.
 */
class AnvilCorruptionTest {

    private static final byte[] RAW = AnvilRoundTripTest.payload(new Random(21), 9_000);

    private static AnvilRegionReader open(Path mca) throws IOException {
        return AnvilRegionReader.open(mca);
    }

    /** Reads (4, 3) of {@code mca} and expects a format error that names the file and the local coordinates. */
    private static void assertCorrupt(Path mca, String reason) throws IOException {
        try (AnvilRegionReader r = open(mca)) {
            assertThat(r.has(4, 3)).as("the damaged chunk still counts as present").isTrue();
            assertThatThrownBy(() -> r.readRaw(4, 3))
                    .isInstanceOf(StrataFormatException.class)
                    .hasMessageContaining(mca.getFileName().toString())
                    .hasMessageContaining("(4, 3)")
                    .hasMessageContaining(reason);
        }
    }

    @Test
    void emptyFileIsAnEmptyRegion(@TempDir Path d) throws IOException {
        Path mca = Files.createFile(d.resolve("r.0.0.mca"));
        try (AnvilRegionReader r = open(mca)) {
            assertThat(r.presentIndexes().count()).isZero();
            assertThat(r.has(0, 0)).isFalse();
            assertThat(r.readRaw(0, 0)).isNull();
            assertThat(r.timestamp(0, 0)).isZero();
        }
    }

    @Test
    void truncatedHeaderIsAnError(@TempDir Path d) throws IOException {
        Path mca = d.resolve("r.0.0.mca");
        Files.write(mca, Arrays.copyOf(new McaBuilder().chunk(0, 0, 2, McaBuilder.zlib(RAW), 1).bytes(), 6000));
        assertThatThrownBy(() -> open(mca))
                .isInstanceOf(StrataFormatException.class)
                .hasMessageContaining("r.0.0.mca")
                .hasMessageContaining("header");
    }

    @Test
    void entryPointingIntoTheHeaderIsAnError(@TempDir Path d) throws IOException {
        Path mca = new McaBuilder()
                .chunk(0, 0, 2, McaBuilder.zlib(RAW), 1)
                .headerEntry(4, 3, 1, 1, 9)
                .writeTo(d.resolve("r.0.0.mca"));
        assertCorrupt(mca, "header");
    }

    @Test
    void entryWithZeroSectorsIsAnError(@TempDir Path d) throws IOException {
        Path mca = new McaBuilder()
                .chunk(0, 0, 2, McaBuilder.zlib(RAW), 1)
                .headerEntry(4, 3, 2, 0, 9)
                .writeTo(d.resolve("r.0.0.mca"));
        assertCorrupt(mca, "sector count");
    }

    @Test
    void entryBeyondTheEndOfTheFileIsAnError(@TempDir Path d) throws IOException {
        Path mca = new McaBuilder()
                .chunk(0, 0, 2, McaBuilder.zlib(RAW), 1)
                .headerEntry(4, 3, 5000, 2, 9)
                .writeTo(d.resolve("r.0.0.mca"));
        assertCorrupt(mca, "beyond the end");
    }

    @Test
    void streamLongerThanItsSectorsIsAnError(@TempDir Path d) throws IOException {
        byte[] bytes = ByteBuffer.allocate(5).putInt(3 * 4096).put((byte) 2).array();
        Path mca = new McaBuilder().rawSectors(4, 3, bytes, 1).writeTo(d.resolve("r.0.0.mca"));
        assertCorrupt(mca, "overruns");
    }

    @Test
    void streamCutOffByTheEndOfTheFileIsAnError(@TempDir Path d) throws IOException {
        byte[] stream = McaBuilder.zlib(AnvilRoundTripTest.payload(new Random(5), 30_000));
        byte[] whole = new McaBuilder().chunk(4, 3, 2, stream, 1).bytes();
        Path mca = d.resolve("r.0.0.mca");
        Files.write(mca, Arrays.copyOf(whole, 8192 + 5 + stream.length / 2)); // the file ends mid-stream
        assertCorrupt(mca, "truncated");
    }

    @Test
    void allocatedButEmptyStreamIsAnError(@TempDir Path d) throws IOException {
        Path mca = new McaBuilder().rawSectors(4, 3, new byte[0], 1).writeTo(d.resolve("r.0.0.mca"));
        assertCorrupt(mca, "length 0");
    }

    @Test
    void garbageInEveryCompressionIsAnError(@TempDir Path d) throws IOException {
        byte[] garbage = new byte[2000];
        Arrays.fill(garbage, (byte) 0xFF);
        for (int version : new int[] {1, 2, 4}) {
            Path mca = new McaBuilder().chunk(4, 3, version, garbage, 1).writeTo(d.resolve("r." + version + ".0.mca"));
            assertCorrupt(mca, "compressed stream");
        }
    }

    @Test
    void streamCutShortInsideItsSectorsIsAnError(@TempDir Path d) throws IOException {
        byte[] src = AnvilRoundTripTest.payload(new Random(5), 30_000);
        // 1 byte, an adler32 (4), a gzip trailer (8), an LZ4 end-of-stream block (21): the length field agrees with
        // the cut stream, so only the decompressor can tell that something is missing
        for (int version : new int[] {1, 2, 4}) {
            byte[] full = version == 1 ? McaBuilder.gzip(src) : version == 2 ? McaBuilder.zlib(src) : McaBuilder.lz4(src);
            for (int cut : new int[] {1, 4, 7, 8, 21}) {
                byte[] shorter = Arrays.copyOf(full, full.length - cut);
                Path mca = new McaBuilder()
                        .chunk(4, 3, version, shorter, 1)
                        .writeTo(d.resolve("r." + version + "." + cut + ".mca"));
                assertCorrupt(mca, "compressed stream");
            }
        }
    }

    @Test
    void zlibStreamAskingForAPresetDictionaryIsAnError(@TempDir Path d) throws IOException {
        // A valid zlib header with FDICT set, then a dictionary id and an (empty) final block. Java's
        // InflaterInputStream would report this as a normal, empty end of stream.
        byte[] stream = {0x78, 0x20, 0, 0, 0, 0, 3, 0, 0, 0, 0, 1};
        Path mca = new McaBuilder().chunk(4, 3, 2, stream, 1).writeTo(d.resolve("r.0.0.mca"));
        assertCorrupt(mca, "preset dictionary");
    }

    @Test
    void flippedBitInTheMiddleOfAStreamIsAnError(@TempDir Path d) throws IOException {
        byte[] src = AnvilRoundTripTest.payload(new Random(5), 30_000);
        for (int version : new int[] {1, 2, 4}) {
            byte[] full = version == 1 ? McaBuilder.gzip(src) : version == 2 ? McaBuilder.zlib(src) : McaBuilder.lz4(src);
            byte[] bad = full.clone();
            bad[bad.length / 2] ^= 0x10;
            Path mca = new McaBuilder().chunk(4, 3, version, bad, 1).writeTo(d.resolve("r." + version + ".0.mca"));
            try (AnvilRegionReader r = open(mca)) {
                // Either the decompressor notices, or its checksum does; it must not hand back different bytes.
                try {
                    assertThat(r.readRaw(4, 3)).isEqualTo(src);
                } catch (StrataFormatException expected) {
                    assertThat(expected).hasMessageContaining("(4, 3)");
                }
            }
        }
    }

    @Test
    void unknownCompressionVersionIsAnError(@TempDir Path d) throws IOException {
        for (int version : new int[] {0, 5, 9, 126}) {
            Path mca = new McaBuilder().chunk(4, 3, version, RAW, 1).writeTo(d.resolve("r." + version + ".0.mca"));
            assertCorrupt(mca, "compression version " + version);
        }
    }

    @Test
    void missingExternalFileIsAnError(@TempDir Path d) throws IOException {
        Path mca = new McaBuilder().chunk(4, 3, 2 | 128, new byte[0], 1).writeTo(d.resolve("r.1.2.mca"));
        // chunk (1 * 32 + 4, 2 * 32 + 3)
        assertCorrupt(mca, "c.36.67.mcc");
    }

    @Test
    void externalFileWithGarbageIsAnError(@TempDir Path d) throws IOException {
        Path mca = new McaBuilder().chunk(4, 3, 2 | 128, new byte[0], 1).writeTo(d.resolve("r.0.0.mca"));
        Files.write(d.resolve("c.4.3.mcc"), new byte[] {1, 2, 3, 4, 5, 6});
        assertCorrupt(mca, "compressed stream");
    }

    @Test
    void chunkWithBothInternalAndExternalStreamIsAnError(@TempDir Path d) throws IOException {
        Path mca = new McaBuilder().chunk(4, 3, 2 | 128, McaBuilder.zlib(RAW), 1).writeTo(d.resolve("r.0.0.mca"));
        Files.write(d.resolve("c.4.3.mcc"), McaBuilder.zlib(RAW));
        assertCorrupt(mca, "both");
    }

    @Test
    void externalChunkInAFileWithAnUnparseableNameIsAnError(@TempDir Path d) throws IOException {
        Path mca = new McaBuilder()
                .chunk(4, 3, 2 | 128, new byte[0], 1)
                .chunk(0, 0, 2, McaBuilder.zlib(RAW), 1)
                .writeTo(d.resolve("backup.mca"));
        try (AnvilRegionReader r = open(mca)) {
            assertThat(r.readRaw(0, 0)).isEqualTo(RAW); // an internal chunk does not need the name
            assertThatThrownBy(() -> r.readRaw(4, 3)).isInstanceOf(StrataFormatException.class);
        }
    }

    @Test
    void aCompleteStreamOfNoBytesIsNotDamage(@TempDir Path d) throws IOException {
        Path mca = new McaBuilder()
                .chunk(1, 0, 1, McaBuilder.gzip(new byte[0]), 1)
                .chunk(2, 0, 2, McaBuilder.zlib(new byte[0]), 1)
                .chunk(4, 0, 4, McaBuilder.lz4(new byte[0]), 1)
                .writeTo(d.resolve("r.0.0.mca"));
        try (AnvilRegionReader r = open(mca)) {
            for (int x : new int[] {1, 2, 4}) {
                assertThat(r.readRaw(x, 0)).as("compression %d", x).isEmpty();
            }
        }
    }

    @Test
    void aChunkThatWouldInflateBeyondTheLimitIsAnErrorNotAnOutOfMemoryError(@TempDir Path d) throws IOException {
        byte[] bomb = new byte[100_001]; // zeros: a few hundred bytes on disk
        byte[] fits = new byte[100_000];
        McaBuilder builder = new McaBuilder();
        for (int row = 0; row < 2; row++) {
            byte[] raw = row == 0 ? bomb : fits;
            builder.chunk(1, row, 1, McaBuilder.gzip(raw), 1)
                    .chunk(2, row, 2, McaBuilder.zlib(raw), 1)
                    .chunk(4, row, 4, McaBuilder.lz4(raw), 1);
        }
        Path mca = builder.chunk(5, 0, 3 | 128, new byte[0], 1).writeTo(d.resolve("r.0.0.mca"));
        Files.write(d.resolve("c.5.0.mcc"), bomb);

        try (AnvilRegionReader r = AnvilRegionReader.open(mca, 100_000)) {
            for (int x : new int[] {1, 2, 4, 5}) {
                assertThatThrownBy(() -> r.readRaw(x, 0)).as("compression %d", x)
                        .isInstanceOf(StrataFormatException.class)
                        .hasMessageContaining("100000");
            }
            for (int x : new int[] {1, 2, 4}) {
                assertThat(r.readRaw(x, 1)).as("compression %d", x).isEqualTo(fits);
            }
        }
    }

    @Test
    void oneDamagedChunkDoesNotSpoilItsNeighbours(@TempDir Path d) throws IOException {
        Path mca = new McaBuilder()
                .chunk(3, 3, 2, McaBuilder.zlib(RAW), 1)
                .chunk(4, 3, 2, new byte[] {9, 9, 9, 9}, 1)
                .chunk(5, 3, 2, McaBuilder.zlib(RAW), 1)
                .writeTo(d.resolve("r.0.0.mca"));
        try (AnvilRegionReader r = open(mca)) {
            assertThat(r.readRaw(3, 3)).isEqualTo(RAW);
            assertThatThrownBy(() -> r.readRaw(4, 3)).isInstanceOf(StrataFormatException.class);
            assertThat(r.readRaw(5, 3)).isEqualTo(RAW);
        }
    }

    @Test
    void localCoordinatesAreChecked(@TempDir Path d) throws IOException {
        Path mca = new McaBuilder().writeTo(d.resolve("r.0.0.mca"));
        try (AnvilRegionReader r = open(mca)) {
            assertThatThrownBy(() -> r.has(32, 0)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> r.readRaw(0, -1)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> r.timestamp(-1, 0)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void readingAfterCloseIsAnIoError(@TempDir Path d) throws IOException {
        Path mca = new McaBuilder().chunk(0, 0, 2, McaBuilder.zlib(RAW), 1).writeTo(d.resolve("r.0.0.mca"));
        AnvilRegionReader r = open(mca);
        r.close();
        r.close(); // idempotent
        assertThatThrownBy(() -> r.readRaw(0, 0)).isInstanceOf(ClosedChannelException.class);
    }

    @Test
    void concurrentReadsAreSafe(@TempDir Path d) throws Exception {
        McaBuilder b = new McaBuilder();
        Random rnd = new Random(8);
        byte[][] chunks = new byte[64][];
        for (int i = 0; i < chunks.length; i++) {
            chunks[i] = AnvilRoundTripTest.payload(rnd, 1 + rnd.nextInt(30_000));
            int version = new int[] {1, 2, 3, 4}[i % 4];
            byte[] stream = switch (version) {
                case 1 -> McaBuilder.gzip(chunks[i]);
                case 2 -> McaBuilder.zlib(chunks[i]);
                case 3 -> chunks[i];
                default -> McaBuilder.lz4(chunks[i]);
            };
            b.chunk(i % 32, i / 32, version, stream, i);
        }
        Path mca = b.writeTo(d.resolve("r.0.0.mca"));

        ExecutorService pool = Executors.newFixedThreadPool(8);
        try (AnvilRegionReader r = open(mca)) {
            List<Future<Boolean>> results = new ArrayList<>();
            for (int t = 0; t < 8; t++) {
                int seed = t;
                Callable<Boolean> task = () -> {
                    Random pick = new Random(seed);
                    for (int n = 0; n < 400; n++) {
                        int i = pick.nextInt(chunks.length);
                        if (!Arrays.equals(r.readRaw(i % 32, i / 32), chunks[i])) {
                            return false;
                        }
                    }
                    return true;
                };
                results.add(pool.submit(task));
            }
            for (Future<Boolean> f : results) {
                assertThat(f.get()).isTrue();
            }
        } finally {
            pool.shutdownNow();
        }
    }
}
