package org.alex_melan.strata.format.container;

import static org.alex_melan.strata.format.container.RegionContainerCrashTest.flipByte;
import static org.alex_melan.strata.format.container.RegionContainerCrashTest.writeAndCrash;
import static org.alex_melan.strata.format.container.RegionContainerTest.randomChunk;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.TreeMap;
import org.alex_melan.strata.format.StrataFormatException;
import org.alex_melan.strata.format.codec.EncodedChunk;
import org.alex_melan.strata.format.container.RegionSalvage.Outcome;
import org.alex_melan.strata.format.container.RegionSalvage.Slot;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Ruling R23: what is intact in a region file that does not open is copied, and what is not is said. */
class RegionSalvageTest {

    private static final int HEADER = 64;
    private static final int RECORD = 32;

    /** A version of a slot: its content (null: deleted) and its time. */
    private record Version(EncodedChunk chunk, int timestamp) {}

    /** For the sweeps: nothing is lost here, and forcing thousands of files would take all the time. */
    private static final RegionContainer.ChannelFactory UNFORCED =
            (file, options) -> new ForwardingChannel(FileChannel.open(file, options)) {
                @Override
                public void force(boolean metaData) {}
            };

    /** Everything that was ever written to a region, per slot, oldest first. */
    private static final class History {
        final Map<Integer, List<Version>> slots = new TreeMap<>();

        void write(RegionContainer region, int slot, EncodedChunk chunk, int timestamp) throws IOException {
            if (chunk == null) {
                region.delete(slot & 31, slot >> 5, timestamp);
            } else {
                region.write(slot & 31, slot >> 5, chunk, timestamp);
            }
            slots.computeIfAbsent(slot, s -> new ArrayList<>()).add(new Version(chunk, timestamp));
        }

        Version newest(int slot) {
            List<Version> versions = slots.get(slot);
            return versions == null ? null : versions.get(versions.size() - 1);
        }
    }

    private static Map<Integer, Version> contents(Path file) throws IOException {
        Map<Integer, Version> contents = new TreeMap<>();
        try (RegionContainer region = RegionContainer.openReadOnly(file, 0, 0)) {
            assertThat(region.recoveryWarning()).isEmpty();
            for (int i = 0; i < 1024; i++) {
                Optional<ChunkEntry> entry = region.entry(i & 31, i >> 5);
                if (entry.isPresent()) {
                    contents.put(i, new Version(region.read(i & 31, i >> 5), entry.get().timestamp()));
                }
            }
        }
        return contents;
    }

    private static Map<Integer, Outcome> outcomes(RegionSalvage salvage) {
        Map<Integer, Outcome> outcomes = new TreeMap<>();
        salvage.slots().forEach(s -> outcomes.put(s.index(), s.outcome()));
        return outcomes;
    }

    /** Slots 0..3, then a newer version of slot 1, then a crash: records 0..4, and where each begins. */
    private static long[] fiveRecords(Path file, History history, boolean checkpoint) throws IOException {
        long[] offsets = new long[5];
        writeAndCrash(file, region -> {
            for (int i = 0; i < 5; i++) {
                offsets[i] = Math.max(region.fileBytes(), HEADER);
                history.write(region, i == 4 ? 1 : i, randomChunk(i + 1, 100 + i), 1000 + i);
            }
            if (checkpoint) {
                region.flush();
            }
        });
        return offsets;
    }

    // --- What is found -----------------------------------------------------------------------------------------------

    @Test
    void anIntactFileIsComplete(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("r.0.0.strata");
        History history = new History();
        fiveRecords(file, history, false);

        RegionSalvage salvage = RegionSalvage.examine(file, 0, 0);

        assertThat(salvage.complete()).isTrue();
        assertThat(salvage.notes()).isEmpty();
        assertThat(outcomes(salvage)).isEqualTo(Map.of(0, Outcome.INTACT, 1, Outcome.INTACT, 2, Outcome.INTACT,
                3, Outcome.INTACT));
    }

