package org.alex_melan.strata.format.container;

import static org.alex_melan.strata.format.container.RegionContainerTest.randomChunk;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import org.alex_melan.strata.format.StrataFormatException;
import org.alex_melan.strata.format.codec.EncodedChunk;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RegionContainerCrashTest {

    private static final ContainerOptions OPTS = ContainerOptions.DEFAULT;
    /** For loops over hundreds of files: durability does not matter within one process. */
    private static final ContainerOptions NO_SYNC = new ContainerOptions(false, 256, 0.25, 262_144);
    private static final int HEADER = 64;
    private static final int RECORD_HEADER = 32;

    // Local coordinates of the two chunks used throughout.
    private static final int AX = 3;
    private static final int AZ = 7;
    private static final int BX = 30;
    private static final int BZ = 0;

    @Test
    @org.junit.jupiter.api.Tag("exhaustive")
    void truncationAtEveryByteOfLastRecordKeepsPreviousVersion(@TempDir Path dir) throws IOException {
        // With a checkpoint before the torn record (opened from it) and without one (full scan).
        for (boolean checkpointFirst : new boolean[] {true, false}) {
            Path file = dir.resolve("checkpoint-" + checkpointFirst + ".strata");
            EncodedChunk a1 = randomChunk(1, 150);
            EncodedChunk b1 = randomChunk(2, 170);
            EncodedChunk a2 = randomChunk(3, 200);
            EncodedChunk a3 = randomChunk(4, 120);

            IoConsumer<RegionContainer> first = region -> {
                region.write(AX, AZ, a1, 1);
                region.write(BX, BZ, b1, 1);
            };
            if (checkpointFirst) {
                try (RegionContainer region = RegionContainer.open(file, 0, 0, OPTS)) {
                    first.accept(region);
                }
            } else {
                writeAndCrash(file, first);
            }
            long s = Files.size(file);
            writeAndCrash(file, region -> region.write(AX, AZ, a2, 2));
            long s2 = Files.size(file);
            assertThat(s2).isEqualTo(s + RECORD_HEADER + 200);

            for (long cut = s; cut < s2; cut++) {
                Path copy = dir.resolve("cut-" + cut + ".strata");
                Files.copy(file, copy);
                try (FileChannel ch = FileChannel.open(copy, StandardOpenOption.WRITE)) {
                    ch.truncate(cut);
                }

                try (RegionContainer region = RegionContainer.open(copy, 0, 0, NO_SYNC)) {
                    assertThat(region.read(AX, AZ)).as("A after cut at %d", cut).isEqualTo(a1);
                    assertThat(region.read(BX, BZ)).as("B after cut at %d", cut).isEqualTo(b1);
                    assertThat(region.fileBytes()).as("logical size after cut at %d", cut).isEqualTo(s);
                    region.write(AX, AZ, a3, 3);
                }
                try (RegionContainer region = RegionContainer.open(copy, 0, 0, NO_SYNC)) {
                    assertThat(region.read(AX, AZ)).as("A after rewrite, cut at %d", cut).isEqualTo(a3);
                    assertThat(region.read(BX, BZ)).as("B after rewrite, cut at %d", cut).isEqualTo(b1);
                    assertThat(region.entry(AX, AZ).orElseThrow().offset())
                            .as("torn tail removed, cut at %d", cut)
                            .isEqualTo(s);
                }
                Files.delete(copy);
            }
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
        writeAndCrash(file, region -> region.write(AX, AZ, a2, 2)); // A(v2) is the last record of the file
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

            // Torn after 182 of 232 bytes: longer than A(v3)'s record, so leftovers would show if not cut off.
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
            assertThat(region.fileBytes()).isEqualTo(Files.size(file));
            assertThat(region.entry(AX, AZ).orElseThrow().offset()).as("torn bytes cut off").isEqualTo(before);
        }
    }

    @Test
    void corruptedRecordIsAnErrorWhenItIsTheOnlyVersion(@TempDir Path dir) throws IOException {
        Path file = dir.resolve(RegionContainer.fileName(0, 0));
        EncodedChunk a = randomChunk(1, 150);
        EncodedChunk b = randomChunk(2, 170);

        writeAndCrash(file, region -> {
            region.write(AX, AZ, a, 1);
            region.write(BX, BZ, b, 1);
        });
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

        writeAndCrash(file, region -> {
            region.write(AX, AZ, a1, 1);
            region.write(AX, AZ, a2, 2);
            region.write(BX, BZ, b, 3);
        });
        long a2Offset = HEADER + RECORD_HEADER + 150;
        flipByte(file, a2Offset + RECORD_HEADER + 10); // A(v2)'s body: header intact, body checksum fails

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
        writeAndCrash(file, region -> {
            region.write(AX, AZ, randomChunk(1, 150), 1);
            region.write(BX, BZ, randomChunk(2, 170), 1);
            region.write(0, 0, randomChunk(3, 50), 1);
        });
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

    // --- Regressions from the task review (probes P1..P4, ruling R6) ---

    @Test
    void damagedBodyLengthCannotSkipAnIntactRecord(@TempDir Path dir) throws IOException { // P1
        Path file = dir.resolve(RegionContainer.fileName(0, 0));
        writeAndCrash(file, region -> {
            region.write(0, 0, randomChunk(1, 100), 1);
            region.write(1, 0, randomChunk(2, 100), 1); // M
            region.write(2, 0, randomChunk(3, 256 - RECORD_HEADER), 1); // S: a 256-byte record, the only version
            region.write(3, 0, randomChunk(4, 50), 1);
        });
        long m = HEADER + RECORD_HEADER + 100;
        flipBits(file, m + 22, 0x01); // M's bodyLength 100 -> 356: would end exactly where the record after S starts
        byte[] before = Files.readAllBytes(file);

        assertThatThrownBy(() -> RegionContainer.open(file, 0, 0, OPTS))
                .isInstanceOf(StrataFormatException.class)
                .hasMessageContaining("intact record");
        assertThat(Files.readAllBytes(file)).isEqualTo(before);
    }

    @Test
    void damagedBodyLengthCannotSkipATombstone(@TempDir Path dir) throws IOException { // P2
        Path file = dir.resolve(RegionContainer.fileName(0, 0));
        writeAndCrash(file, region -> {
            region.write(0, 0, randomChunk(1, 100), 1);
            region.write(1, 0, randomChunk(2, 100), 1); // M
            region.delete(0, 0, 2); // a body-less record right after M
            region.write(2, 0, randomChunk(3, 50), 1);
        });
        long m = HEADER + RECORD_HEADER + 100;
        setByte(file, m + 23, 100 + RECORD_HEADER); // M's bodyLength now spans the tombstone too
        byte[] before = Files.readAllBytes(file);

        assertThatThrownBy(() -> RegionContainer.open(file, 0, 0, OPTS))
                .isInstanceOf(StrataFormatException.class)
                .hasMessageContaining("intact record");
        assertThat(Files.readAllBytes(file)).isEqualTo(before);
    }

    @Test
    void damagedBodyFollowedOnlyByATornAppendRollsBack(@TempDir Path dir) throws IOException { // P3, literal (c)
        Path file = dir.resolve(RegionContainer.fileName(0, 0));
        EncodedChunk a1 = randomChunk(1, 120);
        EncodedChunk onlyVersion = randomChunk(2, 90);
        writeAndCrash(file, region -> {
            region.write(5, 0, a1, 1);
            region.write(4, 0, onlyVersion, 1);
            region.write(5, 0, randomChunk(3, 100), 2); // X: body will read back damaged
            region.write(6, 0, randomChunk(4, 100), 2); // Y: torn
        });
        long x = HEADER + RECORD_HEADER + 120 + RECORD_HEADER + 90;
        long y = x + RECORD_HEADER + 100;
        try (FileChannel ch = FileChannel.open(file, StandardOpenOption.WRITE)) {
            ch.truncate(y + RECORD_HEADER + 50); // Y's header is complete, its body is not
        }
        flipByte(file, x + RECORD_HEADER + 10);

        // No intact record follows X, so X and Y are the tail: the slot rolls back, nothing throws.
        try (RegionContainer region = RegionContainer.open(file, 0, 0, OPTS)) {
            assertThat(region.read(5, 0)).isEqualTo(a1);
            assertThat(region.entry(5, 0).orElseThrow().corrupted()).isFalse();
            assertThat(region.read(6, 0)).isNull();
            assertThat(region.read(4, 0)).isEqualTo(onlyVersion);
            assertThat(region.fileBytes()).isEqualTo(x);
            region.write(7, 0, randomChunk(5, 10), 3);
        }
        try (RegionContainer region = RegionContainer.open(file, 0, 0, OPTS)) {
            assertThat(region.read(5, 0)).isEqualTo(a1);
            assertThat(region.presentIndexes()).containsExactly(4, 5, 7);
            assertThat(region.entry(7, 0).orElseThrow().offset()).isEqualTo(x); // X, Y cut off before the append
        }
    }

    @Test
    void damagedBodyOfAnOnlyVersionFollowedByATornAppendIsNoChunk(@TempDir Path dir) throws IOException {
        Path file = dir.resolve(RegionContainer.fileName(0, 0));
        writeAndCrash(file, region -> {
            region.write(5, 0, randomChunk(1, 100), 1); // X: the only version
            region.write(6, 0, randomChunk(2, 100), 1); // Y: torn
        });
        long y = HEADER + RECORD_HEADER + 100;
        try (FileChannel ch = FileChannel.open(file, StandardOpenOption.WRITE)) {
            ch.truncate(y + RECORD_HEADER + 50);
        }
        flipByte(file, HEADER + RECORD_HEADER + 10);

        try (RegionContainer region = RegionContainer.open(file, 0, 0, OPTS)) {
            assertThat(region.read(5, 0)).isNull(); // the accepted double fault (see the class Javadoc)
            assertThat(region.entry(5, 0)).isEmpty();
            assertThat(region.fileBytes()).isEqualTo(HEADER);
        }
    }

    @Test
    void consecutiveDamagedBodiesAreCorruptWhenAnIntactRecordFollows(@TempDir Path dir) throws IOException {
        Path file = dir.resolve(RegionContainer.fileName(0, 0));
        EncodedChunk z = randomChunk(3, 100);
        writeAndCrash(file, region -> {
            region.write(1, 0, randomChunk(1, 100), 1); // X
            region.write(2, 0, randomChunk(2, 100), 1); // Y
            region.write(3, 0, z, 1); // Z, intact
        });
        long y = HEADER + RECORD_HEADER + 100;
        flipByte(file, HEADER + RECORD_HEADER + 10); // X's body
        flipByte(file, y + RECORD_HEADER + 10); // Y's body: X is followed by Y, which is not intact

        try (RegionContainer region = RegionContainer.open(file, 0, 0, OPTS)) {
            assertThatThrownBy(() -> region.read(1, 0)).isInstanceOf(StrataFormatException.class);
            assertThatThrownBy(() -> region.read(2, 0)).isInstanceOf(StrataFormatException.class);
            assertThat(region.read(3, 0)).isEqualTo(z);
            assertThat(region.presentIndexes()).containsExactly(1, 2, 3);
            assertThat(region.fileBytes()).isEqualTo(Files.size(file));
        }
    }

    @Test
    void consecutiveDamagedBodiesAtTheEndAreTail(@TempDir Path dir) throws IOException {
        Path file = dir.resolve(RegionContainer.fileName(0, 0));
        EncodedChunk a1 = randomChunk(1, 100);
        writeAndCrash(file, region -> {
            region.write(1, 0, a1, 1);
            region.write(1, 0, randomChunk(2, 100), 2); // X
            region.write(2, 0, randomChunk(3, 100), 2); // Y, last
        });
        long x = HEADER + RECORD_HEADER + 100;
        flipByte(file, x + RECORD_HEADER + 10);
        flipByte(file, x + RECORD_HEADER + 100 + RECORD_HEADER + 10);

        try (RegionContainer region = RegionContainer.open(file, 0, 0, OPTS)) {
            assertThat(region.read(1, 0)).isEqualTo(a1);
            assertThat(region.read(2, 0)).isNull();
            assertThat(region.fileBytes()).isEqualTo(x);
        }
    }

    @Test
    void damagedIndexFieldCannotMoveARecordToAnotherSlot(@TempDir Path dir) throws IOException { // P4
        Path file = dir.resolve(RegionContainer.fileName(0, 0));
        writeAndCrash(file, region -> {
            region.write(7, 0, randomChunk(1, 100), 1);
            region.write(8, 0, randomChunk(2, 100), 1);
        });
        flipBits(file, HEADER + 7, 0x01); // index 7 -> 6
        byte[] before = Files.readAllBytes(file);

        assertThatThrownBy(() -> RegionContainer.open(file, 0, 0, OPTS))
                .isInstanceOf(StrataFormatException.class)
                .hasMessageContaining("intact record");
        assertThat(Files.readAllBytes(file)).isEqualTo(before);
    }

    @Test
    void damagedBodyThenDamagedHeaderInFrontOfIntactRecordsRefusesToOpen(@TempDir Path dir) throws IOException {
        Path file = dir.resolve(RegionContainer.fileName(0, 0));
        writeAndCrash(file, region -> {
            region.write(1, 0, randomChunk(1, 100), 1); // X
            region.write(2, 0, randomChunk(2, 100), 1); // Y
            region.write(3, 0, randomChunk(3, 100), 1); // Z, intact
        });
        long y = HEADER + RECORD_HEADER + 100;
        flipByte(file, HEADER + RECORD_HEADER + 10); // X's body
        flipByte(file, y + 1); // Y's magic: X is not followed by a valid header
        byte[] before = Files.readAllBytes(file);

        assertThatThrownBy(() -> RegionContainer.open(file, 0, 0, OPTS))
                .isInstanceOf(StrataFormatException.class)
                .hasMessageContaining("intact record");
        assertThat(Files.readAllBytes(file)).isEqualTo(before);
    }

    @Test
    void damagedHeaderOfTheLastRecordIsATornTail(@TempDir Path dir) throws IOException {
        Path file = dir.resolve(RegionContainer.fileName(0, 0));
        EncodedChunk a1 = randomChunk(1, 100);
        writeAndCrash(file, region -> {
            region.write(AX, AZ, a1, 1);
            region.write(AX, AZ, randomChunk(2, 100), 2);
        });
        flipBits(file, HEADER + RECORD_HEADER + 100 + 7, 0x01); // last record's index: nothing intact after it

        try (RegionContainer region = RegionContainer.open(file, 0, 0, OPTS)) {
            assertThat(region.read(AX, AZ)).isEqualTo(a1);
            assertThat(region.fileBytes()).isEqualTo(HEADER + RECORD_HEADER + 100);
        }
    }

    @FunctionalInterface
    interface IoConsumer<T> {
        void accept(T t) throws IOException;
    }

    /**
     * Runs {@code writes} on {@code file} and leaves the file as a crash right after them would: every record written,
     * but none of what {@code close()} adds (its checkpoint). Without a checkpoint covering them, the records are
     * judged by the scan rules on the next open.
     */
    static void writeAndCrash(Path file, IoConsumer<RegionContainer> writes) throws IOException {
        Path image = file.resolveSibling(file.getFileName() + ".crash");
        try (RegionContainer region = RegionContainer.open(file, 0, 0, OPTS)) {
            writes.accept(region);
            Files.copy(file, image);
        }
        Files.move(image, file, StandardCopyOption.REPLACE_EXISTING);
    }

    static void flipByte(Path file, long position) throws IOException {
        flipBits(file, position, 0xFF);
    }

    static void setByte(Path file, long position, int value) throws IOException {
        try (FileChannel ch = FileChannel.open(file, StandardOpenOption.WRITE)) {
            ch.write(ByteBuffer.wrap(new byte[] {(byte) value}), position);
        }
    }

    static void flipBits(Path file, long position, int mask) throws IOException {
        try (FileChannel ch = FileChannel.open(file, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            ByteBuffer one = ByteBuffer.allocate(1);
            ch.read(one, position);
            one.put(0, (byte) (one.get(0) ^ mask));
            ch.write(one.clear(), position);
        }
    }
}
