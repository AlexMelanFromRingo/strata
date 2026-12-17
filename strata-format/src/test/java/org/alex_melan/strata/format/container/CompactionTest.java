package org.alex_melan.strata.format.container;

import static org.alex_melan.strata.format.container.RegionContainerCrashTest.flipByte;
import static org.alex_melan.strata.format.container.RegionContainerTest.patchHeader;
import static org.alex_melan.strata.format.container.RegionContainerTest.randomChunk;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.alex_melan.strata.format.StrataFormatException;
import org.alex_melan.strata.format.codec.EncodedChunk;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CompactionTest {

    private static final ContainerOptions OPTS = ContainerOptions.DEFAULT;
    /** Compaction is always due once there is any garbage. */
    private static final ContainerOptions EAGER = new ContainerOptions(true, 256, 0, 0);
    /** For tests with thousands of writes, where forcing each one to disk would only cost time. */
    private static final ContainerOptions NO_SYNC = new ContainerOptions(false, 256, 0.25, 262_144);
    private static final int HEADER = 64;
    private static final int RECORD_HEADER = 32;

    @Test
    void garbageIsTracked(@TempDir Path dir) throws IOException {
        Path file = dir.resolve(RegionContainer.fileName(0, 0));
        try (RegionContainer region = RegionContainer.open(file, 0, 0, OPTS)) {
            for (int i = 0; i < 10; i++) {
                region.write(0, 0, randomChunk(i, 1024), i);
            }
            assertThat(region.garbageBytes()).isGreaterThanOrEqualTo(9 * 1024);
            assertThat(region.garbageBytes()).isEqualTo(9L * (RECORD_HEADER + 1024));
        }
        try (RegionContainer region = RegionContainer.open(file, 0, 0, OPTS)) {
            assertThat(region.garbageBytes()).isEqualTo(9L * (RECORD_HEADER + 1024));
        }
    }

    @Test
    void compactionPreservesDataAndShrinks(@TempDir Path dir) throws IOException {
        Path file = dir.resolve(RegionContainer.fileName(0, 0));
        EncodedChunk[] latest = new EncodedChunk[1000];
        try (RegionContainer region = RegionContainer.open(file, 0, 0, NO_SYNC)) {
            for (int i = 0; i < latest.length; i++) {
                latest[i] = randomChunk(i, 200);
                region.write(i % 32, i / 32, latest[i], 1);
            }
            for (int round = 1; round <= 3; round++) {
                for (int i = 0; i < 500; i++) {
                    latest[i] = randomChunk(round * 1000L + i, 200);
                    region.write(i % 32, i / 32, latest[i], 1 + round);
                }
            }
            long before = region.fileBytes();
            assertThat(region.needsCompaction()).isTrue();

            region.compact(i -> false);

            for (int i = 0; i < latest.length; i++) {
                assertThat(region.read(i % 32, i / 32)).as("chunk %d", i).isEqualTo(latest[i]);
            }
            assertThat(region.fileBytes()).isLessThan(before / 2).isEqualTo(Files.size(file));
            assertThat(region.garbageBytes()).isZero();
            assertThat(region.needsCompaction()).isFalse();
            assertThat(region.entry(0, 0).orElseThrow().timestamp()).isEqualTo(4);
        }
        assertThat(Files.exists(compactTmp(file))).isFalse();
        try (RegionContainer region = RegionContainer.open(file, 0, 0, NO_SYNC)) {
            for (int i = 0; i < latest.length; i++) {
                assertThat(region.read(i % 32, i / 32)).as("chunk %d after reopen", i).isEqualTo(latest[i]);
            }
            assertThat(region.garbageBytes()).isZero();
        }
    }

    @Test
    void compactionDropsOrKeepsTombstones(@TempDir Path dir) throws IOException {
        Path file = dir.resolve(RegionContainer.fileName(0, 0));
        int keep = 1;
        int drop = 2;
        EncodedChunk c = randomChunk(3, 100);
        try (RegionContainer region = RegionContainer.open(file, 0, 0, OPTS)) {
            region.write(keep, 0, randomChunk(1, 100), 1);
            region.write(drop, 0, randomChunk(2, 100), 1);
            region.write(3, 0, c, 1);
            region.delete(keep, 0, 7);
            region.delete(drop, 0, 8);

            region.compact(i -> i == keep);

            assertThat(region.entry(keep, 0).orElseThrow().tombstone()).isTrue();
            assertThat(region.entry(keep, 0).orElseThrow().timestamp()).isEqualTo(7);
            assertThat(region.entry(drop, 0)).isEmpty();
            assertThat(region.read(3, 0)).isEqualTo(c);
        }
        try (RegionContainer region = RegionContainer.open(file, 0, 0, OPTS)) {
            assertThat(region.entry(keep, 0).orElseThrow().tombstone()).isTrue();
            assertThat(region.entry(drop, 0)).isEmpty();
            assertThat(region.read(3, 0)).isEqualTo(c);
            assertThat(region.presentIndexes()).containsExactly(3);
        }
    }

    @Test
    void staleCompactTmpIsRemovedOnOpen(@TempDir Path dir) throws IOException {
        Path file = dir.resolve(RegionContainer.fileName(0, 0));
        EncodedChunk a = randomChunk(1, 100);
        try (RegionContainer region = RegionContainer.open(file, 0, 0, OPTS)) {
            region.write(0, 0, a, 1);
        }
        Path tmp = compactTmp(file);
        Files.write(tmp, new byte[] {1, 2, 3, 4, 5, 6, 7});

        try (RegionContainer region = RegionContainer.open(file, 0, 0, OPTS)) {
            assertThat(Files.exists(tmp)).isFalse();
            assertThat(region.read(0, 0)).isEqualTo(a);
        }

        Path missing = dir.resolve(RegionContainer.fileName(1, 1));
        Path orphan = compactTmp(missing);
        Files.write(orphan, new byte[] {1});
        try (RegionContainer region = RegionContainer.open(missing, 1, 1, OPTS)) {
            assertThat(Files.exists(orphan)).isFalse();
            assertThat(region.presentIndexes()).isEmpty();
        }
    }

    @Test
    void emptyAfterCompactionDeletesFile(@TempDir Path dir) throws IOException {
        Path file = dir.resolve(RegionContainer.fileName(0, 0));
        EncodedChunk b = randomChunk(2, 100);
        try (RegionContainer region = RegionContainer.open(file, 0, 0, OPTS)) {
            region.write(0, 0, randomChunk(1, 100), 1);
            region.delete(0, 0, 2);

            region.compact(i -> false);

            assertThat(Files.exists(file)).isFalse();
            assertThat(region.entry(0, 0)).isEmpty();
            assertThat(region.fileBytes()).isZero();
            assertThat(region.garbageBytes()).isZero();
            region.flush();
            assertThat(Files.exists(file)).isFalse();

            region.write(1, 0, b, 3); // the region lives on: the next write creates a new file
        }
        try (RegionContainer region = RegionContainer.open(file, 0, 0, OPTS)) {
            assertThat(region.read(1, 0)).isEqualTo(b);
            assertThat(region.entry(0, 0)).isEmpty();
            assertThat(region.entry(1, 0).orElseThrow().offset()).isEqualTo(HEADER);
        }
    }

    // --- Rules beyond the brief's list ---

    @Test
    void compactionIsRefusedWhileASlotIsCorrupted(@TempDir Path dir) throws IOException {
        Path file = dir.resolve(RegionContainer.fileName(0, 0));
        EncodedChunk a1 = randomChunk(1, 200);
        try (RegionContainer region = RegionContainer.open(file, 0, 0, EAGER)) {
            region.write(0, 0, a1, 1);
            region.write(0, 0, randomChunk(2, 200), 2); // A2: will be corrupt; A1 is the only readable copy
            region.write(1, 0, randomChunk(3, 200), 3);
        }
        patchHeader(file, h -> h.putLong(20, 0)); // make the next open scan, so that it finds the damage
        flipByte(file, HEADER + RECORD_HEADER + 200 + RECORD_HEADER + 50);
        byte[] before = Files.readAllBytes(file);

        try (RegionContainer region = RegionContainer.open(file, 0, 0, EAGER)) {
            assertThat(region.entry(0, 0).orElseThrow().corrupted()).isTrue();
            assertThat(region.garbageBytes()).isPositive();
            assertThat(region.needsCompaction()).isFalse();
            assertThatThrownBy(() -> region.compact(i -> false))
                    .isInstanceOf(StrataFormatException.class)
                    .hasMessageContaining("region has corrupted records; refusing to compact");
            assertThat(Files.readAllBytes(file)).isEqualTo(before);
            assertThat(Files.exists(compactTmp(file))).isFalse();
        }
    }

    @Test
    void compactionThatFindsDamageRefusesAndKeepsTheFile(@TempDir Path dir) throws IOException {
        Path file = dir.resolve(RegionContainer.fileName(0, 0));
        EncodedChunk b = randomChunk(2, 200);
        try (RegionContainer region = RegionContainer.open(file, 0, 0, EAGER)) {
            region.write(0, 0, randomChunk(1, 200), 1);
            region.write(1, 0, b, 1);
            region.write(1, 0, b, 2);
        }
        flipByte(file, HEADER + RECORD_HEADER + 50); // damage the checkpoint does not know about
        byte[] before = Files.readAllBytes(file);

        try (RegionContainer region = RegionContainer.open(file, 0, 0, EAGER)) {
            assertThat(region.needsCompaction()).isTrue();
            assertThatThrownBy(() -> region.compact(i -> false))
                    .isInstanceOf(StrataFormatException.class)
                    .hasMessageContaining("chunk (0, 0) is corrupt");
            assertThat(Files.readAllBytes(file)).isEqualTo(before);
            assertThat(Files.exists(compactTmp(file))).isFalse();
            assertThat(region.entry(0, 0).orElseThrow().corrupted()).isTrue();
            assertThat(region.needsCompaction()).isFalse();
            assertThatThrownBy(() -> region.read(0, 0)).isInstanceOf(StrataFormatException.class);
            assertThat(region.read(1, 0)).isEqualTo(b);
        }
    }

    @Test
    void failedCompactionLeavesTheRegionUntouched(@TempDir Path dir) throws IOException {
        Path file = dir.resolve(RegionContainer.fileName(0, 0));
        FaultyFileSystem fs = new FaultyFileSystem();
        EncodedChunk[] latest = new EncodedChunk[40];
        try (RegionContainer region = RegionContainer.open(file, 0, 0, EAGER, fs)) {
            for (int round = 0; round < 3; round++) {
                for (int i = 0; i < latest.length; i++) {
                    latest[i] = randomChunk(round * 100L + i, 300);
                    region.write(i % 32, i / 32, latest[i], round);
                }
            }
            region.flush();
            byte[] before = Files.readAllBytes(file);
            long garbage = region.garbageBytes();

            fs.failNextWriteAfter(5000); // in the middle of writing the compacted copy
            assertThatThrownBy(() -> region.compact(i -> false)).isInstanceOf(IOException.class);

            assertThat(Files.readAllBytes(file)).isEqualTo(before);
            assertThat(Files.exists(compactTmp(file))).isFalse();
            assertThat(region.garbageBytes()).isEqualTo(garbage);
            for (int i = 0; i < latest.length; i++) {
                assertThat(region.read(i % 32, i / 32)).as("chunk %d", i).isEqualTo(latest[i]);
            }

            region.compact(i -> false); // works once the fault is gone
            assertThat(region.garbageBytes()).isZero();
        }
        try (RegionContainer region = RegionContainer.open(file, 0, 0, EAGER)) {
            for (int i = 0; i < latest.length; i++) {
                assertThat(region.read(i % 32, i / 32)).as("chunk %d after reopen", i).isEqualTo(latest[i]);
            }
        }
    }

    @Test
    void writesAfterCompactionGoToTheNewFile(@TempDir Path dir) throws IOException {
        Path file = dir.resolve(RegionContainer.fileName(0, 0));
        Path crash = dir.resolve("crash.strata");
        EncodedChunk a = randomChunk(1, 300);
        EncodedChunk b = randomChunk(2, 300);
        EncodedChunk c = randomChunk(3, 300);
        try (RegionContainer region = RegionContainer.open(file, 0, 0, OPTS)) {
            region.write(0, 0, randomChunk(9, 300), 1);
            region.write(0, 0, a, 2);
            region.write(1, 0, randomChunk(8, 300), 2);
            region.compact(i -> false);
            long compacted = region.fileBytes();

            region.write(1, 0, b, 3);
            region.write(2, 0, c, 3);
            region.delete(0, 0, 4);
            assertThat(region.entry(1, 0).orElseThrow().offset()).isEqualTo(compacted);
            assertThat(region.garbageBytes()).isEqualTo(2L * (RECORD_HEADER + 300));
            Files.copy(file, crash); // a crash now: the new records follow the compacted file's checkpoint
        }
        for (Path p : new Path[] {file, crash}) {
            try (RegionContainer region = RegionContainer.open(p, 0, 0, OPTS)) {
                assertThat(region.read(0, 0)).as("%s", p).isNull();
                assertThat(region.read(1, 0)).as("%s", p).isEqualTo(b);
                assertThat(region.read(2, 0)).as("%s", p).isEqualTo(c);
            }
        }
    }

    @Test
    void needsCompactionFollowsTheThresholds(@TempDir Path dir) throws IOException {
        Path file = dir.resolve(RegionContainer.fileName(0, 0));
        ContainerOptions half = new ContainerOptions(true, 256, 0.5, 1000);
        int record = RECORD_HEADER + 500;
        try (RegionContainer region = RegionContainer.open(file, 0, 0, half)) {
            assertThat(region.needsCompaction()).isFalse(); // no file at all
            region.write(0, 0, randomChunk(1, 500), 1);
            region.write(0, 0, randomChunk(2, 500), 1);
            assertThat(region.garbageBytes()).isEqualTo(record);
            assertThat(region.needsCompaction()).as("below the minimum").isFalse();

            region.write(0, 0, randomChunk(3, 500), 1);
            assertThat(region.garbageBytes()).isEqualTo(2L * record);
            assertThat(region.fileBytes()).isEqualTo(HEADER + 3L * record);
            assertThat(region.needsCompaction()).as("over both thresholds").isTrue();

            for (int i = 1; i <= 10; i++) {
                region.write(i, 0, randomChunk(10 + i, 500), 1);
            }
            assertThat(region.needsCompaction()).as("below the ratio").isFalse();
        }
    }

    static Path compactTmp(Path file) {
        return file.resolveSibling(file.getFileName() + ".compact.tmp");
    }
}
