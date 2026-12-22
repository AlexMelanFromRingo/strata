package org.alex_melan.strata.format.container;

import static org.alex_melan.strata.format.container.RegionContainerCrashTest.flipByte;
import static org.alex_melan.strata.format.container.RegionContainerTest.randomChunk;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedByInterruptException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.alex_melan.strata.format.StrataFormatException;
import org.alex_melan.strata.format.codec.EncodedChunk;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/** I/O operations that fail one at a time: what the container promises holds, and the next call goes on. */
class RegionContainerFaultTest {

    private static final ContainerOptions SYNC = ContainerOptions.DEFAULT;
    private static final ContainerOptions NO_SYNC = new ContainerOptions(false, 256, 0.25, 262_144);
    private static final int HEADER = 64;
    private static final int RECORD_HEADER = 32;

    // --- Appends -----------------------------------------------------------------------------------------------------

    @Test
    void withSyncEveryAppendIsForcedBeforeItReturns(@TempDir Path dir) throws IOException {
        Path file = dir.resolve(RegionContainer.fileName(0, 0));
        FaultyFileSystem fs = new FaultyFileSystem();
        try (RegionContainer region = RegionContainer.open(file, 0, 0, SYNC, fs)) {
            region.write(0, 0, randomChunk(1, 100), 1);
            assertThat(fs.events()).endsWith("write " + (HEADER + RECORD_HEADER) + " 100", "force");
            region.delete(0, 0, 2);
            assertThat(fs.events()).endsWith("write " + (HEADER + RECORD_HEADER + 100) + " 32", "force");
        }
    }

    @Test
    void anAppendWhoseForceFailsIsNotStored(@TempDir Path dir) throws IOException {
        Path file = dir.resolve(RegionContainer.fileName(0, 0));
        FaultyFileSystem fs = new FaultyFileSystem();
        EncodedChunk a1 = randomChunk(1, 100);
        EncodedChunk a2 = randomChunk(2, 300);
        EncodedChunk a3 = randomChunk(3, 50);
        try (RegionContainer region = RegionContainer.open(file, 0, 0, SYNC, fs)) {
            region.write(0, 0, a1, 1);
            fs.failForceAfter(0);
            assertThatThrownBy(() -> region.write(0, 0, a2, 2)).hasMessageContaining("injected force failure");
            assertThat(region.read(0, 0)).isEqualTo(a1);

            region.write(0, 0, a3, 3);
            assertThat(region.read(0, 0)).isEqualTo(a3);
        }
        try (RegionContainer region = RegionContainer.open(file, 0, 0, SYNC)) {
            assertThat(region.read(0, 0)).isEqualTo(a3);
            assertThat(region.garbageBytes()).as("nothing is left of the failed append").isEqualTo(RECORD_HEADER + 100);
        }
    }

    // --- Creating the file -------------------------------------------------------------------------------------------

    @Test
    void aNewFileWhoseHeaderCannotBeWrittenIsWrittenByTheNextAppend(@TempDir Path dir) throws IOException {
        EncodedChunk a = randomChunk(1, 100);
        for (ContainerOptions options : List.of(SYNC, NO_SYNC)) {
            for (int fault = 0; fault < 3; fault++) {
                Path file = dir.resolve(options.sync() + "-" + fault + ".strata");
                FaultyFileSystem fs = new FaultyFileSystem();
                try (RegionContainer region = RegionContainer.open(file, 0, 0, options, fs)) {
                    switch (fault) {
                        case 0 -> fs.failNextWriteAt(0, 30); // half of the nonce
                        case 1 -> fs.failForceAfter(0);
                        default -> fs.failFolderForce(1);
                    }
                    assertThatThrownBy(() -> region.write(0, 0, a, 1)).isInstanceOf(IOException.class);
                    assertThat(region.read(0, 0)).isNull();
                    assertThat(region.fileBytes()).isZero();

                    fs.clearEvents();
                    region.write(0, 0, a, 1);
                    // The tail of R37: the file exists since the first attempt, but its folder entry is not on disk
                    // yet.
                    assertThat(fs.events()).as("fault %d", fault)
                            .startsWith("write 0 " + HEADER, "force", "force folder", "write " + HEADER + " 32");
                }
                try (RegionContainer region = RegionContainer.open(file, 0, 0, options)) {
                    assertThat(region.read(0, 0)).isEqualTo(a);
                }
            }
        }
    }

