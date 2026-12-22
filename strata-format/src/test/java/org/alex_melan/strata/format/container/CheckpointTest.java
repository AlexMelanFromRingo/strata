package org.alex_melan.strata.format.container;

import static org.alex_melan.strata.format.container.RegionContainerCrashTest.flipByte;
import static org.alex_melan.strata.format.container.RegionContainerTest.patchHeader;
import static org.alex_melan.strata.format.container.RegionContainerTest.randomChunk;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import org.alex_melan.strata.format.StrataFormatException;
import org.alex_melan.strata.format.codec.EncodedChunk;
import org.alex_melan.strata.format.container.RecordCodec.FileHeader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CheckpointTest {

    private static final ContainerOptions OPTS = ContainerOptions.DEFAULT;
    private static final int HEADER = 64;
    private static final int RECORD_HEADER = 32;

    @Test
    @org.junit.jupiter.api.Tag("exhaustive")
    void reopenUsesCheckpointWithoutFullScan(@TempDir Path dir) throws IOException {
        Path file = dir.resolve(RegionContainer.fileName(0, 0));
        EncodedChunk[] chunks = new EncodedChunk[300];
        try (RegionContainer region = RegionContainer.open(file, 0, 0, OPTS)) { // checkpointEvery = 256
            for (int i = 0; i < chunks.length; i++) {
                chunks[i] = randomChunk(i, 1000 + i);
                region.write(i % 32, i / 32, chunks[i], i);
            }
        }
        assertThat(Files.size(file)).isGreaterThan(300 * 1024);

        FaultyFileSystem fs = new FaultyFileSystem();
        try (RegionContainer region = RegionContainer.open(file, 0, 0, OPTS, fs)) {
            assertThat(fs.bytesRead()).isLessThan(64 * 1024);
            for (int i = 0; i < chunks.length; i++) {
                assertThat(region.read(i % 32, i / 32)).as("chunk %d", i).isEqualTo(chunks[i]);
            }
            assertThat(region.presentIndexes().count()).isEqualTo(300);
        }
    }

    @Test
    void recordsAfterCheckpointAreReplayed(@TempDir Path dir) throws IOException {
        Path file = dir.resolve(RegionContainer.fileName(0, 0));
        Path crash = dir.resolve("crash.strata");
        EncodedChunk[] chunks = new EncodedChunk[15];
        try (RegionContainer region = RegionContainer.open(file, 0, 0, OPTS)) {
            for (int i = 0; i < 10; i++) {
                chunks[i] = randomChunk(i, 8 * 1024);
                region.write(i, 0, chunks[i], 1);
            }
            region.flush();
            for (int i = 10; i < 15; i++) {
                chunks[i] = randomChunk(i, 8 * 1024);
                region.write(i, 0, chunks[i], 2);
            }
            Files.copy(file, crash); // the process dies here: no close(), no checkpoint for the last five
        }

        FaultyFileSystem fs = new FaultyFileSystem();
        try (RegionContainer region = RegionContainer.open(crash, 0, 0, OPTS, fs)) {
            assertThat(fs.bytesRead()).as("only the records after the checkpoint are scanned").isLessThan(64 * 1024);
            for (int i = 0; i < chunks.length; i++) {
                assertThat(region.read(i, 0)).as("chunk %d", i).isEqualTo(chunks[i]);
            }
            assertThat(region.fileBytes()).isEqualTo(Files.size(crash));
        }
    }

    @Test
    void tornHeaderFallsBackToFullScan(@TempDir Path dir) throws IOException {
        Path file = dir.resolve(RegionContainer.fileName(2, -3));
        EncodedChunk a = randomChunk(1, 300);
        EncodedChunk b1 = randomChunk(2, 400);
        EncodedChunk b2 = randomChunk(3, 500);
        try (RegionContainer region = RegionContainer.open(file, 2, -3, OPTS)) {
            region.write(1, 0, a, 1);
            region.write(2, 0, b1, 2);
            region.write(3, 0, randomChunk(4, 100), 3);
            region.flush();
            region.write(2, 0, b2, 4);
            region.delete(3, 0, 5);
        }
        flipByte(file, 25); // inside checkpointOffset: the header checksum fails

        try (RegionContainer region = RegionContainer.open(file, 2, -3, OPTS)) {
            assertThat(region.read(1, 0)).isEqualTo(a);
            assertThat(region.read(2, 0)).isEqualTo(b2);
            assertThat(region.read(3, 0)).isNull();
            assertThat(region.entry(3, 0).orElseThrow().tombstone()).isTrue();
            assertThat(region.presentIndexes()).containsExactly(1, 2);
            region.flush(); // rewrites a fresh header with open()'s coordinates
        }
        FileHeader header = RecordCodec.decodeFileHeader(Arrays.copyOf(Files.readAllBytes(file), HEADER));
        assertThat(header).isNotNull();
        assertThat(header.regionX()).isEqualTo(2);
        assertThat(header.regionZ()).isEqualTo(-3);
        assertThat(header.checkpointOffset()).isPositive();
        try (RegionContainer region = RegionContainer.open(file, 2, -3, OPTS)) {
            assertThat(region.read(1, 0)).isEqualTo(a);
            assertThat(region.read(2, 0)).isEqualTo(b2);
            assertThat(region.read(3, 0)).isNull();
        }
    }

    // --- Rules beyond the brief's list ---

    @Test
    void versionFieldRottedWithBadChecksumFallsBackToFullScan(@TempDir Path dir) throws IOException {
        Path file = dir.resolve(RegionContainer.fileName(0, 0));
        EncodedChunk a = randomChunk(1, 300);
        try (RegionContainer region = RegionContainer.open(file, 0, 0, OPTS)) {
            region.write(0, 0, a, 1);
        }
        RegionContainerCrashTest.setByte(file, 9, 2); // version 1 -> 2, checksum not updated

        try (RegionContainer region = RegionContainer.open(file, 0, 0, OPTS)) {
            assertThat(region.read(0, 0)).isEqualTo(a);
        }
    }

    @Test
    void damagedHeaderWithoutAnyIntactRecordIsRefused(@TempDir Path dir) throws IOException {
        Path file = dir.resolve(RegionContainer.fileName(0, 0));
        byte[] header = RecordCodec.encodeFileHeader(0, 0, 0, RecordCodec.newNonce(), false);
        header[40] ^= 0x55;
        byte[] junk = new byte[500];
        new Random(5).nextBytes(junk);
        byte[] content = new byte[header.length + junk.length];
        System.arraycopy(header, 0, content, 0, header.length);
        System.arraycopy(junk, 0, content, header.length, junk.length);
        Files.write(file, content);

        assertThatThrownBy(() -> RegionContainer.open(file, 0, 0, OPTS))
                .isInstanceOf(StrataFormatException.class)
                .hasMessageContaining("corrupt header");
        assertThat(Files.readAllBytes(file)).isEqualTo(content);

        Path foreign = dir.resolve("foreign.strata");
        byte[] random = new byte[4096];
        new Random(6).nextBytes(random);
        Files.write(foreign, random);
        assertThatThrownBy(() -> RegionContainer.open(foreign, 0, 0, OPTS))
                .isInstanceOf(StrataFormatException.class);
        assertThat(Files.readAllBytes(foreign)).isEqualTo(random);
    }

    @Test
    void damagedHeaderOfAHeaderOnlyFileIsAnEmptyRegion(@TempDir Path dir) throws IOException {
        Path file = dir.resolve(RegionContainer.fileName(4, 5));
        byte[] header = RecordCodec.encodeFileHeader(4, 5, 0, RecordCodec.newNonce(), false);
        header[30] ^= 0x01;
        Files.write(file, header);
        EncodedChunk a = randomChunk(1, 100);

        try (RegionContainer region = RegionContainer.open(file, 4, 5, OPTS)) {
            assertThat(region.presentIndexes()).isEmpty();
            assertThat(region.fileBytes()).isZero();
            region.write(0, 0, a, 1);
        }
        assertThat(RecordCodec.decodeFileHeader(Arrays.copyOf(Files.readAllBytes(file), HEADER))).isNotNull();
        try (RegionContainer region = RegionContainer.open(file, 4, 5, OPTS)) {
            assertThat(region.read(0, 0)).isEqualTo(a);
            assertThat(region.entry(0, 0).orElseThrow().offset()).isEqualTo(HEADER);
        }
    }

    @Test
    void damagedHeaderIsRewrittenByTheNextWrite(@TempDir Path dir) throws IOException {
        Path file = dir.resolve(RegionContainer.fileName(7, 8));
        Path crash = dir.resolve("crash.strata");
        EncodedChunk a = randomChunk(1, 100);
        EncodedChunk b = randomChunk(2, 100);
        try (RegionContainer region = RegionContainer.open(file, 7, 8, OPTS)) {
            region.write(0, 0, a, 1);
        }
        flipByte(file, 50);

        try (RegionContainer region = RegionContainer.open(file, 7, 8, OPTS)) {
            region.write(1, 0, b, 2);
            Files.copy(file, crash); // a crash right after the write: no flush, no close
        }
        FileHeader header = RecordCodec.decodeFileHeader(Arrays.copyOf(Files.readAllBytes(crash), HEADER));
        assertThat(header).isNotNull();
        assertThat(header.regionX()).isEqualTo(7);
        assertThat(header.regionZ()).isEqualTo(8);
        try (RegionContainer region = RegionContainer.open(crash, 7, 8, OPTS)) {
            assertThat(region.read(0, 0)).isEqualTo(a);
            assertThat(region.read(1, 0)).isEqualTo(b);
        }
    }

    @Test
    void checkpointRoundTripsTombstonesAndCorruptedSlots(@TempDir Path dir) throws IOException {
        Path file = dir.resolve(RegionContainer.fileName(0, 0));
        EncodedChunk a = randomChunk(1, 150);
        EncodedChunk b = randomChunk(2, 170);
        EncodedChunk big = randomChunk(3, 128 * 1024);
        try (RegionContainer region = RegionContainer.open(file, 0, 0, OPTS)) {
            region.write(1, 0, a, 11);
            region.write(2, 0, b, 12);
            region.write(3, 0, big, 13);
            region.write(4, 0, randomChunk(4, 60), 14);
            region.delete(4, 0, 15);
        }
        // The checkpoint becomes unreadable, so the next open scans everything before it; damage there is bit rot.
        RegionContainerCrashTest.breakCheckpoint(file);
        flipByte(file, HEADER + RECORD_HEADER + 20); // A's body; intact records follow, so A is corrupt

        List<Optional<ChunkEntry>> scanned;
        try (RegionContainer region = RegionContainer.open(file, 0, 0, OPTS)) {
            assertThat(region.entry(1, 0).orElseThrow().corrupted()).isTrue();
            region.write(5, 0, randomChunk(5, 80), 16);
            scanned = entries(region);
        } // close() writes a checkpoint holding all four states

        FaultyFileSystem fs = new FaultyFileSystem();
        try (RegionContainer region = RegionContainer.open(file, 0, 0, OPTS, fs)) {
            assertThat(fs.bytesRead()).as("opened from the checkpoint, not by scanning").isLessThan(64 * 1024);
            assertThat(entries(region)).isEqualTo(scanned);
            assertThat(region.entry(1, 0).orElseThrow().corrupted()).isTrue();
            assertThatThrownBy(() -> region.read(1, 0))
                    .isInstanceOf(StrataFormatException.class)
                    .hasMessageContaining("corrupt");
            ChunkEntry tombstone = region.entry(4, 0).orElseThrow();
            assertThat(tombstone.tombstone()).isTrue();
            assertThat(tombstone.timestamp()).isEqualTo(15);
            assertThat(region.read(4, 0)).isNull();
            assertThat(region.read(2, 0)).isEqualTo(b);
            assertThat(region.read(3, 0)).isEqualTo(big);
            assertThat(region.presentIndexes()).containsExactly(1, 2, 3, 5);
            assertThat(region.entry(0, 0)).isEmpty();
        }
    }

    @Test
    void automaticCheckpointEveryNRecords(@TempDir Path dir) throws IOException {
        Path file = dir.resolve(RegionContainer.fileName(0, 0));
        Path crash = dir.resolve("crash.strata");
        ContainerOptions every4 = new ContainerOptions(true, 4, 0.25, 262_144);
        EncodedChunk[] chunks = new EncodedChunk[9];
        long eighth;
        long ninth;
        try (RegionContainer region = RegionContainer.open(file, 0, 0, every4)) {
            for (int i = 0; i < chunks.length; i++) {
                chunks[i] = randomChunk(i, 200);
                region.write(i, 0, chunks[i], i);
            }
            eighth = region.entry(7, 0).orElseThrow().offset();
            ninth = region.entry(8, 0).orElseThrow().offset();
            Files.copy(file, crash);
        }
        FileHeader header = RecordCodec.decodeFileHeader(Arrays.copyOf(Files.readAllBytes(crash), HEADER));
        assertThat(header).isNotNull();
        assertThat(header.checkpointOffset()).as("a checkpoint after the 8th record").isBetween(eighth + 1, ninth - 1);

        try (RegionContainer region = RegionContainer.open(crash, 0, 0, every4)) {
            for (int i = 0; i < chunks.length; i++) {
                assertThat(region.read(i, 0)).as("chunk %d", i).isEqualTo(chunks[i]);
            }
        }
    }

    @Test
    void replayedRecordsOverrideTheCheckpointTable(@TempDir Path dir) throws IOException {
        Path file = dir.resolve(RegionContainer.fileName(0, 0));
        Path crash = dir.resolve("crash.strata");
        EncodedChunk a1 = randomChunk(1, 100);
        EncodedChunk a2 = randomChunk(2, 100);
        EncodedChunk b = randomChunk(3, 100);
        try (RegionContainer region = RegionContainer.open(file, 0, 0, OPTS)) {
            region.write(0, 0, a1, 1);
            region.write(1, 0, b, 1);
            region.delete(2, 0, 1);
            region.flush();
            region.write(0, 0, a2, 2); // replaces a chunk of the table
            region.delete(1, 0, 2); // deletes a chunk of the table
            region.write(2, 0, a1, 2); // brings back a slot the table has as a tombstone
            Files.copy(file, crash);
        }
        try (RegionContainer region = RegionContainer.open(crash, 0, 0, OPTS)) {
            assertThat(region.read(0, 0)).isEqualTo(a2);
            assertThat(region.read(1, 0)).isNull();
            assertThat(region.entry(1, 0).orElseThrow().tombstone()).isTrue();
            assertThat(region.read(2, 0)).isEqualTo(a1);
            // Superseded: a1 and b (chunks), and the tombstone of slot 2.
            assertThat(region.garbageBytes()).isEqualTo(2L * (RECORD_HEADER + 100) + RECORD_HEADER);
        }
    }

    @Test
    @org.junit.jupiter.api.Tag("exhaustive")
    void invalidCheckpointsFallBackToFullScan(@TempDir Path dir) throws IOException {
        Path model = dir.resolve("model.strata");
        EncodedChunk a = randomChunk(1, 300);
        EncodedChunk b = randomChunk(2, 300);
        try (RegionContainer region = RegionContainer.open(model, 0, 0, OPTS)) {
            region.write(0, 0, a, 1);
            region.write(1, 0, b, 1);
        }
        long size = Files.size(model);
        long checkpoint = checkpointOffset(model);
        assertThat(checkpoint).isEqualTo(HEADER + 2L * (RECORD_HEADER + 300));

        // A checkpoint record whose body is intact but is not a checkpoint table.
        long nonce = RegionContainerTest.nonce(model);
        byte[] junkBody = new byte[50];
        byte[] junkHeader = RecordCodec.encodeRecordHeader(nonce,
                RecordCodec.RecordType.CHECKPOINT,
                org.alex_melan.strata.format.codec.CodecId.ZSTD.id(),
                RecordCodec.CHECKPOINT_INDEX,
                0,
                0,
                RecordCodec.CHUNKS * 30 + 8,
                junkBody);

        record Damage(String name, long pointer, boolean appendJunk, long flip) {}
        List<Damage> damages = new ArrayList<>();
        damages.add(new Damage("points at a chunk record", HEADER, false, -1));
        damages.add(new Damage("points into a record", HEADER + 7, false, -1));
        damages.add(new Damage("points into the header", 1, false, -1));
        damages.add(new Damage("points past the end", size + 100, false, -1));
        damages.add(new Damage("checkpoint body damaged", checkpoint, false, checkpoint + RECORD_HEADER + 5));
        damages.add(new Damage("checkpoint header damaged", checkpoint, false, checkpoint + 10));
        damages.add(new Damage("junk table", size, true, -1));
        damages.add(new Damage("empty table", size, true, -1));
        for (Damage damage : damages) {
            Path file = dir.resolve("damaged.strata");
            Files.copy(model, file);
            if (damage.appendJunk()) {
                byte[] body = damage.name().equals("empty table") ? new byte[0] : junkBody;
                byte[] recordHeader = damage.name().equals("empty table")
                        ? RecordCodec.encodeRecordHeader(nonce,
                                RecordCodec.RecordType.CHECKPOINT,
                                org.alex_melan.strata.format.codec.CodecId.ZSTD.id(),
                                RecordCodec.CHECKPOINT_INDEX,
                                0,
                                0,
                                RecordCodec.CHUNKS * 30 + 8,
                                body)
                        : junkHeader;
                try (FileChannel ch = FileChannel.open(file, StandardOpenOption.APPEND)) {
                    ch.write(new ByteBuffer[] {ByteBuffer.wrap(recordHeader), ByteBuffer.wrap(body)});
                }
            }
            patchHeader(file, h -> h.putLong(20, damage.pointer()));
            if (damage.flip() >= 0) {
                flipByte(file, damage.flip());
            }
            try (RegionContainer region = RegionContainer.open(file, 0, 0, OPTS)) {
                assertThat(region.read(0, 0)).as(damage.name()).isEqualTo(a);
                assertThat(region.read(1, 0)).as(damage.name()).isEqualTo(b);
                region.write(2, 0, a, 2);
            }
            try (RegionContainer region = RegionContainer.open(file, 0, 0, OPTS)) {
                assertThat(region.read(0, 0)).as(damage.name()).isEqualTo(a);
                assertThat(region.read(1, 0)).as(damage.name()).isEqualTo(b);
                assertThat(region.read(2, 0)).as(damage.name()).isEqualTo(a);
            }
            Files.delete(file);
        }
    }

    @Test
    void checkpointReferringToRecordsOutsideTheFileIsNotTrusted(@TempDir Path dir) throws IOException {
        Path file = dir.resolve(RegionContainer.fileName(0, 0));
        EncodedChunk a = randomChunk(1, 300);
        EncodedChunk b = randomChunk(2, 300);
        try (RegionContainer region = RegionContainer.open(file, 0, 0, OPTS)) {
            region.write(0, 0, a, 1);
            region.write(1, 0, b, 1);
        }
        long size = Files.size(file);
        // A well-formed checkpoint (both checksums right) whose table puts slot 1 behind the checkpoint itself.
        ChunkEntry[] entries = new ChunkEntry[RecordCodec.CHUNKS];
        int[] bodyCrcs = new int[RecordCodec.CHUNKS];
        entries[0] = new ChunkEntry(0, false, a.codec(), a.dictId(), a.rawLength(), HEADER, 300, 1, false);
        entries[1] = new ChunkEntry(1, false, b.codec(), b.dictId(), b.rawLength(), size + 500, 300, 1, false);
        byte[] body = CheckpointCodec.encode(entries, bodyCrcs, 0);
        byte[] header = CheckpointCodec.recordHeader(body, RegionContainerTest.nonce(file));
        try (FileChannel ch = FileChannel.open(file, StandardOpenOption.APPEND)) {
            ch.write(new ByteBuffer[] {ByteBuffer.wrap(header), ByteBuffer.wrap(body)});
        }
        patchHeader(file, h -> h.putLong(20, size));

        try (RegionContainer region = RegionContainer.open(file, 0, 0, OPTS)) {
            assertThat(region.read(0, 0)).isEqualTo(a);
            assertThat(region.read(1, 0)).isEqualTo(b);
        }
    }

    @Test
    void tornHeaderRewriteIsRepairedByTheNextWrite(@TempDir Path dir) throws IOException {
        Path file = dir.resolve(RegionContainer.fileName(3, 3));
        Path crash = dir.resolve("crash.strata");
        FaultyFileSystem fs = new FaultyFileSystem();
        EncodedChunk a = randomChunk(1, 100);
        EncodedChunk b = randomChunk(2, 100);
        EncodedChunk c = randomChunk(3, 100);
        try (RegionContainer region = RegionContainer.open(file, 3, 3, OPTS, fs)) {
            region.write(0, 0, a, 1);
            region.write(1, 0, b, 1);
            fs.failNextWriteAt(0, 28); // the new checkpointOffset reaches the disk, the new checksum does not
            assertThatThrownBy(region::flush).isInstanceOf(IOException.class);
            assertThat(RecordCodec.decodeFileHeader(Arrays.copyOf(Files.readAllBytes(file), HEADER)))
                    .as("the header is torn")
                    .isNull();

            region.write(2, 0, c, 2);
            Files.copy(file, crash); // a crash right after that write
        }
        FileHeader header = RecordCodec.decodeFileHeader(Arrays.copyOf(Files.readAllBytes(crash), HEADER));
        assertThat(header).as("the write repaired the header").isNotNull();
        assertThat(header.regionX()).isEqualTo(3);
        try (RegionContainer region = RegionContainer.open(crash, 3, 3, OPTS)) {
            assertThat(region.read(0, 0)).isEqualTo(a);
            assertThat(region.read(1, 0)).isEqualTo(b);
            assertThat(region.read(2, 0)).isEqualTo(c);
        }
    }

    @Test
    void checkpointIsOnDiskBeforeTheHeaderPointsToIt(@TempDir Path dir) throws IOException {
        for (boolean sync : new boolean[] {true, false}) {
            Path file = dir.resolve("sync-" + sync + ".strata");
            FaultyFileSystem fs = new FaultyFileSystem();
            ContainerOptions every4 = new ContainerOptions(sync, 4, 0.25, 262_144);
            try (RegionContainer region = RegionContainer.open(file, 0, 0, every4, fs)) {
                for (int i = 0; i < 4; i++) {
                    region.write(i, 0, randomChunk(i, 100), 1);
                }
                fs.clearEvents();
                region.write(4, 0, randomChunk(4, 100), 1); // the checkpoint goes first

                long checkpoint = HEADER + 4L * (RECORD_HEADER + 100);
                long record = region.entry(4, 0).orElseThrow().offset();
                long body = record - checkpoint - RECORD_HEADER;
                List<String> expected = new ArrayList<>(List.of(
                        "write " + checkpoint + " " + RECORD_HEADER,
                        "write " + (checkpoint + RECORD_HEADER) + " " + body,
                        "force",
                        "write 0 " + HEADER));
                if (sync) {
                    expected.add("force");
                }
                expected.add("write " + record + " " + RECORD_HEADER);
                expected.add("write " + (record + RECORD_HEADER) + " 100");
                if (sync) {
                    expected.add("force");
                }
                assertThat(fs.events()).as("sync=%s", sync).isEqualTo(expected);

                fs.clearEvents();
                region.flush();
                long last = record + RECORD_HEADER + 100;
                assertThat(fs.events()).as("flush, sync=%s", sync).startsWith(
                        "write " + last + " " + RECORD_HEADER).contains("force").endsWith("write 0 " + HEADER, "force");
                assertThat(fs.events().indexOf("force")).isLessThan(fs.events().indexOf("write 0 " + HEADER));
            }
        }
    }

    @Test
    void failedHeaderRewriteLeavesAnOpenableFile(@TempDir Path dir) throws IOException {
        Path file = dir.resolve(RegionContainer.fileName(0, 0));
        Path crash = dir.resolve("crash.strata");
        FaultyFileSystem fs = new FaultyFileSystem();
        EncodedChunk a = randomChunk(1, 100);
        EncodedChunk b = randomChunk(2, 100);
        try (RegionContainer region = RegionContainer.open(file, 0, 0, OPTS, fs)) {
            region.write(0, 0, a, 1);
            region.write(1, 0, b, 1);
            fs.failNextWriteAt(0);
            assertThatThrownBy(region::flush).isInstanceOf(IOException.class);
            assertThat(region.read(0, 0)).isEqualTo(a);
            Files.copy(file, crash);
            region.flush(); // tries again
        }
        try (RegionContainer region = RegionContainer.open(crash, 0, 0, OPTS)) {
            assertThat(region.read(0, 0)).isEqualTo(a);
            assertThat(region.read(1, 0)).isEqualTo(b);
        }
        try (RegionContainer region = RegionContainer.open(file, 0, 0, OPTS)) {
            assertThat(region.read(0, 0)).isEqualTo(a);
            assertThat(region.read(1, 0)).isEqualTo(b);
            assertThat(region.garbageBytes()).as("the unreferenced first checkpoint").isPositive();
        }
        assertThat(checkpointOffset(file)).isGreaterThan(checkpointOffset(crash));
    }

    @Test
    void damageBehindACheckpointIsAnErrorOnRead(@TempDir Path dir) throws IOException {
        Path file = dir.resolve(RegionContainer.fileName(0, 0));
        EncodedChunk a = randomChunk(1, 150);
        EncodedChunk b = randomChunk(2, 150);
        try (RegionContainer region = RegionContainer.open(file, 0, 0, OPTS)) {
            region.write(0, 0, a, 1);
            region.write(1, 0, b, 1);
        }
        flipByte(file, HEADER + RECORD_HEADER + 30);

        try (RegionContainer region = RegionContainer.open(file, 0, 0, OPTS)) {
            assertThatThrownBy(() -> region.read(0, 0))
                    .isInstanceOf(StrataFormatException.class)
                    .hasMessageContaining("checksum");
            assertThat(region.entry(0, 0).orElseThrow().corrupted()).isTrue();
            assertThatThrownBy(() -> region.read(0, 0)).isInstanceOf(StrataFormatException.class);
            assertThat(region.presentIndexes()).containsExactly(0, 1);
            assertThat(region.read(1, 0)).isEqualTo(b);
        }
    }

    @Test
    void onlyTheCheckpointTheHeaderPointsToIsNotGarbage(@TempDir Path dir) throws IOException {
        Path file = dir.resolve(RegionContainer.fileName(0, 0));
        long first;
        long second;
        try (RegionContainer region = RegionContainer.open(file, 0, 0, OPTS)) {
            region.write(0, 0, randomChunk(1, 100), 1);
            region.flush();
            first = region.fileBytes() - checkpointOffset(file);
            assertThat(region.garbageBytes()).isZero();
            region.write(1, 0, randomChunk(2, 100), 1);
            region.flush();
            second = region.fileBytes() - checkpointOffset(file);
            assertThat(region.garbageBytes()).as("the first checkpoint is superseded").isEqualTo(first);
            region.flush(); // nothing new: no checkpoint
            assertThat(region.garbageBytes()).isEqualTo(first);
        }
        try (RegionContainer region = RegionContainer.open(file, 0, 0, OPTS)) {
            assertThat(region.garbageBytes()).isEqualTo(first);
        }
        patchHeader(file, h -> h.putLong(20, 0)); // scanned without a checkpoint, every checkpoint is garbage
        try (RegionContainer region = RegionContainer.open(file, 0, 0, OPTS)) {
            assertThat(region.garbageBytes()).isEqualTo(first + second);
        }
    }

    private static List<Optional<ChunkEntry>> entries(RegionContainer region) {
        List<Optional<ChunkEntry>> all = new ArrayList<>();
        for (int i = 0; i < RecordCodec.CHUNKS; i++) {
            all.add(region.entry(i % 32, i / 32));
        }
        return all;
    }

    static long checkpointOffset(Path file) throws IOException {
        FileHeader header = RecordCodec.decodeFileHeader(Arrays.copyOf(Files.readAllBytes(file), HEADER));
        assertThat(header).isNotNull();
        return header.checkpointOffset();
    }
}