    @Test
    void aFileThatDoesNotOpenGivesEveryIntactRecord(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("r.0.0.strata");
        Path copy = dir.resolve("copy.strata");
        History history = new History();
        long[] at = fiveRecords(file, history, true);
        flipByte(file, Files.size(file) - 5); // the checkpoint's body: the records have to be scanned
        flipByte(file, at[2] + 7); // the header of the record of slot 2
        assertThatThrownBy(() -> RegionContainer.openReadOnly(file, 0, 0)).hasMessageContaining("salvage");
        byte[] damaged = Files.readAllBytes(file);

        RegionSalvage salvage = RegionSalvage.examine(file, 0, 0);

        assertThat(salvage.complete()).isFalse();
        assertThat(outcomes(salvage)).isEqualTo(Map.of(0, Outcome.INTACT, 1, Outcome.INTACT, 3, Outcome.INTACT));
        assertThat(salvage.unidentified()).as("nothing tells whose record it was")
                .containsExactly(new RegionSalvage.Unidentified(at[2], at[3] - at[2]));
        salvage.writeTo(copy);
        history.slots.remove(2);
        assertThat(contents(copy)).isEqualTo(Map.of(0, history.newest(0), 1, history.newest(1), 3, history.newest(3)));
        assertThat(file).hasBinaryContent(damaged);
    }

    @Test
    void aDamagedBodyRollsItsSlotBackToTheVersionBefore(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("r.0.0.strata");
        Path copy = dir.resolve("copy.strata");
        History history = new History();
        long[] at = fiveRecords(file, history, false);
        flipByte(file, at[4] + RECORD + 3); // the newer version of slot 1
        flipByte(file, at[0] + RECORD + 3); // the only version of slot 0

        RegionSalvage salvage = RegionSalvage.examine(file, 0, 0);

        assertThat(outcomes(salvage)).isEqualTo(Map.of(0, Outcome.LOST, 1, Outcome.ROLLED_BACK, 2, Outcome.INTACT,
                3, Outcome.INTACT));
        Slot rolledBack = salvage.slots().get(1);
        assertThat(rolledBack.damage()).contains("offset " + at[4]);
        assertThat(rolledBack.kept().timestamp()).isEqualTo(1001);
        assertThat(salvage.slots().get(0).kept()).isNull();
        salvage.writeTo(copy);
        assertThat(contents(copy)).containsOnlyKeys(1, 2, 3)
                .containsEntry(1, history.slots.get(1).get(0));
    }

    /** The checkpoint after it lists the record: whose it is, and even that its body is intact. */
    @Test
    void aRecordWhoseHeaderIsDamagedIsRescuedThroughTheNextCheckpoint(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("r.0.0.strata");
        Path copy = dir.resolve("copy.strata");
        History history = new History();
        long[] at = new long[2];
        writeAndCrash(file, region -> {
            at[0] = HEADER;
            history.write(region, 7, randomChunk(1, 300), 1);
            at[1] = region.fileBytes();
            history.write(region, 8, randomChunk(2, 300), 2);
            history.write(region, 9, randomChunk(3, 300), 3);
            region.flush();
            history.write(region, 9, randomChunk(4, 300), 4);
        });
        flipByte(file, at[0] + 9); // the header alone
        flipByte(file, at[1] + 9); // the header and the body
        flipByte(file, at[1] + RECORD + 9);

        RegionSalvage salvage = RegionSalvage.examine(file, 0, 0);

        assertThat(outcomes(salvage)).isEqualTo(Map.of(7, Outcome.INTACT, 8, Outcome.LOST, 9, Outcome.INTACT));
        assertThat(salvage.unidentified()).isEmpty();
        salvage.writeTo(copy);
        assertThat(contents(copy)).isEqualTo(Map.of(7, history.newest(7), 9, history.newest(9)));
    }

