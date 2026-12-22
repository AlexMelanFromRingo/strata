package org.alex_melan.strata.format.container;

import static org.alex_melan.strata.format.container.RegionContainerCrashTest.flipByte;
import static org.alex_melan.strata.format.container.RegionContainerTest.randomChunk;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import org.alex_melan.strata.format.StrataFormatException;
import org.alex_melan.strata.format.codec.EncodedChunk;
import org.alex_melan.strata.format.container.RecordCodec.FileHeader;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The file header flag "every append since the last checkpoint was forced" (the tail of rulings R23 and R30): with it,
 * a damaged record in front of an intact one cannot come from a crash, so it is bit rot and never rolls a chunk back.
 */
class ForcedAppendsTest {

    private static final ContainerOptions SYNC = ContainerOptions.DEFAULT;
    private static final ContainerOptions NO_SYNC = new ContainerOptions(false, 256, 0.25, 262_144);
    private static final int HEADER = 64;
    private static final int RECORD_HEADER = 32;

    private static boolean flag(byte[] file) throws IOException {
        FileHeader header = RecordCodec.decodeFileHeader(Arrays.copyOf(file, HEADER));
        assertThat(header).as("a valid header").isNotNull();
        return header.appendsForced();
    }

    private static boolean flag(Path file) throws IOException {
        return flag(Files.readAllBytes(file));
    }