    // --- Compaction --------------------------------------------------------------------------------------------------

    /** Slot 0 rewritten once and slot 1, through {@code fs}. */
    private static RegionContainer withGarbage(Path file, FaultyFileSystem fs) throws IOException {
        RegionContainer region = RegionContainer.open(file, 0, 0, SYNC, fs);
        region.write(0, 0, randomChunk(1, 100), 1);
        region.write(0, 0, randomChunk(2, 100), 2);
        region.write(1, 0, randomChunk(3, 100), 2);
        return region;
    }

    private static void assertChunks(RegionContainer region) throws IOException {
        assertThat(region.read(0, 0)).isEqualTo(randomChunk(2, 100));
        assertThat(region.read(1, 0)).isEqualTo(randomChunk(3, 100));
    }

    @Test
    void aCompactionWhoseRenameFailsLeavesTheRegionAsItWas(@TempDir Path dir) throws IOException {
        Path file = dir.resolve(RegionContainer.fileName(0, 0));
        FaultyFileSystem fs = new FaultyFileSystem();
        try (RegionContainer region = withGarbage(file, fs)) {
            byte[] before = Files.readAllBytes(file);
            fs.failNextMove();
            assertThatThrownBy(() -> region.compact(i -> false)).hasMessageContaining("injected failure to move");

            assertThat(Files.readAllBytes(file)).isEqualTo(before);
            assertThat(CompactionTest.compactTmp(file)).doesNotExist();
            assertChunks(region);
            region.write(2, 0, randomChunk(4, 100), 3);
            region.compact(i -> false);
            assertThat(region.garbageBytes()).isZero();
            assertChunks(region);
        }
        try (RegionContainer region = RegionContainer.open(file, 0, 0, SYNC)) {
            assertChunks(region);
            assertThat(region.read(2, 0)).isEqualTo(randomChunk(4, 100));
        }
    }

    @Test
    void aCompactedFileThatCannotBeOpenedAtOnceIsOpenedByTheNextCall(@TempDir Path dir) throws IOException {
        Path file = dir.resolve(RegionContainer.fileName(0, 0));
        FaultyFileSystem fs = new FaultyFileSystem();
        try (RegionContainer region = withGarbage(file, fs)) {
            fs.failOpenAfter(1); // the copy itself can be opened; the region file after the rename cannot
            assertThatThrownBy(() -> region.compact(i -> false)).hasMessageContaining("injected failure to open");
            assertThat(region.garbageBytes()).as("the region file is the copy already").isZero();

            assertChunks(region);
            region.write(2, 0, randomChunk(4, 100), 3);
        }
        try (RegionContainer region = RegionContainer.open(file, 0, 0, SYNC)) {
            assertChunks(region);
            assertThat(region.read(2, 0)).isEqualTo(randomChunk(4, 100));
        }
    }

    @Test
    void aRenameThatIsNotOnDiskIsForcedBeforeAnythingIsAppendedToTheCopy(@TempDir Path dir) throws IOException {
        // Without this, a power loss could bring the old file back, and every record appended since with it be lost.
        Path file = dir.resolve(RegionContainer.fileName(0, 0));
        FaultyFileSystem fs = new FaultyFileSystem();
        try (RegionContainer region = withGarbage(file, fs)) {
            fs.failFolderForce(2);
            assertThatThrownBy(() -> region.compact(i -> false)).hasMessageContaining("Input/output error");
            assertChunks(region);

            fs.clearEvents();
            assertThatThrownBy(() -> region.write(2, 0, randomChunk(4, 100), 3))
                    .hasMessageContaining("Input/output error");
            assertThat(region.read(2, 0)).isNull();
            region.write(2, 0, randomChunk(4, 100), 3);
            assertThat(fs.events().subList(0, 3)).satisfiesExactly(
                    first -> assertThat(first).isEqualTo("failed force folder"),
                    second -> assertThat(second).isEqualTo("force folder"),
                    third -> assertThat(third).startsWith("write "));
        }
    }