    /** The only older record says that there was no chunk: that is not a version to be content with. */
    @Test
    void aSlotWhoseOlderRecordIsATombstoneIsLostButStaysDeleted(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("r.0.0.strata");
        Path copy = dir.resolve("copy.strata");
        long[] at = new long[1];
        writeAndCrash(file, region -> {
            region.delete(3, 0, 1);
            at[0] = region.fileBytes();
            region.write(3, 0, randomChunk(1, 50), 2);
            region.write(4, 0, randomChunk(2, 50), 3);
        });
        flipByte(file, at[0] + RECORD);

        RegionSalvage salvage = RegionSalvage.examine(file, 0, 0);

        assertThat(outcomes(salvage)).isEqualTo(Map.of(3, Outcome.LOST, 4, Outcome.INTACT));
        assertThat(salvage.slots().get(0).kept().tombstone()).isTrue();
        salvage.writeTo(copy);
        assertThat(contents(copy)).containsEntry(3, new Version(null, 1)); // still hides what an .mca may hold
    }

    @Test
    void aFileWithoutAnIntactHeaderIsReadWithTheNonceOfItsRecords(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("r.0.0.strata");
        Path copy = dir.resolve("copy.strata");
        History history = new History();
        long[] at = fiveRecords(file, history, false);
        byte[] bytes = Files.readAllBytes(file);
        Arrays.fill(bytes, 0, HEADER + 40, (byte) 0); // the file header and the first record's
        Files.write(file, bytes);

        RegionSalvage salvage = RegionSalvage.examine(file, 0, 0);

        assertThat(salvage.notes()).hasSize(2).first().asString().contains("header is damaged");
        assertThat(outcomes(salvage)).containsOnlyKeys(1, 2, 3);
        assertThat(salvage.unidentified()).containsExactly(new RegionSalvage.Unidentified(HEADER, at[1] - HEADER));
        salvage.writeTo(copy);
        assertThat(contents(copy)).containsOnlyKeys(1, 2, 3);
    }

    /** Old disk blocks may hold intact records of another file: the ones that make up most of the file are its own. */
    @Test
    void recordsOfAnotherFileAreLeftOutAndCounted(@TempDir Path dir) throws IOException {
        Path other = dir.resolve("other.strata");
        writeAndCrash(other, region -> region.write(9, 9, randomChunk(99, 60), 5));
        byte[] foreign = Arrays.copyOfRange(Files.readAllBytes(other), HEADER, HEADER + RECORD + 60);
        Path file = dir.resolve("r.0.0.strata");
        writeAndCrash(file, region -> {
            region.write(1, 0, randomChunk(1, 200), 1);
            for (int i = 2; i < 6; i++) {
                region.write(i, 0, randomChunk(i, 200), i);
            }
        });
        byte[] bytes = Files.readAllBytes(file);
        Arrays.fill(bytes, 0, HEADER + RECORD + 200, (byte) 0);
        System.arraycopy(foreign, 0, bytes, HEADER + 8, foreign.length);
        Files.write(file, bytes);
        assertThatThrownBy(() -> RegionContainer.openReadOnly(file, 0, 0)).as("ambiguous")
                .hasMessageContaining("salvage");

        RegionSalvage salvage = RegionSalvage.examine(file, 0, 0);

        assertThat(outcomes(salvage)).containsOnlyKeys(2, 3, 4, 5);
        assertThat(String.join("\n", salvage.notes())).contains("only likely").contains("1 intact record(s) belong to"
                + " other files");
    }

    // --- What is refused ---------------------------------------------------------------------------------------------

