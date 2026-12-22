package org.alex_melan.strata.format.container;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.Random;
import java.util.zip.CRC32C;
import org.alex_melan.strata.format.StorageType;
import org.alex_melan.strata.format.StrataFormatException;
import org.alex_melan.strata.format.codec.ChunkCodec;
import org.alex_melan.strata.format.codec.CodecId;
import org.alex_melan.strata.format.codec.EncodedChunk;
import org.alex_melan.strata.format.testutil.SampleNbt;
import org.alex_melan.strata.format.testutil.TestDicts;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RegionContainerTest {

    private static final ContainerOptions OPTS = ContainerOptions.DEFAULT;
    private static final int RECORD_HEADER = 32;

    static EncodedChunk randomChunk(long seed, int bodyLength) {
        byte[] body = new byte[bodyLength];
        new Random(seed).nextBytes(body);
        return new EncodedChunk(CodecId.ZSTD, (int) seed * 7919, bodyLength * 3, body);
    }

    @Test
    void writeThenReadAcrossReopen(@TempDir Path dir) throws IOException {
        Path file = dir.resolve(RegionContainer.fileName(3, 4));
        byte[] rawA = SampleNbt.chunkLike(1);
        byte[] rawB = SampleNbt.chunkLike(2);
        byte[] rawC = SampleNbt.chunkLike(3);
        EncodedChunk a = ChunkCodec.encode(rawA, 0, rawA.length, CodecId.ZSTD, 3, TestDicts.trained(StorageType.CHUNK));
        EncodedChunk b = ChunkCodec.encode(rawB, 0, rawB.length, CodecId.ZSTD, 3, null);
        EncodedChunk c = ChunkCodec.encode(rawC, 0, rawC.length, CodecId.RAW, 0, null);

        try (RegionContainer region = RegionContainer.open(file, 3, 4, OPTS)) {
            region.write(0, 0, a, 100);
            region.write(31, 0, b, 101);
            region.write(5, 31, c, 102);
        }

        try (RegionContainer region = RegionContainer.open(file, 3, 4, OPTS)) {
            assertThat(region.read(0, 0)).isEqualTo(a);
            assertThat(region.read(31, 0)).isEqualTo(b);
            assertThat(region.read(5, 31)).isEqualTo(c);
            assertThat(region.read(1, 1)).isNull();
            assertThat(region.entry(1, 1)).isEmpty();
            assertThat(region.presentIndexes()).containsExactly(0, 31, 31 * 32 + 5);

            ChunkEntry entryA = region.entry(0, 0).orElseThrow();
            assertThat(entryA.index()).isZero();
            assertThat(entryA.tombstone()).isFalse();
            assertThat(entryA.corrupted()).isFalse();
            assertThat(entryA.codec()).isEqualTo(CodecId.ZSTD);
            assertThat(entryA.dictId()).isEqualTo(a.dictId()).isNotZero();
            assertThat(entryA.rawLength()).isEqualTo(rawA.length);
            assertThat(entryA.offset()).isEqualTo(64);
            assertThat(entryA.bodyLength()).isEqualTo(a.body().length);
            assertThat(entryA.timestamp()).isEqualTo(100);
            assertThat(region.entry(5, 31).orElseThrow().timestamp()).isEqualTo(102);
            assertThat(region.fileBytes()).isEqualTo(Files.size(file));
            assertThat(region.garbageBytes()).isZero();
        }
    }

    @Test
    void negativeRegionCoordinates(@TempDir Path dir) throws IOException {
        assertThat(RegionContainer.fileName(-1, -2)).isEqualTo("r.-1.-2.strata");
        Path file = dir.resolve(RegionContainer.fileName(-1, -2));
        EncodedChunk chunk = randomChunk(1, 500);

        try (RegionContainer region = RegionContainer.open(file, -1, -2, OPTS)) {
            region.write(7, 9, chunk, 1);
        }
        try (RegionContainer region = RegionContainer.open(file, -1, -2, OPTS)) {
            assertThat(region.read(7, 9)).isEqualTo(chunk);
        }
        assertThatThrownBy(() -> RegionContainer.open(file, 0, 0, OPTS))
                .isInstanceOf(StrataFormatException.class)
                .hasMessageContaining("region coordinates");
    }

    @Test
    void latestWriteWins(@TempDir Path dir) throws IOException {
        Path file = dir.resolve(RegionContainer.fileName(0, 0));
        EncodedChunk v1 = randomChunk(1, 300);
        EncodedChunk v2 = randomChunk(2, 400);

        try (RegionContainer region = RegionContainer.open(file, 0, 0, OPTS)) {
            region.write(4, 5, v1, 10);
            region.write(4, 5, v2, 20);
            assertThat(region.read(4, 5)).isEqualTo(v2);
            assertThat(region.garbageBytes()).isEqualTo(RECORD_HEADER + 300);
        }
        try (RegionContainer region = RegionContainer.open(file, 0, 0, OPTS)) {
            assertThat(region.read(4, 5)).isEqualTo(v2);
            assertThat(region.entry(4, 5).orElseThrow().timestamp()).isEqualTo(20);
            assertThat(region.garbageBytes()).isEqualTo(RECORD_HEADER + 300);
        }
    }

    @Test
    void tombstoneHidesChunk(@TempDir Path dir) throws IOException {
        Path file = dir.resolve(RegionContainer.fileName(0, 0));
        EncodedChunk a = randomChunk(1, 200);
        EncodedChunk b = randomChunk(2, 200);

        try (RegionContainer region = RegionContainer.open(file, 0, 0, OPTS)) {
            region.write(1, 0, a, 1);
            region.write(2, 0, b, 1);
            region.delete(1, 0, 5);
            assertThat(region.read(1, 0)).isNull();
            assertThat(region.entry(1, 0).orElseThrow().tombstone()).isTrue();
            assertThat(region.presentIndexes()).containsExactly(2);
        }
        try (RegionContainer region = RegionContainer.open(file, 0, 0, OPTS)) {
            assertThat(region.read(1, 0)).isNull();
            ChunkEntry tombstone = region.entry(1, 0).orElseThrow();
            assertThat(tombstone.tombstone()).isTrue();
            assertThat(tombstone.corrupted()).isFalse();
            assertThat(tombstone.codec()).isNull();
            assertThat(tombstone.timestamp()).isEqualTo(5);
            assertThat(region.presentIndexes()).containsExactly(2);
            assertThat(region.read(2, 0)).isEqualTo(b);
        }
    }

    @Test
    void openingMissingFileDoesNotCreateIt(@TempDir Path dir) throws IOException {
        Path file = dir.resolve(RegionContainer.fileName(9, 9));

        try (RegionContainer region = RegionContainer.open(file, 9, 9, OPTS)) {
            assertThat(region.read(0, 0)).isNull();
            assertThat(region.entry(0, 0)).isEmpty();
            assertThat(region.presentIndexes()).isEmpty();
            assertThat(region.fileBytes()).isZero();
            region.flush();
        }
        assertThat(Files.exists(file)).isFalse();

        try (RegionContainer region = RegionContainer.open(file, 9, 9, OPTS)) {
            region.write(0, 0, randomChunk(1, 10), 1);
            assertThat(Files.exists(file)).isTrue();
        }
    }

    @Test
    @org.junit.jupiter.api.Tag("exhaustive")
    void hugeChunk64MiB(@TempDir Path dir) throws IOException {
        Path file = dir.resolve(RegionContainer.fileName(0, 0));
        int size = 64 * 1024 * 1024;
        byte[] body = new byte[size];
        new Random(64).nextBytes(body);
        EncodedChunk huge = new EncodedChunk(CodecId.RAW, 0, size, body);

        try (RegionContainer region = RegionContainer.open(file, 0, 0, OPTS)) {
            region.write(3, 3, huge, 1);
            assertThat(region.fileBytes()).isLessThan(size + 1024L);
        }
        try (RegionContainer region = RegionContainer.open(file, 0, 0, OPTS)) {
            assertThat(region.fileBytes()).isLessThan(size + 1024L);
            assertThat(region.read(3, 3)).isEqualTo(huge);
        }
    }

    @Test
    void futureFormatVersionIsRejected(@TempDir Path dir) throws IOException {
        Path file = dir.resolve(RegionContainer.fileName(0, 0));
        try (RegionContainer region = RegionContainer.open(file, 0, 0, OPTS)) {
            region.write(0, 0, randomChunk(1, 10), 1);
        }
        patchHeader(file, header -> header.putShort(8, (short) 2));

        assertThatThrownBy(() -> RegionContainer.open(file, 0, 0, OPTS))
                .isInstanceOf(StrataFormatException.class)
                .hasMessageContaining("format version");
    }

    // --- Rules beyond the brief's list ---

    @Test
    void localCoordinatesOutsideTheRegionAreRejected(@TempDir Path dir) throws IOException {
        try (RegionContainer region = RegionContainer.open(dir.resolve("r.0.0.strata"), 0, 0, OPTS)) {
            EncodedChunk chunk = randomChunk(1, 10);
            assertThatThrownBy(() -> region.write(32, 0, chunk, 1)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> region.read(-1, 0)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> region.entry(0, 32)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> region.delete(0, -1, 1)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void headerWithBadChecksumFallsBackToFullScan(@TempDir Path dir) throws IOException {
        Path file = dir.resolve(RegionContainer.fileName(0, 0));
        EncodedChunk chunk = randomChunk(1, 10);
        try (RegionContainer region = RegionContainer.open(file, 0, 0, OPTS)) {
            region.write(0, 0, chunk, 1);
        }
        try (FileChannel ch = FileChannel.open(file, StandardOpenOption.WRITE)) {
            ch.write(ByteBuffer.wrap(new byte[] {0x55}), 40); // reserved bytes, covered by the header CRC
        }

        // A torn header write (Task 4 rewrites the header in place) must not lock the region's chunks away.
        try (RegionContainer region = RegionContainer.open(file, 0, 0, OPTS)) {
            assertThat(region.read(0, 0)).isEqualTo(chunk);
        }
    }

    @Test
    void fileCutShortDuringCreationIsTreatedAsEmpty(@TempDir Path dir) throws IOException {
        Path model = dir.resolve("model.strata");
        try (RegionContainer region = RegionContainer.open(model, 5, 6, OPTS)) {
            region.write(0, 0, randomChunk(1, 10), 1);
        }
        byte[] headerPrefix = Arrays.copyOf(Files.readAllBytes(model), 21);
        Path file = dir.resolve(RegionContainer.fileName(5, 6));
        Files.write(file, headerPrefix);
        EncodedChunk chunk = randomChunk(2, 100);

        try (RegionContainer region = RegionContainer.open(file, 5, 6, OPTS)) {
            assertThat(region.presentIndexes()).isEmpty();
            region.write(1, 2, chunk, 1);
        }
        try (RegionContainer region = RegionContainer.open(file, 5, 6, OPTS)) {
            assertThat(region.read(1, 2)).isEqualTo(chunk);
            assertThat(region.entry(1, 2).orElseThrow().offset()).isEqualTo(64); // the partial header was replaced
        }

        Path junk = dir.resolve("junk.strata");
        Files.write(junk, new byte[] {1, 2, 3, 4, 5});
        assertThatThrownBy(() -> RegionContainer.open(junk, 5, 6, OPTS))
                .isInstanceOf(StrataFormatException.class)
                .hasMessageContaining("corrupt header");
        assertThat(Files.readAllBytes(junk)).containsExactly(1, 2, 3, 4, 5);
    }

    @Test
    void fullScanStepsOverCheckpointRecords(@TempDir Path dir) throws IOException {
        Path file = dir.resolve(RegionContainer.fileName(0, 0));
        EncodedChunk a = randomChunk(1, 100);
        EncodedChunk b = randomChunk(2, 100);
        try (RegionContainer region = RegionContainer.open(file, 0, 0, OPTS)) {
            region.write(0, 0, a, 1);
        }
        byte[] checkpointBody = new byte[50];
        byte[] checkpointHeader = RecordCodec.encodeRecordHeader(nonce(file),
                RecordCodec.RecordType.CHECKPOINT, 0, RecordCodec.CHECKPOINT_INDEX, 0, 0, 0, checkpointBody);
        try (FileChannel ch = FileChannel.open(file, StandardOpenOption.APPEND)) {
            ch.write(new ByteBuffer[] {ByteBuffer.wrap(checkpointHeader), ByteBuffer.wrap(checkpointBody)});
        }

        try (RegionContainer region = RegionContainer.open(file, 0, 0, OPTS)) {
            assertThat(region.read(0, 0)).isEqualTo(a);
            assertThat(region.garbageBytes()).isEqualTo(RECORD_HEADER + 50);
            region.write(1, 0, b, 1);
        }
        try (RegionContainer region = RegionContainer.open(file, 0, 0, OPTS)) {
            assertThat(region.read(0, 0)).isEqualTo(a);
            assertThat(region.read(1, 0)).isEqualTo(b);
        }
    }

    // --- Ruling R33: the file nonce --------------------------------------------------------------------------------

    static long nonce(Path file) throws IOException {
        return RecordCodec.fileNonce(Arrays.copyOf(Files.readAllBytes(file), 64));
    }

    @Test
    void everyFileHasItsOwnNonceAndCompactionDrawsANewOne(@TempDir Path dir) throws IOException {
        Path a = dir.resolve(RegionContainer.fileName(0, 0));
        Path b = dir.resolve(RegionContainer.fileName(1, 0));
        EncodedChunk a1 = randomChunk(1, 300);
        EncodedChunk a2 = randomChunk(2, 300);
        try (RegionContainer ra = RegionContainer.open(a, 0, 0, OPTS);
                RegionContainer rb = RegionContainer.open(b, 1, 0, OPTS)) {
            ra.write(0, 0, a1, 1);
            rb.write(0, 0, a1, 1);
        }
        long before = nonce(a);
        assertThat(before).isNotZero().isNotEqualTo(nonce(b));
        // identical records in two files differ on disk: their checksums bind them to their file
        assertThat(Arrays.copyOfRange(Files.readAllBytes(a), 64, 96))
                .isNotEqualTo(Arrays.copyOfRange(Files.readAllBytes(b), 64, 96));

        try (RegionContainer ra = RegionContainer.open(a, 0, 0, OPTS)) {
            ra.write(0, 0, a2, 2);
            ra.write(1, 0, a1, 2);
            ra.compact(i -> false);
            assertThat(nonce(a)).isNotEqualTo(before).isNotZero();
            assertThat(ra.read(0, 0)).isEqualTo(a2);
            ra.write(2, 0, a1, 3); // appended with the new nonce
        }
        try (RegionContainer ra = RegionContainer.open(a, 0, 0, OPTS)) {
            assertThat(ra.read(0, 0)).isEqualTo(a2);
            assertThat(ra.read(1, 0)).isEqualTo(a1);
            assertThat(ra.read(2, 0)).isEqualTo(a1);
        }
    }

    @Test
    void aFileOfAPreReleaseBuildWithoutANonceIsRefusedAndLeftUntouched(@TempDir Path dir) throws IOException {
        Path file = dir.resolve(RegionContainer.fileName(0, 0));
        try (RegionContainer region = RegionContainer.open(file, 0, 0, OPTS)) {
            region.write(0, 0, randomChunk(1, 300), 1);
        }
        patchHeader(file, h -> h.putLong(28, 0)); // what builds before the nonce wrote: reserved zeros
        byte[] before = Files.readAllBytes(file);

        assertThatThrownBy(() -> RegionContainer.open(file, 0, 0, OPTS))
                .isInstanceOf(StrataFormatException.class)
                .hasMessageContaining("pre-release");
        assertThatThrownBy(() -> RegionContainer.openReadOnly(file, 0, 0)).isInstanceOf(StrataFormatException.class);
        assertThat(Files.readAllBytes(file)).isEqualTo(before); // never truncated as an unreadable tail
    }

    @Test
    void closedContainerRejectsUse(@TempDir Path dir) throws IOException {
        RegionContainer region = RegionContainer.open(dir.resolve("r.0.0.strata"), 0, 0, OPTS);
        region.close();
        region.close(); // idempotent

        assertThatThrownBy(() -> region.read(0, 0)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> region.write(0, 0, randomChunk(1, 1), 1)).isInstanceOf(IllegalStateException.class);
    }

    /** Applies {@code patch} to the 64-byte file header and recomputes its CRC32C. */
    static void patchHeader(Path file, java.util.function.Consumer<ByteBuffer> patch) throws IOException {
        try (FileChannel ch = FileChannel.open(file, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            ByteBuffer header = ByteBuffer.allocate(64);
            ch.read(header, 0);
            patch.accept(header);
            CRC32C crc = new CRC32C();
            crc.update(header.array(), 0, 60);
            header.putInt(60, (int) crc.getValue());
            ch.write(header.clear(), 0);
        }
    }
}