    @Test
    void aDeletionThatIsNotOnDiskIsReportedAndTheRegionLivesOn(@TempDir Path dir) throws IOException {
        Path file = dir.resolve(RegionContainer.fileName(0, 0));
        FaultyFileSystem fs = new FaultyFileSystem();
        try (RegionContainer region = RegionContainer.open(file, 0, 0, SYNC, fs)) {
            region.write(0, 0, randomChunk(1, 100), 1);
            region.delete(0, 0, 2);
            fs.failFolderForce(1);
            assertThatThrownBy(() -> region.compact(i -> false)).hasMessageContaining("Input/output error");
            assertThat(file).doesNotExist();
            assertThat(region.entry(0, 0)).isEmpty();
            region.write(1, 0, randomChunk(2, 100), 3);
            assertThat(region.read(1, 0)).isEqualTo(randomChunk(2, 100));
        }
    }

    @Test
    void aDamagedTombstoneIsKeptByCompactionAsAFreshOne(@TempDir Path dir) throws IOException {
        // The index knows everything a tombstone says; its bytes on disk are not needed.
        Path file = dir.resolve(RegionContainer.fileName(0, 0));
        try (RegionContainer region = RegionContainer.open(file, 0, 0, SYNC)) {
            region.write(0, 0, randomChunk(1, 100), 1);
            region.delete(1, 0, 77);
            long tombstone = region.entry(1, 0).orElseThrow().offset();
            region.flush();
            flipByte(file, tombstone + 9);

            region.compact(i -> true);

            assertThat(region.entry(1, 0).orElseThrow().tombstone()).isTrue();
        }
        try (RegionContainer region = RegionContainer.open(file, 0, 0, SYNC)) {
            ChunkEntry e = region.entry(1, 0).orElseThrow();
            assertThat(e.tombstone()).isTrue();
            assertThat(e.timestamp()).isEqualTo(77);
            assertThat(region.presentIndexes()).containsExactly(0);
        }
    }

    @Test
    void withoutGarbageCompactionIsNeverDue(@TempDir Path dir) throws IOException {
        ContainerOptions zero = new ContainerOptions(true, 256, 0, 0);
        try (RegionContainer region = RegionContainer.open(dir.resolve("r.0.0.strata"), 0, 0, zero)) {
            region.write(0, 0, randomChunk(1, 100), 1);
            assertThat(region.garbageBytes()).isZero();
            assertThat(region.needsCompaction()).isFalse();
            region.write(0, 0, randomChunk(2, 100), 1);
            assertThat(region.needsCompaction()).isTrue();
        }
    }

    // --- Reading -----------------------------------------------------------------------------------------------------

    /** Hands out channels whose reads at one file position come back with a flipped bit, a given number of times. */
    private static RegionContainer.ChannelFactory misreading(long position, AtomicInteger times) {
        return new RegionContainer.ChannelFactory() {
            @Override
            public FileChannel open(Path p, OpenOption... o) throws IOException {
                return new ForwardingChannel(FileChannel.open(p, o)) {
                    @Override
                    public int read(ByteBuffer dst, long at) throws IOException {
                        int start = dst.position();
                        int n = super.read(dst, at);
                        if (at == position && times.getAndDecrement() > 0) {
                            dst.put(start + 5, (byte) (dst.get(start + 5) ^ 0x10));
                        }
                        return n;
                    }
                };
            }
        };
    }