    @Test
    void aFileOfAnotherKindOrPlaceIsNotSalvaged(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("r.0.0.strata");
        fiveRecords(file, new History(), false);
        assertThatThrownBy(() -> RegionSalvage.examine(file, 1, 0)).isInstanceOf(StrataFormatException.class)
                .hasMessageContaining("belongs to region (0, 0)");

        Path empty = Files.write(dir.resolve("r.1.0.strata"), new byte[HEADER]);
        assertThatThrownBy(() -> RegionSalvage.examine(empty, 1, 0)).isInstanceOf(StrataFormatException.class)
                .hasMessageContaining("no record");
        byte[] noise = new byte[5000];
        new Random(1).nextBytes(noise);
        Path foreign = Files.write(dir.resolve("r.2.0.strata"), noise);
        assertThatThrownBy(() -> RegionSalvage.examine(foreign, 2, 0)).isInstanceOf(StrataFormatException.class)
                .hasMessageContaining("no intact record");
    }

    /** The record is intact, and this build cannot say so: copying the rest would throw it away. */
    /** What is missing leaves nothing behind that could name it, so at least that something is missing is said. */
    @Test
    void aFileThatEndsBeforeItsCheckpointIsNeverComplete(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("r.0.0.strata");
        long[] at = fiveRecords(file, new History(), true);
        byte[] whole = Files.readAllBytes(file);
        long checkpoint = CheckpointTest.checkpointOffset(file);

        for (long end : new long[] {at[3], checkpoint}) {
            Files.write(file, Arrays.copyOf(whole, (int) end));
            RegionSalvage salvage = RegionSalvage.examine(file, 0, 0);
            assertThat(salvage.complete()).as("cut at %d", end).isFalse();
            assertThat(salvage.cutShort().orElseThrow()).contains("ends at offset " + end, "offset " + checkpoint);
            assertThat(outcomes(salvage).values()).containsOnly(Outcome.INTACT);
            assertThat(salvage.unidentified()).isEmpty();
        }

        Files.write(file, Arrays.copyOf(whole, HEADER));
        assertThatThrownBy(() -> RegionSalvage.examine(file, 0, 0)).isInstanceOf(StrataFormatException.class)
                .hasMessageContaining("holds no record").hasMessageContaining("offset " + checkpoint);

        byte[] zeroed = whole.clone();
        Arrays.fill(zeroed, (int) at[3], zeroed.length, (byte) 0);
        Files.write(file, zeroed);
        RegionSalvage salvage = RegionSalvage.examine(file, 0, 0);
        assertThat(salvage.complete()).isFalse();
        assertThat(salvage.cutShort()).isEmpty();
        assertThat(salvage.unidentified()).containsExactly(new RegionSalvage.Unidentified(at[3], whole.length - at[3]));
        assertThat(salvage.notes()).singleElement().asString().contains("checkpoint at offset " + checkpoint);
    }

    @Test
    void aRecordOfANewerCodecStopsTheSalvage(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("r.0.0.strata");
        long[] at = fiveRecords(file, new History(), false);
        byte[] bytes = Files.readAllBytes(file);
        long nonce = RecordCodec.fileNonce(Arrays.copyOf(bytes, HEADER));
        byte[] body = Arrays.copyOfRange(bytes, (int) at[2] + RECORD, (int) at[3]);
        byte[] header = RecordCodec.encodeRecordHeader(nonce, RecordCodec.RecordType.CHUNK, 200, 2, 0, 5, 9, body);
        System.arraycopy(header, 0, bytes, (int) at[2], RECORD);
        Files.write(file, bytes);

        assertThatThrownBy(() -> RegionSalvage.examine(file, 0, 0)).isInstanceOf(StrataFormatException.class)
                .hasMessageContaining("version of Strata that wrote it");
    }

    // --- Writing the copy --------------------------------------------------------------------------------------------

