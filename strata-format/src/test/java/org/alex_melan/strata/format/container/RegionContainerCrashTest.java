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
import java.util.List;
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

        long checkpoint = writeBehindACheckpoint(file, region -> {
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

    // --- Rules beyond the brief's list (bit rot: the records lie before the checkpoint the header points to) ---

    @Test
    void corruptedRecordInTheMiddleWinsOverOlderVersionAndIsHealedByAWrite(@TempDir Path dir) throws IOException {
        Path file = dir.resolve(RegionContainer.fileName(0, 0));
        EncodedChunk a1 = randomChunk(1, 150);
        EncodedChunk a2 = randomChunk(2, 160);
        EncodedChunk b = randomChunk(3, 170);
        EncodedChunk a3 = randomChunk(4, 180);

        long checkpoint = writeBehindACheckpoint(file, region -> {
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
        long checkpoint = writeBehindACheckpoint(file, region -> {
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
        long checkpoint = writeBehindACheckpoint(file, region -> {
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
        long checkpoint = writeBehindACheckpoint(file, region -> {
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
        long checkpoint = writeBehindACheckpoint(file, region -> {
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
            assertThat(region.fileBytes()).as("the damaged checkpoint is the tail").isEqualTo(checkpoint);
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
        long checkpoint = writeBehindACheckpoint(file, region -> {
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
    void afterTheCheckpointADamagedLengthOrIndexResyncsAtTheNextIntactRecord(@TempDir Path dir) throws IOException {
        // P1, P2 and P4 in the part of the file written since the last checkpoint: crash damage (ruling R23).
        record Damage(String name, long position, int mask) {}
        long m = HEADER + RECORD_HEADER + 100;
        List<Damage> damages = List.of(
                new Damage("bodyLength 100 -> 356", m + 22, 0x01),
                new Damage("index 1 -> 0", m + 7, 0x01),
                new Damage("magic", m + 1, 0xFF));
        for (Damage damage : damages) {
            Path file = dir.resolve(damage.name().replace(' ', '_').replace(">", "") + ".strata");
            EncodedChunk first = randomChunk(1, 100);
            EncodedChunk s = randomChunk(3, 256 - RECORD_HEADER);
            EncodedChunk last = randomChunk(4, 50);
            writeAndCrash(file, region -> {
                region.write(0, 0, first, 1);
                region.write(1, 0, randomChunk(2, 100), 1); // M, damaged below
                region.delete(0, 0, 2); // a body-less record right after M
                region.write(2, 0, s, 1);
                region.write(3, 0, last, 1);
            });
            flipBits(file, damage.position(), damage.mask());

            try (RegionContainer region = RegionContainer.open(file, 0, 0, OPTS)) {
                assertThat(region.read(1, 0)).as(damage.name()).isNull(); // M's only version: no chunk
                assertThat(region.read(0, 0)).as(damage.name() + ": the tombstone after M").isNull();
                assertThat(region.entry(0, 0).orElseThrow().tombstone()).as(damage.name()).isTrue();
                assertThat(region.read(2, 0)).as(damage.name()).isEqualTo(s);
                assertThat(region.read(3, 0)).as(damage.name()).isEqualTo(last);
                assertThat(region.skippedDamage()).as(damage.name()).containsExactly(
                        new RegionContainer.SkippedDamage(m, RECORD_HEADER + 100));
            }
        }
    }

    @Test
    void damagedBodyThenDamagedHeaderInFrontOfIntactRecordsRefusesToOpen(@TempDir Path dir) throws IOException {
        Path file = dir.resolve(RegionContainer.fileName(0, 0));
        long checkpoint = writeBehindACheckpoint(file, region -> {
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

    // --- Ruling R23: damage after the header's checkpoint is crash damage (resync + rollback) ---

    /** The reviewer's probe (F-C1): sync off, flush, more writes, then power loss. */
    private record Probe(Path file, EncodedChunk v1, EncodedChunk[] late, long holeAt, long checkpoint) {}

    /**
     * Slots 0..3 and slot 6 (version 1) are written and flushed (a checkpoint the header points to); then slots 5,
     * 6 (version 2) and 7 are appended without sync and the process dies. {@code holeAt} is where slot 6's version 2
     * starts.
     */
    private static Probe probe(Path dir, boolean flushAfterLateWrites) throws IOException {
        Files.createDirectories(dir);
        Path file = dir.resolve(RegionContainer.fileName(0, 0));
        Path image = dir.resolve("image.strata");
        EncodedChunk v1 = randomChunk(60, 900);
        EncodedChunk[] late = {randomChunk(50, 3000), randomChunk(61, 3000), randomChunk(70, 3000)};
        long holeAt;
        long checkpoint;
        try (RegionContainer region = RegionContainer.open(file, 0, 0, NO_SYNC)) {
            for (int i = 0; i < 4; i++) {
                region.write(i, 0, randomChunk(i, 700), 1);
            }
            region.write(6, 0, v1, 1);
            region.flush();
            region.write(5, 0, late[0], 2);
            holeAt = region.fileBytes();
            region.write(6, 0, late[1], 2);
            region.write(7, 0, late[2], 2);
            if (flushAfterLateWrites) {
                region.flush();
            }
            checkpoint = CheckpointTest.checkpointOffset(file);
            Files.copy(file, image); // the process dies here
        }
        Files.move(image, file, StandardCopyOption.REPLACE_EXISTING);
        return new Probe(file, v1, late, holeAt, checkpoint);
    }

    private static void zero(Path file, long position, int bytes) throws IOException {
        try (FileChannel ch = FileChannel.open(file, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            ch.write(ByteBuffer.allocate(bytes), position);
        }
    }

    @Test
    void aHoleOverARecordHeaderAfterTheCheckpointResyncsAndRollsTheSlotBack(@TempDir Path dir) throws IOException {
        Probe p = probe(dir, false);
        assertThat(p.holeAt()).isGreaterThan(p.checkpoint());
        zero(p.file(), p.holeAt(), RECORD_HEADER);
        long recordBytes = RECORD_HEADER + 3000;

        try (RegionContainer region = RegionContainer.open(p.file(), 0, 0, OPTS)) {
            assertThat(region.read(6, 0)).as("rolled back to the previous version").isEqualTo(p.v1());
            assertThat(region.entry(6, 0).orElseThrow().corrupted()).isFalse();
            assertThat(region.read(5, 0)).as("intact record before the hole").isEqualTo(p.late()[0]);
            assertThat(region.read(7, 0)).as("intact record after the hole").isEqualTo(p.late()[2]);
            assertThat(region.fileBytes()).isEqualTo(Files.size(p.file()));
            assertThat(region.skippedDamage()).containsExactly(
                    new RegionContainer.SkippedDamage(p.holeAt(), recordBytes));
            assertThat(region.recoveryWarning()).hasValueSatisfying(w -> assertThat(w)
                    .contains(p.file().toString()).contains(String.valueOf(p.holeAt())).contains("1 damaged"));
            assertThat(region.garbageBytes()).as("the skipped bytes are garbage").isGreaterThanOrEqualTo(recordBytes);
        } // close() writes a checkpoint: the rollback is settled
        try (RegionContainer region = RegionContainer.open(p.file(), 0, 0, OPTS)) {
            assertThat(region.recoveryWarning()).isEmpty();
            assertThat(region.read(6, 0)).isEqualTo(p.v1());
            assertThat(region.read(7, 0)).isEqualTo(p.late()[2]);
            region.compact(i -> false);
            assertThat(region.garbageBytes()).isZero();
            assertThat(region.read(6, 0)).isEqualTo(p.v1());
        }
    }

    @Test
    void aHoleOverABodyAfterTheCheckpointRollsTheSlotBackInsteadOfMarkingItCorrupt(@TempDir Path dir)
            throws IOException {
        Probe p = probe(dir, false);
        zero(p.file(), p.holeAt() + RECORD_HEADER + 100, 1000);

        try (RegionContainer region = RegionContainer.open(p.file(), 0, 0, OPTS)) {
            assertThat(region.entry(6, 0).orElseThrow().corrupted()).isFalse();
            assertThat(region.read(6, 0)).isEqualTo(p.v1());
            assertThat(region.read(5, 0)).isEqualTo(p.late()[0]);
            assertThat(region.read(7, 0)).isEqualTo(p.late()[2]);
            assertThat(region.skippedDamage()).hasSize(1);
        }
    }

    @Test
    void aReadOnlyOpenRollsBackInMemoryAndLeavesTheFileAlone(@TempDir Path dir) throws IOException {
        Probe p = probe(dir, false);
        zero(p.file(), p.holeAt(), RECORD_HEADER);
        byte[] before = Files.readAllBytes(p.file());

        try (RegionContainer region = RegionContainer.openReadOnly(p.file(), 0, 0)) {
            assertThat(region.read(6, 0)).isEqualTo(p.v1());
            assertThat(region.read(7, 0)).isEqualTo(p.late()[2]);
            assertThat(region.recoveryWarning()).isPresent();
        }
        assertThat(Files.readAllBytes(p.file())).isEqualTo(before);
    }

    @Test
    void severalHolesAfterTheCheckpointAreAllSkipped(@TempDir Path dir) throws IOException {
        Probe p = probe(dir, false);
        long recordBytes = RECORD_HEADER + 3000;
        long five = p.holeAt() - recordBytes;
        zero(p.file(), five + RECORD_HEADER + 10, 10); // slot 5's body: its header stays valid
        zero(p.file(), p.holeAt() + 5, 20); // inside slot 6's header

        try (RegionContainer region = RegionContainer.open(p.file(), 0, 0, OPTS)) {
            assertThat(region.read(5, 0)).as("its only version was damaged").isNull();
            assertThat(region.read(6, 0)).isEqualTo(p.v1());
            assertThat(region.read(7, 0)).isEqualTo(p.late()[2]);
            assertThat(region.skippedDamage()).containsExactly(
                    new RegionContainer.SkippedDamage(five, recordBytes),
                    new RegionContainer.SkippedDamage(p.holeAt(), recordBytes));
            assertThat(region.recoveryWarning()).hasValueSatisfying(w -> assertThat(w).contains("2 damaged"));
        }

        // Damage in the last record of the file is a torn tail, as before: it is cut off, not skipped.
        Probe q = probe(dir.resolve("q"), false);
        long seven = q.holeAt() + recordBytes;
        zero(q.file(), seven + RECORD_HEADER + 10, 10);
        try (RegionContainer region = RegionContainer.open(q.file(), 0, 0, OPTS)) {
            assertThat(region.read(7, 0)).isNull();
            assertThat(region.read(6, 0)).isEqualTo(q.late()[1]);
            assertThat(region.fileBytes()).isEqualTo(seven);
            assertThat(region.skippedDamage()).isEmpty();
        }
    }

    @Test
    void withoutAnyCheckpointTheWholeFileIsCrashDamage(@TempDir Path dir) throws IOException {
        Path file = dir.resolve(RegionContainer.fileName(0, 0));
        EncodedChunk z = randomChunk(3, 100);
        writeAndCrash(file, region -> { // no checkpoint at all: the header points to none
            region.write(1, 0, randomChunk(1, 100), 1); // X
            region.write(2, 0, randomChunk(2, 100), 1); // Y
            region.write(3, 0, z, 1);
        });
        flipByte(file, HEADER + 1); // X's magic
        flipByte(file, HEADER + RECORD_HEADER + 100 + RECORD_HEADER + 10); // Y's body

        try (RegionContainer region = RegionContainer.open(file, 0, 0, OPTS)) {
            assertThat(region.read(1, 0)).isNull();
            assertThat(region.read(2, 0)).isNull();
            assertThat(region.read(3, 0)).isEqualTo(z);
            assertThat(region.presentIndexes()).containsExactly(3);
            assertThat(region.skippedDamage()).as("from X's untrusted header up to Z, the next intact record")
                    .containsExactly(new RegionContainer.SkippedDamage(HEADER, 2L * (RECORD_HEADER + 100)));
        }
    }

    @Test
    void aDamagedFileHeaderTreatsWhatFollowsTheLastCheckpointAsCrashDamage(@TempDir Path dir) throws IOException {
        Probe p = probe(dir, false);
        zero(p.file(), p.holeAt(), RECORD_HEADER);
        flipByte(p.file(), 25); // the header's checksum fails: which checkpoint it pointed to is unknown

        try (RegionContainer region = RegionContainer.open(p.file(), 0, 0, OPTS)) {
            assertThat(region.read(6, 0)).isEqualTo(p.v1());
            assertThat(region.read(7, 0)).isEqualTo(p.late()[2]);
        }
    }

    @Test
    void theSameHoleBeforeTheCheckpointIsBitRotAndMarksTheSlotCorrupt(@TempDir Path dir) throws IOException {
        Probe p = probe(dir, true); // the late writes are behind a checkpoint that was forced
        assertThat(p.holeAt()).isLessThan(p.checkpoint());
        zero(p.file(), p.holeAt(), RECORD_HEADER);

        try (RegionContainer region = RegionContainer.open(p.file(), 0, 0, OPTS)) {
            assertThatThrownBy(() -> region.read(6, 0)).isInstanceOf(StrataFormatException.class);
            assertThat(region.entry(6, 0).orElseThrow().corrupted()).isTrue();
            assertThat(region.read(7, 0)).isEqualTo(p.late()[2]);
            assertThat(region.recoveryWarning()).isEmpty();
        }
    }

    @Test
    void theSameBodyHoleBeforeTheCheckpointMarksTheSlotCorrupt(@TempDir Path dir) throws IOException {
        Probe p = probe(dir, true);
        zero(p.file(), p.holeAt() + RECORD_HEADER + 100, 1000);

        try (RegionContainer region = RegionContainer.open(p.file(), 0, 0, OPTS)) {
            assertThatThrownBy(() -> region.read(6, 0)).isInstanceOf(StrataFormatException.class);
            assertThat(region.entry(6, 0).orElseThrow().corrupted()).isTrue();
        }
    }

    @Test
    void theSameHoleBeforeAnUnreadableCheckpointStillRefusesToOpen(@TempDir Path dir) throws IOException {
        Probe p = probe(dir, true);
        zero(p.file(), p.holeAt(), RECORD_HEADER);
        breakCheckpoint(p.file()); // the scan from the start now meets the hole, which lies before the checkpoint
        byte[] before = Files.readAllBytes(p.file());

        assertThatThrownBy(() -> RegionContainer.open(p.file(), 0, 0, OPTS))
                .isInstanceOf(StrataFormatException.class)
                .hasMessageContaining("intact record");
        assertThat(Files.readAllBytes(p.file())).isEqualTo(before);
    }

    // --- Ruling R33: a resync never applies a record image that belongs to another file or is older ----------------

    private static EncodedChunk filled(char c, int n) {
        byte[] body = new byte[n];
        java.util.Arrays.fill(body, (byte) c);
        return new EncodedChunk(org.alex_melan.strata.format.codec.CodecId.RAW, 0, n, body);
    }

    /** The bytes of the record of a slot as they are in {@code file} now. */
    private static byte[] recordImage(Path file, ChunkEntry e) throws IOException {
        byte[] all = Files.readAllBytes(file);
        return java.util.Arrays.copyOfRange(all, (int) e.offset(), (int) e.offset() + RECORD_HEADER + e.bodyLength());
    }

    /** A crashed region file and the offset of slot 6's record, whose header the crash lost. */
    private record Crash(Path file, long six) {
        /** Puts {@code image} inside slot 6's body, as a hole of stale disk blocks may show it. */
        void showInTheHole(byte[] image) throws IOException {
            byte[] bytes = Files.readAllBytes(file);
            System.arraycopy(image, 0, bytes, (int) six + 100, image.length);
            Files.write(file, bytes);
        }
    }

    /**
     * {@code before} writes slot 5 (and may compact); a checkpoint follows; then slots 6 (2000 bytes) and 7 are
     * appended without sync and the process dies, and slot 6's record header is lost.
     */
    private static Crash crashWithAHole(Path dir, IoConsumer<RegionContainer> before) throws IOException {
        Files.createDirectories(dir);
        Path file = dir.resolve(RegionContainer.fileName(0, 0));
        byte[] snapshot;
        long six;
        try (RegionContainer v = RegionContainer.open(file, 0, 0, NO_SYNC)) {
            before.accept(v);
            v.flush(); // the checkpoint the header points to
            v.write(6, 0, filled('X', 2000), 20);
            v.write(7, 0, filled('Y', 100), 20);
            six = v.entry(6, 0).orElseThrow().offset();
            snapshot = Files.readAllBytes(file); // power lost: close() never writes its checkpoint
        }
        java.util.Arrays.fill(snapshot, (int) six, (int) six + RECORD_HEADER, (byte) 0);
        Files.write(file, snapshot);
        return new Crash(file, six);
    }

    @Test
    void aRecordImageOfAnotherRegionFileInsideAHoleIsNotApplied(@TempDir Path dir) throws IOException {
        // The re-review's probe (N1): another region's record of slot 5 inside the hole.
        Path foreignFile = Files.createDirectories(dir.resolve("f")).resolve(RegionContainer.fileName(9, 9));
        byte[] foreign;
        try (RegionContainer f = RegionContainer.open(foreignFile, 9, 9, NO_SYNC)) {
            f.write(5, 0, filled('F', 200), 30);
            foreign = recordImage(foreignFile, f.entry(5, 0).orElseThrow());
        }
        Crash crash = crashWithAHole(dir.resolve("v"), v -> v.write(5, 0, filled('G', 200), 10));
        crash.showInTheHole(foreign);

        try (RegionContainer r = RegionContainer.openReadOnly(crash.file(), 0, 0)) {
            assertThat((char) r.read(5, 0).body()[0]).as("the checkpointed version").isEqualTo('G');
            assertThat(r.read(6, 0)).isNull();
            assertThat((char) r.read(7, 0).body()[0]).isEqualTo('Y');
            // it does not even verify (another file's nonce): only the damaged range is skipped
            assertThat(r.skippedDamage()).singleElement().satisfies(d -> assertThat(d.offset()).isEqualTo(crash.six()));
        }
    }

    @Test
    void aRecordImageOfThePreCompactionFileInsideAHoleIsNotApplied(@TempDir Path dir) throws IOException {
        byte[][] old = new byte[1][];
        Path file = dir.resolve(RegionContainer.fileName(0, 0));
        Crash crash = crashWithAHole(dir, v -> {
            v.write(5, 0, filled('A', 200), 10);
            old[0] = recordImage(file, v.entry(5, 0).orElseThrow()); // its blocks are freed by the compaction
            v.write(5, 0, filled('B', 200), 11);
            v.compact(i -> false); // a new file with a new nonce
        });
        crash.showInTheHole(old[0]);

        try (RegionContainer r = RegionContainer.openReadOnly(crash.file(), 0, 0)) {
            assertThat((char) r.read(5, 0).body()[0]).isEqualTo('B');
            assertThat((char) r.read(7, 0).body()[0]).isEqualTo('Y');
        }
    }

    @Test
    void aNewerVersionFoundAfterAResyncIsApplied(@TempDir Path dir) throws IOException {
        Path file = dir.resolve(RegionContainer.fileName(0, 0));
        byte[] snapshot;
        long six;
        try (RegionContainer v = RegionContainer.open(file, 0, 0, NO_SYNC)) {
            v.write(5, 0, filled('A', 200), 10);
            v.flush();
            v.write(6, 0, filled('X', 2000), 20);
            v.write(5, 0, filled('C', 200), 21); // a real, newer record right after the hole
            six = v.entry(6, 0).orElseThrow().offset();
            snapshot = Files.readAllBytes(file);
        }
        java.util.Arrays.fill(snapshot, (int) six, (int) six + RECORD_HEADER, (byte) 0);
        Files.write(file, snapshot);

        try (RegionContainer r = RegionContainer.openReadOnly(file, 0, 0)) {
            assertThat((char) r.read(5, 0).body()[0]).isEqualTo('C');
        }
    }

    @Test
    void aNewerRecordWithAnOlderTimestampAfterAResyncIsStillApplied(@TempDir Path dir) throws IOException {
        // R37 (B2), the re-review's clock-back probe: NTP stepped the clock back between two writes of slot 5, and a
        // crash hole lies between them. The record order in the file decides, never the wall clock.
        Path file = dir.resolve(RegionContainer.fileName(0, 0));
        byte[] snapshot;
        long six;
        try (RegionContainer v = RegionContainer.open(file, 0, 0, NO_SYNC)) {
            v.write(5, 0, filled('A', 200), 1000);
            v.flush();
            v.write(6, 0, filled('X', 2000), 1001);
            v.write(5, 0, filled('C', 200), 995);
            six = v.entry(6, 0).orElseThrow().offset();
            snapshot = Files.readAllBytes(file);
        }
        java.util.Arrays.fill(snapshot, (int) six, (int) six + RECORD_HEADER, (byte) 0);
        Files.write(file, snapshot);

        try (RegionContainer r = RegionContainer.openReadOnly(file, 0, 0)) {
            assertThat((char) r.read(5, 0).body()[0]).as("the newest write").isEqualTo('C');
            assertThat(r.recoveryWarning()).hasValueSatisfying(w -> assertThat(w).doesNotContain("older"));
        }
    }

    // --- Ruling R37 (B1): a new file's header is on disk before any record is appended, whatever sync says ---------

    @Test
    void aNewFilesHeaderIsForcedBeforeItsFirstRecordEvenWithoutSync(@TempDir Path dir) throws IOException {
        Path file = dir.resolve(RegionContainer.fileName(0, 0));
        FaultyFileSystem fs = new FaultyFileSystem();
        try (RegionContainer region = RegionContainer.open(file, 0, 0, NO_SYNC, fs)) {
            region.write(0, 0, filled('a', 100), 1);
            region.write(1, 0, filled('b', 100), 1);

            assertThat(fs.events()).containsExactly(
                    "write 0 " + HEADER, "force", "force folder", // once, at creation of the region file
                    "write " + HEADER + " " + RECORD_HEADER, "write " + (HEADER + RECORD_HEADER) + " 100",
                    "write " + (HEADER + RECORD_HEADER + 100) + " " + RECORD_HEADER,
                    "write " + (HEADER + 2 * RECORD_HEADER + 100) + " 100");
            assertThat(RegionContainerTest.nonce(file)).isNotZero();
        }
    }

    @Test
    void aFileRecreatedAfterCompactionEmptiedItGetsAForcedHeaderToo(@TempDir Path dir) throws IOException {
        Path file = dir.resolve(RegionContainer.fileName(0, 0));
        FaultyFileSystem fs = new FaultyFileSystem();
        try (RegionContainer region = RegionContainer.open(file, 0, 0, NO_SYNC, fs)) {
            region.write(0, 0, filled('a', 100), 1);
            region.delete(0, 0, 2);
            region.compact(i -> false); // nothing left: the file is deleted
            assertThat(file).doesNotExist();
            fs.clearEvents();

            region.write(1, 0, filled('b', 100), 3);

            assertThat(fs.events()).startsWith("write 0 " + HEADER, "force");
        }
    }

    @Test
    void losingTheFirstPageOfANewFileBeforeItsFirstCheckpointKeepsItsLaterRecords(@TempDir Path dir)
            throws IOException {
        // The re-review's first-page probe (B1). Twelve records, no sync, power lost before the first checkpoint, and
        // page 0 never got its later writes. Its header was forced at creation, so the disk shows that header and
        // zeros after it: the records of page 0 are lost, the later ones are found.
        Path file = dir.resolve(RegionContainer.fileName(0, 0));
        byte[] snapshot;
        try (RegionContainer v = RegionContainer.open(file, 0, 0, NO_SYNC)) {
            for (int i = 0; i < 12; i++) {
                v.write(i, 0, filled((char) ('a' + i), 1500), 100 + i);
            }
            snapshot = Files.readAllBytes(file);
        }
        java.util.Arrays.fill(snapshot, HEADER, 4096, (byte) 0);
        Files.write(file, snapshot);

        try (RegionContainer r = RegionContainer.open(file, 0, 0, OPTS)) {
            int[] present = r.presentIndexes().toArray();
            assertThat(present).containsExactly(3, 4, 5, 6, 7, 8, 9, 10, 11); // record 2 straddles the page
            for (int i : present) {
                assertThat((char) r.read(i, 0).body()[0]).isEqualTo((char) ('a' + i));
            }
            assertThat(r.recoveryWarning()).isPresent();
        }
    }

    @FunctionalInterface
    interface IoConsumer<T> {
        void accept(T t) throws IOException;
    }

    /**
     * Runs {@code writes} on {@code file} without sync and leaves the file as a crash right after them would: every
     * record written, but none of what {@code close()} adds (its checkpoint). Without a checkpoint covering them, the
     * records are judged by the scan rules on the next open; damage among them may be the crash's, since nothing says
     * that they were forced ({@link ForcedAppendsTest} has the other case).
     */
    static void writeAndCrash(Path file, IoConsumer<RegionContainer> writes) throws IOException {
        Path image = file.resolveSibling(file.getFileName() + ".crash");
        try (RegionContainer region = RegionContainer.open(file, 0, 0, NO_SYNC)) {
            writes.accept(region);
            Files.copy(file, image);
        }
        Files.move(image, file, StandardCopyOption.REPLACE_EXISTING);
    }

    /**
     * Runs {@code writes}, flushes (a checkpoint the file header points to, forced: everything before it is on disk)
     * and leaves the file as a crash right after. Then damages that checkpoint's body, so that the next open cannot use
     * it and scans the records before it, which are bit rot if damaged (ruling R23: R6/R7 rules apply). Returns the
     * checkpoint's offset; the damaged checkpoint is the file's tail.
     */
    static long writeBehindACheckpoint(Path file, IoConsumer<RegionContainer> writes) throws IOException {
        writeAndCrash(file, region -> {
            writes.accept(region);
            region.flush();
        });
        return breakCheckpoint(file);
    }

    /** Damages the body of the checkpoint the file header points to; returns its offset. */
    static long breakCheckpoint(Path file) throws IOException {
        long checkpoint = CheckpointTest.checkpointOffset(file);
        assertThat(checkpoint).isPositive();
        flipByte(file, checkpoint + RECORD_HEADER + 5);
        return checkpoint;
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