    @Test
    void aSingleBadReadDoesNotCondemnTheChunk(@TempDir Path dir) throws IOException {
        Path file = dir.resolve(RegionContainer.fileName(0, 0));
        EncodedChunk a = randomChunk(1, 100);
        try (RegionContainer region = RegionContainer.open(file, 0, 0, SYNC)) {
            region.write(0, 0, a, 1);
        }
        AtomicInteger times = new AtomicInteger(1); // e.g. a bit flipped in memory: the disk is fine
        try (RegionContainer region =
                RegionContainer.open(file, 0, 0, SYNC, misreading(HEADER + RECORD_HEADER, times))) {
            assertThat(region.read(0, 0)).isEqualTo(a);
            assertThat(times).hasValueLessThan(1);
            assertThat(region.entry(0, 0).orElseThrow().corrupted()).isFalse();

            times.set(2); // twice in a row is damage
            assertThatThrownBy(() -> region.read(0, 0)).isInstanceOf(StrataFormatException.class);
            assertThat(region.entry(0, 0).orElseThrow().corrupted()).isTrue();
        }
    }

    @Test
    void aSingleBadReadDuringCompactionStopsItButDoesNotCondemnTheChunk(@TempDir Path dir) throws IOException {
        Path file = dir.resolve(RegionContainer.fileName(0, 0));
        try (RegionContainer region = RegionContainer.open(file, 0, 0, SYNC)) {
            region.write(0, 0, randomChunk(1, 100), 1);
        }
        AtomicInteger times = new AtomicInteger(1);
        try (RegionContainer region =
                RegionContainer.open(file, 0, 0, SYNC, misreading(HEADER + RECORD_HEADER, times))) {
            assertThatThrownBy(() -> region.compact(i -> false)).isInstanceOf(IOException.class)
                    .isNotInstanceOf(StrataFormatException.class);
            assertThat(region.entry(0, 0).orElseThrow().corrupted()).isFalse();
            region.compact(i -> false);
            assertThat(region.read(0, 0)).isEqualTo(randomChunk(1, 100));
        }
    }

    // --- Reopening after an interrupt --------------------------------------------------------------------------------

    private static void interruptARead(RegionContainer region) throws InterruptedException {
        Thread thread = new Thread(() -> {
            Thread.currentThread().interrupt();
            assertThatThrownBy(() -> region.read(0, 0)).isInstanceOf(ClosedByInterruptException.class);
        });
        thread.start();
        thread.join();
    }

    @Test
    void aReadOnlyRegionGoesOnAfterAnInterrupt(@TempDir Path dir) throws Exception {
        Path file = dir.resolve(RegionContainer.fileName(0, 0));
        withGarbage(file, new FaultyFileSystem()).close();
        byte[] before = Files.readAllBytes(file);
        try (RegionContainer region = RegionContainer.openReadOnly(file, 0, 0)) {
            interruptARead(region);
            assertChunks(region);
        }
        assertThat(Files.readAllBytes(file)).isEqualTo(before);
    }

    @Test
    @DisabledOnOs(value = OS.WINDOWS, disabledReason = "a file that is open cannot be replaced there")
    void aFileReplacedWhileItWasOpenIsReportedAsThatNotAsDamage(@TempDir Path dir) throws Exception {
        // verify --allow-live while the server compacts: after an interrupt the old index would meet the new file.
        Path file = dir.resolve(RegionContainer.fileName(0, 0));
        withGarbage(file, new FaultyFileSystem()).close();
        try (RegionContainer reader = RegionContainer.openReadOnly(file, 0, 0)) {
            try (RegionContainer server = RegionContainer.open(file, 0, 0, SYNC)) {
                server.compact(i -> false);
            }
            assertChunks(reader); // the old file, still open
            interruptARead(reader);
            for (int i = 0; i < 2; i++) {
                assertThatThrownBy(() -> reader.read(0, 0)).isInstanceOf(IOException.class)
                        .isNotInstanceOf(StrataFormatException.class)
                        .hasMessageContaining("replaced");
            }
            assertThat(reader.entry(0, 0).orElseThrow().corrupted()).isFalse();
        }
        try (FileChannel ch = FileChannel.open(file, StandardOpenOption.READ)) {
            assertThat(ch.size()).isPositive();
        }
    }
}