    @Test
    void aCopyThatCannotBeWrittenOrForcedLeavesNothingBehind(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("r.0.0.strata");
        long[] at = fiveRecords(file, new History(), false);
        flipByte(file, at[2] + 7);
        byte[] damaged = Files.readAllBytes(file);
        Path copy = dir.resolve("copy.strata");
        FaultyFileSystem fs = new FaultyFileSystem();
        RegionSalvage salvage = RegionSalvage.examine(file, 0, 0, fs);
        fs.clearEvents();
        salvage.writeTo(copy);
        long forces = fs.events().stream().filter("force"::equals).count();
        assertThat(fs.events()).as("the last write is forced").endsWith("force");
        long bytes = Files.size(copy);
        Files.delete(copy);

        for (int force = 0; force < forces; force++) {
            fs.failForceAfter(force);
            assertThatThrownBy(() -> salvage.writeTo(copy)).isInstanceOf(IOException.class);
            assertThat(copy).doesNotExist();
        }
        for (long written = 0; written < bytes; written += 13) {
            fs.failNextWriteAfter(written);
            assertThatThrownBy(() -> salvage.writeTo(copy)).isInstanceOf(IOException.class);
            assertThat(copy).doesNotExist();
        }
        for (int open = 0; open < 3; open++) {
            fs.failOpenAfter(open);
            assertThatThrownBy(() -> salvage.writeTo(copy)).isInstanceOf(IOException.class);
            assertThat(copy).doesNotExist();
        }
        assertThat(file).hasBinaryContent(damaged);
        salvage.writeTo(copy);
        assertThatThrownBy(() -> salvage.writeTo(copy)).hasMessageContaining("exists already");
        assertThat(copy).as("the one that was there").exists();
    }

    @Test
    void aSourceThatChangedSinceItWasExaminedIsNoticed(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("r.0.0.strata");
        long[] at = fiveRecords(file, new History(), false);
        RegionSalvage salvage = RegionSalvage.examine(file, 0, 0);
        flipByte(file, at[3] + RECORD);
        Path copy = dir.resolve("copy.strata");

        assertThatThrownBy(() -> salvage.writeTo(copy)).hasMessageContaining("reads differently");
        assertThat(copy).doesNotExist();
    }

    // --- No silent loss ----------------------------------------------------------------------------------------------

    /**
     * What salvage says about a damaged image of a file with this history: nothing it keeps was never written, and a
     * slot that does not come out as its newest version is reported, or damage of unknown ownership is.
     */
    private static void assertNothingIsLostSilently(Path dir, byte[] image, History history, String what)
            throws IOException {
        Path file = Files.write(dir.resolve("image.strata"), image);
        RegionSalvage salvage;
        try {
            salvage = RegionSalvage.examine(file, 0, 0, UNFORCED);
        } catch (StrataFormatException e) {
            return; // refused: nothing is changed
        }
        if (salvage.slots().stream().allMatch(s -> s.kept() == null)) {
            return;
        }
        Path copy = dir.resolve("copy.strata");
        salvage.writeTo(copy);
        Map<Integer, Version> contents = contents(copy);
        Files.delete(copy);
        Map<Integer, Outcome> outcomes = outcomes(salvage);
        contents.forEach((slot, version) ->
                assertThat(history.slots.get(slot)).as("%s: slot %d", what, slot).contains(version));
        for (int slot : history.slots.keySet()) {
            Outcome outcome = outcomes.get(slot);
            if (!history.newest(slot).equals(contents.get(slot))) {
                assertThat(outcome != null && outcome != Outcome.INTACT || !salvage.unidentified().isEmpty())
                        .as("%s: slot %d is not its newest version (%s)", what, slot, outcome).isTrue();
                assertThat(salvage.complete()).as(what).isFalse();
            } else if (outcome != null) {
                assertThat(outcome).as("%s: slot %d", what, slot).isEqualTo(Outcome.INTACT);
            }
        }
    }

    /** Random writes, deletions and checkpoints of a few slots. */
    private static byte[] randomRegion(Path dir, Random random, History history, int records) throws IOException {
        Path file = dir.resolve("history.strata");
        Files.deleteIfExists(file);
        writeAndCrash(file, region -> {
            for (int i = 0; i < records; i++) {
                int slot = random.nextInt(6);
                history.write(region, slot, random.nextInt(5) == 0 ? null
                        : randomChunk(random.nextInt(1 << 20), random.nextInt(60)), 100 + i);
                if (random.nextInt(6) == 0) {
                    region.flush();
                }
            }
        });
        return Files.readAllBytes(file);
    }