    /** Three records of 100-byte bodies, versions 1 of slots 1..3, then a crash: no checkpoint. */
    private static Path threeRecordsThenACrash(Path dir, ContainerOptions options) throws IOException {
        Path file = dir.resolve(RegionContainer.fileName(0, 0));
        Path image = dir.resolve("image");
        try (RegionContainer region = RegionContainer.open(file, 0, 0, options)) {
            for (int i = 1; i <= 3; i++) {
                region.write(i, 0, randomChunk(i, 100), 1);
            }
            Files.copy(file, image);
        }
        Files.move(image, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        return file;
    }

    // --- What the flag decides --------------------------------------------------------------------------------------

    @Test
    void aDamagedBodyAfterForcedAppendsIsACorruptChunkNotARollback(@TempDir Path dir) throws IOException {
        Path file = threeRecordsThenACrash(dir, SYNC);
        assertThat(flag(file)).isTrue();
        flipByte(file, HEADER + RECORD_HEADER + 100 + RECORD_HEADER + 10); // slot 2: an intact record follows

        try (RegionContainer region = RegionContainer.open(file, 0, 0, SYNC)) {
            assertThatThrownBy(() -> region.read(2, 0)).isInstanceOf(StrataFormatException.class);
            assertThat(region.entry(2, 0).orElseThrow().corrupted()).isTrue();
            assertThat(region.read(1, 0)).isEqualTo(randomChunk(1, 100));
            assertThat(region.read(3, 0)).isEqualTo(randomChunk(3, 100));
            assertThat(region.recoveryWarning()).isEmpty();
        }
        // The checkpoint of close() keeps the slot corrupt.
        try (RegionContainer region = RegionContainer.open(file, 0, 0, NO_SYNC)) {
            assertThatThrownBy(() -> region.read(2, 0)).isInstanceOf(StrataFormatException.class);
        }
    }

    @Test
    void aDamagedRecordHeaderAfterForcedAppendsRefusesTheRegion(@TempDir Path dir) throws IOException {
        Path file = threeRecordsThenACrash(dir, SYNC);
        flipByte(file, HEADER + RECORD_HEADER + 100 + 7); // whose record it was can no longer be told
        byte[] before = Files.readAllBytes(file);

        for (boolean readOnly : new boolean[] {true, false}) {
            assertThatThrownBy(() -> (readOnly ? RegionContainer.openReadOnly(file, 0, 0)
                            : RegionContainer.open(file, 0, 0, SYNC)).close())
                    .isInstanceOf(StrataFormatException.class)
                    .hasMessageContaining("intact record")
                    .hasMessageContaining("strata-cli salvage");
        }
        assertThat(Files.readAllBytes(file)).isEqualTo(before);
    }

    @Test
    void aSessionThatIsToldToForceItsWritesSaysSoFromTheNextCheckpointOn(@TempDir Path dir) throws IOException {
        Path file = dir.resolve(RegionContainer.fileName(0, 0));
        try (RegionContainer region = RegionContainer.open(file, 0, 0, NO_SYNC)) {
            region.write(1, 0, randomChunk(1, 100), 1);
            region.forceWrites();
            region.write(2, 0, randomChunk(2, 100), 1);
            assertThat(flag(file)).as("the first record was not forced when it was appended").isFalse();
            region.flush();
            region.write(3, 0, randomChunk(3, 100), 1);
            assertThat(flag(file)).isTrue();
        }
    }

    @Test
    void theSameDamageAfterUnforcedAppendsIsSkippedAsBefore(@TempDir Path dir) throws IOException {
        Path file = threeRecordsThenACrash(dir, NO_SYNC);
        assertThat(flag(file)).isFalse();
        flipByte(file, HEADER + RECORD_HEADER + 100 + 7);

        try (RegionContainer region = RegionContainer.open(file, 0, 0, SYNC)) {
            assertThat(region.entry(2, 0)).isEmpty();
            assertThat(region.read(3, 0)).isEqualTo(randomChunk(3, 100));
            assertThat(region.recoveryWarning()).isPresent();
        }
    }

    @Test
    void theLastRecordOfTheFileStaysATornAppend(@TempDir Path dir) throws IOException {
        Path file = threeRecordsThenACrash(dir, SYNC);
        long last = HEADER + 2L * (RECORD_HEADER + 100);
        flipByte(file, last + RECORD_HEADER + 10); // an append that was in progress looks exactly like this

        try (RegionContainer region = RegionContainer.open(file, 0, 0, SYNC)) {
            assertThat(region.read(3, 0)).isNull();
            assertThat(region.read(2, 0)).isEqualTo(randomChunk(2, 100));
            assertThat(region.fileBytes()).isEqualTo(last);
        }
    }

    @Test
    void aForcedRecordInFrontOfATornAppendIsCorruptNotPartOfTheTail(@TempDir Path dir) throws IOException {
        // Only the last append can have been interrupted: the one before it had returned, so it was on the disk.
        long second = HEADER + RECORD_HEADER + 100;
        long third = second + RECORD_HEADER + 100;
        record Tail(String name, long cutAt, long flipAt) {}
        for (Tail tail : List.of(
                new Tail("torn", third + RECORD_HEADER + 50, -1),
                new Tail("unreadable header", third + 20, -1),
                new Tail("damaged body", third + RECORD_HEADER + 100, third + RECORD_HEADER + 5))) {
            Path sub = Files.createDirectories(dir.resolve(tail.name()));
            Path file = threeRecordsThenACrash(sub, SYNC);
            try (var ch = java.nio.channels.FileChannel.open(file, java.nio.file.StandardOpenOption.WRITE)) {
                ch.truncate(tail.cutAt());
            }
            if (tail.flipAt() > 0) {
                flipByte(file, tail.flipAt());
            }
            flipByte(file, second + RECORD_HEADER + 10);

            try (RegionContainer region = RegionContainer.open(file, 0, 0, SYNC)) {
                assertThat(region.read(1, 0)).as(tail.name()).isEqualTo(randomChunk(1, 100));
                assertThatThrownBy(() -> region.read(2, 0)).as(tail.name()).isInstanceOf(StrataFormatException.class);
                assertThat(region.read(3, 0)).as(tail.name()).isNull();
                assertThat(region.fileBytes()).as(tail.name()).isEqualTo(third);
            }
        }
    }

    @Test
    void aDamagedFileHeaderSaysNothingAboutTheAppends(@TempDir Path dir) throws IOException {
        Path file = threeRecordsThenACrash(dir, SYNC);
        flipByte(file, HEADER + RECORD_HEADER + 100 + 7);
        flipByte(file, 25); // the header's checksum fails: the flag cannot be trusted either

        try (RegionContainer region = RegionContainer.open(file, 0, 0, SYNC)) {
            assertThat(region.entry(2, 0)).isEmpty();
            assertThat(region.read(3, 0)).isEqualTo(randomChunk(3, 100));
            assertThat(region.recoveryWarning()).isPresent();
        }
    }

    @Test
    void withTheFlagDamageAfterAnUnusableCheckpointIsBitRotToo(@TempDir Path dir) throws IOException {
        Path file = dir.resolve(RegionContainer.fileName(0, 0));
        Path image = dir.resolve("image");
        long second;
        try (RegionContainer region = RegionContainer.open(file, 0, 0, SYNC)) {
            region.write(1, 0, randomChunk(1, 100), 1);
            region.flush();
            region.write(2, 0, randomChunk(2, 100), 1);
            second = region.entry(2, 0).orElseThrow().offset();
            region.write(3, 0, randomChunk(3, 100), 1);
            Files.copy(file, image);
        }
        RegionContainerCrashTest.breakCheckpoint(image);
        flipByte(image, second + RECORD_HEADER + 1);

        try (RegionContainer region = RegionContainer.openReadOnly(image, 0, 0)) {
            assertThat(region.read(1, 0)).isEqualTo(randomChunk(1, 100));
            assertThat(region.entry(2, 0).orElseThrow().corrupted()).isTrue();
            assertThat(region.read(3, 0)).isEqualTo(randomChunk(3, 100));
        }
    }

    // --- When it is set and cleared ----------------------------------------------------------------------------------

    @Test
    void aSessionWithoutSyncClearsTheFlagOnDiskBeforeItsFirstUnforcedAppend(@TempDir Path dir) throws IOException {
        Path file = threeRecordsThenACrash(dir, SYNC);
        long end = Files.size(file);
        FaultyFileSystem fs = new FaultyFileSystem();
        try (RegionContainer region = RegionContainer.open(file, 0, 0, NO_SYNC, fs)) {
            region.read(1, 0);
            assertThat(fs.events()).as("reading changes nothing").isEmpty();
            region.write(4, 0, randomChunk(4, 100), 2);
            region.write(5, 0, randomChunk(5, 100), 2);

            assertThat(fs.events()).containsExactly(
                    "write 0 " + HEADER, "force", // once per session
                    "write " + end + " " + RECORD_HEADER, "write " + (end + RECORD_HEADER) + " 100",
                    "write " + (end + RECORD_HEADER + 100) + " " + RECORD_HEADER,
                    "write " + (end + 2 * RECORD_HEADER + 100) + " 100");
            assertThat(flag(file)).isFalse();
        }
        assertThat(flag(file)).as("the checkpoint of a session without sync").isFalse();
    }

    @Test
    void clearingTheFlagKeepsTheCheckpointPointer(@TempDir Path dir) throws IOException {
        Path file = dir.resolve(RegionContainer.fileName(0, 0));
        try (RegionContainer region = RegionContainer.open(file, 0, 0, SYNC)) {
            region.write(1, 0, randomChunk(1, 100), 1);
        }
        long checkpoint = CheckpointTest.checkpointOffset(file);
        assertThat(checkpoint).isPositive();
        assertThat(flag(file)).isTrue();

        try (RegionContainer region = RegionContainer.open(file, 0, 0, NO_SYNC)) {
            region.write(2, 0, randomChunk(2, 100), 1);
            assertThat(flag(file)).isFalse();
            assertThat(CheckpointTest.checkpointOffset(file)).isEqualTo(checkpoint);
        }
    }

    @Test
    void aSyncSessionSetsTheFlagOnlyAtItsCheckpoint(@TempDir Path dir) throws IOException {
        Path file = threeRecordsThenACrash(dir, NO_SYNC); // these three may have holes
        try (RegionContainer region = RegionContainer.open(file, 0, 0, SYNC)) {
            region.write(4, 0, randomChunk(4, 100), 2);
            assertThat(flag(file)).as("the records before it were not forced").isFalse();
            region.flush();
            assertThat(flag(file)).isTrue();
            region.write(5, 0, randomChunk(5, 100), 2);
            assertThat(flag(file)).isTrue();
        }
    }

    @Test
    void theClearedFlagIsForcedBeforeAnUnforcedAppendThatFollowsACheckpoint(@TempDir Path dir) throws IOException {
        Path file = dir.resolve(RegionContainer.fileName(0, 0));
        Path image = dir.resolve("image");
        ContainerOptions every3 = new ContainerOptions(false, 3, 0.25, 262_144);
        try (RegionContainer region = RegionContainer.open(file, 0, 0, SYNC)) {
            for (int i = 1; i <= 3; i++) {
                region.write(i, 0, randomChunk(i, 100), 1);
            }
            Files.copy(file, image);
        }
        FaultyFileSystem fs = new FaultyFileSystem();
        try (RegionContainer region = RegionContainer.open(image, 0, 0, every3, fs)) {
            region.write(4, 0, randomChunk(4, 100), 2); // a checkpoint is due first
            List<String> events = fs.events();
            long record = region.entry(4, 0).orElseThrow().offset();
            int append = events.indexOf("write " + record + " " + RECORD_HEADER);
            int header = events.subList(0, append).lastIndexOf("write 0 " + HEADER);
            assertThat(events.subList(header, append)).containsExactly("write 0 " + HEADER, "force");
            assertThat(flag(image)).isFalse();
        }
    }

    @Test
    void anAppendFailsIfTheFlagCannotBeClearedAndTheNextOneTriesAgain(@TempDir Path dir) throws IOException {
        for (boolean failWrite : new boolean[] {true, false}) {
            Path sub = Files.createDirectories(dir.resolve("w" + failWrite));
            Path file = threeRecordsThenACrash(sub, SYNC);
            long end = Files.size(file);
            FaultyFileSystem fs = new FaultyFileSystem();
            try (RegionContainer region = RegionContainer.open(file, 0, 0, NO_SYNC, fs)) {
                if (failWrite) {
                    fs.failNextWriteAt(0, 11);
                } else {
                    fs.failForceAfter(0);
                }
                assertThatThrownBy(() -> region.write(1, 0, randomChunk(9, 100), 2)).isInstanceOf(IOException.class);
                assertThat(Files.size(file)).as("nothing was appended").isEqualTo(end);
                assertThat(region.read(1, 0)).isEqualTo(randomChunk(1, 100));

                fs.clearEvents();
                region.write(1, 0, randomChunk(9, 100), 2);
                assertThat(fs.events()).startsWith("write 0 " + HEADER, "force", "write " + end + " " + RECORD_HEADER);
                assertThat(region.read(1, 0)).isEqualTo(randomChunk(9, 100));
            }
        }
    }

    /**
     * The flag speaks of what was appended since the checkpoint that the header points to: a checkpoint whose header
     * cannot be written leaves the old one in force, and with it what is known of the records after that.
     */
    @Test
    void aCheckpointWhoseHeaderFailsSaysNothingAboutTheRecordsBeforeIt(@TempDir Path dir) throws IOException {
        for (boolean wholeRecord : new boolean[] {true, false}) {
            for (boolean failWrite : new boolean[] {true, false}) {
                String as = (wholeRecord ? "a lost record" : "a lost body") + ", the header's "
                        + (failWrite ? "write" : "force") + " fails";
                Path sub = Files.createDirectories(dir.resolve(wholeRecord + "-" + failWrite));
                Path file = sub.resolve("r.0.0.strata");
                try (RegionContainer region = RegionContainer.open(file, 0, 0, SYNC)) {
                    for (int i = 1; i <= 4; i++) {
                        region.write(i, 0, randomChunk(i, 100), 1);
                    }
                }
                // A session without sync and a power loss that leaves a hole in the first of its records.
                Path crashed = sub.resolve("crashed.strata");
                long hole;
                try (RegionContainer region = RegionContainer.open(file, 0, 0, NO_SYNC)) {
                    region.write(1, 0, randomChunk(11, 100), 2);
                    hole = region.entry(1, 0).orElseThrow().offset();
                    region.write(2, 0, randomChunk(12, 100), 2);
                    region.write(3, 0, randomChunk(13, 100), 2);
                    Files.copy(file, crashed);
                }
                byte[] bytes = Files.readAllBytes(crashed);
                Arrays.fill(bytes, (int) hole + (wholeRecord ? 0 : RECORD_HEADER), (int) hole + RECORD_HEADER + 100,
                        (byte) 0);
                Files.write(crashed, bytes);

                // The session after it forces its appends; its first checkpoint fails half-way.
                Path killed = sub.resolve("killed.strata");
                FaultyFileSystem fs = new FaultyFileSystem();
                try (RegionContainer region = RegionContainer.open(crashed, 0, 0, SYNC, fs)) {
                    assertThat(region.skippedDamage()).as(as).hasSize(1);
                    if (failWrite) {
                        fs.failNextWriteAt(0);
                    } else {
                        fs.failForceAfter(1);
                    }
                    assertThatThrownBy(region::flush).as(as).isInstanceOf(IOException.class);
                    region.write(5, 0, randomChunk(5, 100), 3);
                    assertThat(flag(crashed)).as(as).isFalse();
                    Files.copy(crashed, killed);
                }
                try (RegionContainer region = RegionContainer.open(killed, 0, 0, SYNC)) {
                    assertThat(region.read(1, 0)).as(as + ": the version before the lost one")
                            .isEqualTo(randomChunk(1, 100));
                    assertThat(region.read(2, 0)).as(as).isEqualTo(randomChunk(12, 100));
                    assertThat(region.read(5, 0)).as(as).isEqualTo(randomChunk(5, 100));
                }
            }
        }
    }

    /**
     * After a failed fsync the system may drop what it could not write and report success from the next one on: a
     * session in which that happened cannot say any more that its appends were forced.
     */
    @Test
    void aFailedForceEndsTheClaimUntilTheNextSession(@TempDir Path dir) throws IOException {
        Path file = dir.resolve(RegionContainer.fileName(0, 0));
        FaultyFileSystem fs = new FaultyFileSystem();
        try (RegionContainer region = RegionContainer.open(file, 0, 0, SYNC, fs)) {
            region.write(1, 0, randomChunk(1, 100), 1);
            assertThat(flag(file)).isTrue();
            fs.failForceAfter(0);
            assertThatThrownBy(() -> region.write(2, 0, randomChunk(2, 100), 1)).isInstanceOf(IOException.class);

            fs.clearEvents();
            region.write(2, 0, randomChunk(2, 100), 1);
            assertThat(fs.events()).as("the header goes first").startsWith("write 0 " + HEADER, "force");
            assertThat(flag(file)).isFalse();
            region.flush();
            assertThat(flag(file)).as("a new checkpoint does not bring it back").isFalse();
            region.write(1, 0, randomChunk(3, 100), 2);
            region.compact(i -> false);
            assertThat(flag(file)).as("nor does a compaction").isFalse();
        }
        try (RegionContainer region = RegionContainer.open(file, 0, 0, SYNC)) {
            region.write(3, 0, randomChunk(4, 100), 3);
            region.flush();
            assertThat(flag(file)).isTrue();
        }
    }

    @Test
    void aCompactedCopyCarriesTheFlagOfItsSession(@TempDir Path dir) throws IOException {
        for (ContainerOptions options : List.of(SYNC, NO_SYNC)) {
            Path file = dir.resolve("sync-" + options.sync() + ".strata");
            FaultyFileSystem fs = new FaultyFileSystem();
            try (RegionContainer region = RegionContainer.open(file, 0, 0, options, fs)) {
                region.write(1, 0, randomChunk(1, 100), 1);
                region.write(1, 0, randomChunk(2, 100), 2);
                region.compact(i -> false);
                assertThat(flag(file)).isEqualTo(options.sync());
                fs.clearEvents();
                region.write(2, 0, randomChunk(3, 100), 2);
                assertThat(fs.events()).as("the header needs no rewrite").noneMatch(e -> e.startsWith("write 0 "));
            }
        }
    }

    @Test
    void aFileCutShortWhileItsHeaderWasWrittenIsEmptyWithOrWithoutTheFlag(@TempDir Path dir) throws IOException {
        for (boolean forced : new boolean[] {true, false}) {
            byte[] header = RecordCodec.encodeFileHeader(0, 0, 0, RecordCodec.newNonce(), forced);
            for (int size = 0; size < HEADER; size++) {
                Path file = dir.resolve(forced + "-" + size + ".strata");
                Files.write(file, Arrays.copyOf(header, size));
                try (RegionContainer region = RegionContainer.open(file, 0, 0, NO_SYNC)) {
                    assertThat(region.presentIndexes()).as("%s, %d bytes", forced, size).isEmpty();
                }
            }
        }
    }

    // --- Power loss at every point of a history that mixes sessions with and without sync ----------------------------

    /** A version of a slot and the journal position at which its append returned. */
    private record Version(EncodedChunk chunk, int acknowledged) {}

    @Test
    @Tag("exhaustive")
    void noPowerLossLooksLikeBitRotOrLosesAForcedRecord(@TempDir Path dir) throws IOException {
        Path file = dir.resolve(RegionContainer.fileName(0, 0));
        Path image = dir.resolve("image.strata");
        FaultyFileSystem fs = new FaultyFileSystem();
        List<List<Version>> versions = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            versions.add(new ArrayList<>());
        }
        Random random = new Random(11);
        // Sessions: sync, no sync, no sync, sync, sync, no sync; checkpoints every three records and at each close.
        for (boolean sync : new boolean[] {true, false, false, true, true, false}) {
            ContainerOptions options = new ContainerOptions(sync, 3, 0.25, 262_144);
            try (RegionContainer region = RegionContainer.open(file, 0, 0, options, fs)) {
                for (int n = 0; n < 7; n++) {
                    int slot = random.nextInt(versions.size());
                    EncodedChunk chunk = randomChunk(random.nextInt(), 40 + random.nextInt(700));
                    region.write(slot, 0, chunk, n);
                    versions.get(slot).add(new Version(chunk, fs.journalSize()));
                }
            }
        }

        int images = 0;
        int holes = 0;
        for (int upTo = 1; upTo <= fs.journalSize(); upTo++) {
            int durable = fs.durable(upTo);
            for (int variant = 0; variant < 12; variant++) {
                long seed = random.nextLong();
                int kind = variant;
                java.util.function.IntPredicate lost = i -> switch (kind) {
                    case 0, 1, 2 -> false;
                    case 3 -> true;
                    default -> new Random(seed ^ i * 0x9E3779B97F4A7C15L).nextInt(100) < 45;
                };
                Files.write(image, fs.powerLossImage(upTo, lost, variant % 3 == 1 ? random.nextInt(64) : -1));
                images++;
                String at = "power loss after operation " + upTo + ", variant " + variant;
                try (RegionContainer region = RegionContainer.openReadOnly(image, 0, 0)) {
                    holes += region.skippedDamage().isEmpty() ? 0 : 1;
                    for (int slot = 0; slot < versions.size(); slot++) {
                        List<Version> all = versions.get(slot);
                        int newestDurable = -1;
                        for (int i = 0; i < all.size(); i++) {
                            newestDurable = all.get(i).acknowledged() <= durable + 1 ? i : newestDurable;
                        }
                        EncodedChunk read = region.read(slot, 0); // throws if the slot is taken for corrupt
                        int found = -1;
                        for (int i = 0; i < all.size(); i++) {
                            found = all.get(i).chunk().equals(read) ? i : found;
                        }
                        assertThat(read == null || found >= 0).as(at + ": slot " + slot + " holds a real version")
                                .isTrue();
                        assertThat(found).as(at + ": slot " + slot).isGreaterThanOrEqualTo(newestDurable);
                    }
                } catch (StrataFormatException e) {
                    throw new AssertionError(at + ": " + e.getMessage(), e);
                }
            }
        }
        assertThat(images).isGreaterThan(1000);
        assertThat(holes).as("the sweep did produce crash holes").isPositive();
    }
}
