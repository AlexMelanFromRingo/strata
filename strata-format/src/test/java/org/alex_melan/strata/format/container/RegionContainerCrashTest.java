package org.alex_melan.strata.format.container;

import static org.alex_melan.strata.format.container.RegionContainerTest.randomChunk;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import org.alex_melan.strata.format.StrataFormatException;
import org.alex_melan.strata.format.codec.EncodedChunk;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RegionContainerCrashTest {

    private static final ContainerOptions OPTS = ContainerOptions.DEFAULT;
    private static final int HEADER = 64;
    private static final int RECORD_HEADER = 28;

    // Local coordinates of the two chunks used throughout.
    private static final int AX = 3;
    private static final int AZ = 7;
    private static final int BX = 30;
    private static final int BZ = 0;

    @Test
    void truncationAtEveryByteOfLastRecordKeepsPreviousVersion(@TempDir Path dir) throws IOException {
        Path file = dir.resolve(RegionContainer.fileName(0, 0));
        EncodedChunk a1 = randomChunk(1, 150);
        EncodedChunk b1 = randomChunk(2, 170);
        EncodedChunk a2 = randomChunk(3, 200);
        EncodedChunk a3 = randomChunk(4, 120);

        try (RegionContainer region = RegionContainer.open(file, 0, 0, OPTS)) {
            region.write(AX, AZ, a1, 1);
            region.write(BX, BZ, b1, 1);
        }
        long s = Files.size(file);
        try (RegionContainer region = RegionContainer.open(file, 0, 0, OPTS)) {
            region.write(AX, AZ, a2, 2);
        }
        long s2 = Files.size(file);
        assertThat(s2).isEqualTo(s + RECORD_HEADER + 200);

        for (long cut = s; cut < s2; cut++) {
            Path copy = dir.resolve("cut-" + cut + ".strata");
            Files.copy(file, copy);
            try (FileChannel ch = FileChannel.open(copy, StandardOpenOption.WRITE)) {
                ch.truncate(cut);
            }

            try (RegionContainer region = RegionContainer.open(copy, 0, 0, OPTS)) {
                assertThat(region.read(AX, AZ)).as("A after cut at %d", cut).isEqualTo(a1);
                assertThat(region.read(BX, BZ)).as("B after cut at %d", cut).isEqualTo(b1);
                assertThat(region.fileBytes()).as("logical size after cut at %d", cut).isEqualTo(s);
                region.write(AX, AZ, a3, 3);
            }
            try (RegionContainer region = RegionContainer.open(copy, 0, 0, OPTS)) {
                assertThat(region.read(AX, AZ)).as("A after rewrite, cut at %d", cut).isEqualTo(a3);
                assertThat(region.read(BX, BZ)).as("B after rewrite, cut at %d", cut).isEqualTo(b1);
            }
            assertThat(Files.size(copy)).as("torn tail removed, cut at %d", cut).isEqualTo(s + RECORD_HEADER + 120);
            Files.delete(copy);
        }
    }

    @Test
    void flippedByteInLastRecordFallsBackToPreviousVersion(@TempDir Path dir) throws IOException {
        Path file = dir.resolve(RegionContainer.fileName(0, 0));
        EncodedChunk a1 = randomChunk(1, 150);
        EncodedChunk b1 = randomChunk(2, 170);
        EncodedChunk a2 = randomChunk(3, 200);

        try (RegionContainer region = RegionContainer.open(file, 0, 0, OPTS)) {
            region.write(AX, AZ, a1, 1);
            region.write(BX, BZ, b1, 1);
        }
        long s = Files.size(file);
        try (RegionContainer region = RegionContainer.open(file, 0, 0, OPTS)) {
            region.write(AX, AZ, a2, 2);
        }
        flipByte(file, s + RECORD_HEADER + 100);

        try (RegionContainer region = RegionContainer.open(file, 0, 0, OPTS)) {
            assertThat(region.read(AX, AZ)).isEqualTo(a1);
            assertThat(region.read(BX, BZ)).isEqualTo(b1);
            assertThat(region.entry(AX, AZ).orElseThrow().corrupted()).isFalse();
        }
    }

    @Test
    void ioErrorMidAppendLeavesContainerConsistent(@TempDir Path dir) throws IOException {
        Path file = dir.resolve(RegionContainer.fileName(0, 0));
        FaultyFileSystem fs = new FaultyFileSystem();
        EncodedChunk a1 = randomChunk(1, 150);
        EncodedChunk b1 = randomChunk(2, 170);
        EncodedChunk a2 = randomChunk(3, 200);
        EncodedChunk a3 = randomChunk(4, 120);
        long before = HEADER + RECORD_HEADER + 150 + RECORD_HEADER + 170;

        try (RegionContainer region = RegionContainer.open(file, 0, 0, OPTS, fs)) {
            region.write(AX, AZ, a1, 1);
            region.write(BX, BZ, b1, 1);
            assertThat(region.fileBytes()).isEqualTo(before);

            // Torn after 178 of 228 bytes: longer than A(v3)'s record, so leftovers would show if not cut off.
            fs.failNextWriteAfter(RECORD_HEADER + 150);
            assertThatThrownBy(() -> region.write(AX, AZ, a2, 2)).isInstanceOf(IOException.class);
            assertThat(Files.size(file)).isEqualTo(before + RECORD_HEADER + 150); // the torn bytes really are there

            assertThat(region.read(AX, AZ)).isEqualTo(a1);
            assertThat(region.fileBytes()).isEqualTo(before);
            region.write(AX, AZ, a3, 3);
            assertThat(region.read(AX, AZ)).isEqualTo(a3);
        }
        try (RegionContainer region = RegionContainer.open(file, 0, 0, OPTS)) {
            assertThat(region.read(AX, AZ)).isEqualTo(a3);
            assertThat(region.read(BX, BZ)).isEqualTo(b1);
            assertThat(region.fileBytes()).isEqualTo(Files.size(file)).isEqualTo(before + RECORD_HEADER + 120);
        }
    }

    @Test
    void corruptedRecordIsAnErrorWhenItIsTheOnlyVersion(@TempDir Path dir) throws IOException {
        Path file = dir.resolve(RegionContainer.fileName(0, 0));
        EncodedChunk a = randomChunk(1, 150);
        EncodedChunk b = randomChunk(2, 170);

        try (RegionContainer region = RegionContainer.open(file, 0, 0, OPTS)) {
            region.write(AX, AZ, a, 1);
            region.write(BX, BZ, b, 1);
        }
        flipByte(file, HEADER + RECORD_HEADER + 75); // inside A's body; B's intact record follows

        try (RegionContainer region = RegionContainer.open(file, 0, 0, OPTS)) {
            assertThatThrownBy(() -> region.read(AX, AZ))
                    .isInstanceOf(StrataFormatException.class)
                    .hasMessageContaining("corrupt");
            assertThat(region.read(BX, BZ)).isEqualTo(b);
            ChunkEntry entry = region.entry(AX, AZ).orElseThrow();
            assertThat(entry.corrupted()).isTrue();
            assertThat(entry.tombstone()).isFalse();
            assertThat(entry.offset()).isEqualTo(HEADER);
            assertThat(region.presentIndexes()).contains(AZ * 32 + AX);
        }
    }

    // --- Rules beyond the brief's list ---

    @Test
    void corruptedRecordInTheMiddleWinsOverOlderVersionAndIsHealedByAWrite(@TempDir Path dir) throws IOException {
        Path file = dir.resolve(RegionContainer.fileName(0, 0));
        EncodedChunk a1 = randomChunk(1, 150);
        EncodedChunk a2 = randomChunk(2, 160);
        EncodedChunk b = randomChunk(3, 170);
        EncodedChunk a3 = randomChunk(4, 180);

        try (RegionContainer region = RegionContainer.open(file, 0, 0, OPTS)) {
            region.write(AX, AZ, a1, 1);
            region.write(AX, AZ, a2, 2);
            region.write(BX, BZ, b, 3);
        }
        long a2Offset = HEADER + RECORD_HEADER + 150;
        flipByte(file, a2Offset + 10); // A(v2)'s dictId field: covered by the CRC, structure intact

        try (RegionContainer region = RegionContainer.open(file, 0, 0, OPTS)) {
            // Never silently roll back to v1: the latest version exists and is unreadable.
            assertThatThrownBy(() -> region.read(AX, AZ)).isInstanceOf(StrataFormatException.class);
            assertThat(region.entry(AX, AZ).orElseThrow().offset()).isEqualTo(a2Offset);
            region.write(AX, AZ, a3, 4);
            assertThat(region.read(AX, AZ)).isEqualTo(a3);
            assertThat(region.entry(AX, AZ).orElseThrow().corrupted()).isFalse();
        }
        try (RegionContainer region = RegionContainer.open(file, 0, 0, OPTS)) {
            assertThat(region.read(AX, AZ)).isEqualTo(a3);
            assertThat(region.read(BX, BZ)).isEqualTo(b);
        }
    }

    @Test
    void unreadableRecordFollowedByIntactRecordsIsNotTruncated(@TempDir Path dir) throws IOException {
        Path file = dir.resolve(RegionContainer.fileName(0, 0));
        try (RegionContainer region = RegionContainer.open(file, 0, 0, OPTS)) {
            region.write(AX, AZ, randomChunk(1, 150), 1);
            region.write(BX, BZ, randomChunk(2, 170), 1);
            region.write(0, 0, randomChunk(3, 50), 1);
        }
        flipByte(file, HEADER + 1); // A's record magic: its length can no longer be trusted
        byte[] before = Files.readAllBytes(file);

        assertThatThrownBy(() -> RegionContainer.open(file, 0, 0, OPTS))
                .isInstanceOf(StrataFormatException.class)
                .hasMessageContaining("intact record");
        assertThat(Files.readAllBytes(file)).isEqualTo(before);
    }

    @Test
    void readDetectsCorruptionThatHappensAfterOpen(@TempDir Path dir) throws IOException {
        Path file = dir.resolve(RegionContainer.fileName(0, 0));
        try (RegionContainer region = RegionContainer.open(file, 0, 0, OPTS)) {
            region.write(AX, AZ, randomChunk(1, 150), 1);
            flipByte(file, HEADER + RECORD_HEADER + 20);

            assertThatThrownBy(() -> region.read(AX, AZ))
                    .isInstanceOf(StrataFormatException.class)
                    .hasMessageContaining("checksum");
        }
    }

    static void flipByte(Path file, long position) throws IOException {
        try (FileChannel ch = FileChannel.open(file, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            ByteBuffer one = ByteBuffer.allocate(1);
            ch.read(one, position);
            one.put(0, (byte) (one.get(0) ^ 0xFF));
            ch.write(one.clear(), position);
        }
    }
}