    private static void flips(Path dir, int seeds, int step) throws IOException {
        for (int seed = 0; seed < seeds; seed++) {
            Random random = new Random(seed);
            History history = new History();
            byte[] image = randomRegion(dir, random, history, 12);
            for (int at = random.nextInt(step); at < image.length; at += 1 + random.nextInt(2 * step - 1)) {
                byte[] damaged = image.clone();
                damaged[at] ^= (byte) (1 + random.nextInt(255));
                assertNothingIsLostSilently(dir, damaged, history, "seed " + seed + ", byte " + at);
            }
        }
    }

    /** Several holes of zeros, of noise or of another part of the same file, and sometimes a cut-off end. */
    private static void holes(Path dir, int seeds, int images) throws IOException {
        for (int seed = 0; seed < seeds; seed++) {
            Random random = new Random(1000 + seed);
            History history = new History();
            byte[] image = randomRegion(dir, random, history, 20);
            for (int n = 0; n < images; n++) {
                byte[] damaged = image.clone();
                for (int hole = random.nextInt(4); hole >= 0; hole--) {
                    int from = random.nextInt(damaged.length);
                    int length = Math.min(1 + random.nextInt(200), damaged.length - from);
                    byte[] content = new byte[length];
                    if (random.nextBoolean()) {
                        random.nextBytes(content);
                    }
                    System.arraycopy(content, 0, damaged, from, length);
                }
                if (random.nextInt(4) == 0) {
                    damaged = Arrays.copyOf(damaged, random.nextInt(damaged.length));
                }
                // what is cut off or overwritten at the very end leaves no trace, as after a crash
                assertNothingIsLostSilentlyExceptAtTheEnd(dir, damaged, history, "seed " + seed + ", image " + n);
            }
        }
    }

    private static void assertNothingIsLostSilentlyExceptAtTheEnd(Path dir, byte[] image, History history, String what)
            throws IOException {
        History upToEnd = new History();
        // A file that ends early is the file of an earlier moment: only what was written before counts.
        long pos = HEADER;
        byte[] whole = Files.readAllBytes(dir.resolve("history.strata"));
        long nonce = RecordCodec.fileNonce(Arrays.copyOf(whole, HEADER));
        Map<Integer, Integer> seen = new TreeMap<>();
        while (pos + RECORD <= image.length) {
            RecordCodec.RecordHeader h = RecordCodec.decodeRecordHeader(
                    Arrays.copyOfRange(whole, (int) pos, (int) pos + RECORD), nonce);
            if (h.type() != RecordCodec.RecordType.CHECKPOINT) {
                int nth = seen.merge(h.index(), 1, Integer::sum) - 1;
                upToEnd.slots.computeIfAbsent(h.index(), s -> new ArrayList<>())
                        .add(history.slots.get(h.index()).get(nth));
            }
            pos += h.recordBytes();
        }
        assertNothingIsLostSilently(dir, image, upToEnd, what);
    }

    @Test
    void noDamagedByteLosesAChunkSilently(@TempDir Path dir) throws IOException {
        flips(dir, 6, 6);
    }

    @Test
    void noHoleLosesAChunkSilently(@TempDir Path dir) throws IOException {
        holes(dir, 10, 40);
    }

    @Test
    @Tag("exhaustive")
    void noDamagedByteLosesAChunkSilentlyExhaustive(@TempDir Path dir) throws IOException {
        flips(dir, 25, 1);
    }

    @Test
    @Tag("exhaustive")
    void noHoleLosesAChunkSilentlyExhaustive(@TempDir Path dir) throws IOException {
        holes(dir, 80, 200);
    }
}
