package org.alex_melan.strata.format.container;

import static org.alex_melan.strata.format.container.RegionContainerTest.randomChunk;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.channels.ClosedByInterruptException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.alex_melan.strata.format.codec.EncodedChunk;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@code Thread.interrupt()} on a thread doing file I/O closes the {@link java.nio.channels.FileChannel} under it.
 * Paper may interrupt its I/O threads; the region must keep working for every other caller.
 */
class InterruptTest {

    private static final ContainerOptions OPTS = ContainerOptions.DEFAULT;
    private static final int HEADER = 64;
    private static final int RECORD_HEADER = 32;

    @FunctionalInterface
    private interface IoAction {
        void run() throws IOException;
    }

    /** Runs {@code action} on a new thread that is interrupted first; returns what it threw. */
    private static Throwable onInterruptedThread(IoAction action, AtomicBoolean stillInterrupted)
            throws InterruptedException {
        return onThread(action, true, stillInterrupted);
    }

    /** Runs {@code action} on a new thread, interrupted first if {@code interruptFirst}; returns what it threw. */
    private static Throwable onThread(IoAction action, boolean interruptFirst, AtomicBoolean stillInterrupted)
            throws InterruptedException {
        AtomicReference<Throwable> thrown = new AtomicReference<>();
        Thread thread = new Thread(() -> {
            if (interruptFirst) {
                Thread.currentThread().interrupt();
            }
            try {
                action.run();
            } catch (Throwable t) {
                thrown.set(t);
            }
            stillInterrupted.set(Thread.currentThread().isInterrupted());
        });
        thread.start();
        thread.join();
        return thrown.get();
    }

    @Test
    void interruptedCallFailsAloneAndTheContainerKeepsWorking(@TempDir Path dir) throws Exception {
        Path file = dir.resolve(RegionContainer.fileName(0, 0));
        EncodedChunk a = randomChunk(1, 300);
        EncodedChunk b = randomChunk(2, 300);
        EncodedChunk c = randomChunk(3, 300);
        try (RegionContainer region = RegionContainer.open(file, 0, 0, OPTS)) {
            region.write(0, 0, a, 1);

            AtomicBoolean interrupted = new AtomicBoolean();
            Throwable thrown = onInterruptedThread(() -> region.write(1, 0, b, 2), interrupted);
            assertThat(thrown).isInstanceOf(ClosedByInterruptException.class);
            assertThat(interrupted).as("the interrupt status is kept").isTrue();

            // Another thread: the channel the interrupt closed is replaced, and the failed write left no trace.
            assertThat(region.read(0, 0)).isEqualTo(a);
            assertThat(region.read(1, 0)).isNull();
            region.write(1, 0, b, 3);
            assertThat(region.read(1, 0)).isEqualTo(b);

            thrown = onInterruptedThread(() -> region.read(0, 0), interrupted);
            assertThat(thrown).isInstanceOf(ClosedByInterruptException.class);
            assertThat(interrupted).isTrue();
            assertThat(region.read(0, 0)).isEqualTo(a);

            thrown = onInterruptedThread(region::flush, interrupted);
            assertThat(thrown).isInstanceOf(ClosedByInterruptException.class);
            region.write(2, 0, c, 4);
            region.flush();
        }
        try (RegionContainer region = RegionContainer.open(file, 0, 0, OPTS)) {
            assertThat(region.read(0, 0)).isEqualTo(a);
            assertThat(region.read(1, 0)).isEqualTo(b);
            assertThat(region.read(2, 0)).isEqualTo(c);
        }
    }

    @Test
    void interruptInTheMiddleOfAnAppendIsRepairedByTheNextCall(@TempDir Path dir) throws Exception {
        Path file = dir.resolve(RegionContainer.fileName(0, 0));
        FaultyFileSystem fs = new FaultyFileSystem();
        EncodedChunk a1 = randomChunk(1, 300);
        EncodedChunk a2 = randomChunk(2, 300);
        EncodedChunk a3 = randomChunk(3, 100);
        try (RegionContainer region = RegionContainer.open(file, 0, 0, OPTS, fs)) {
            region.write(0, 0, a1, 1);
            long end = region.fileBytes();

            // Here the real channel closes under a wrapper that still says it is open.
            fs.interruptNextWriteAfter(RECORD_HEADER + 200);
            AtomicBoolean interrupted = new AtomicBoolean();
            Throwable thrown = onThread(() -> region.write(0, 0, a2, 2), false, interrupted);
            assertThat(thrown).isInstanceOf(ClosedByInterruptException.class);
            assertThat(interrupted).isTrue();
            assertThat(Files.size(file)).isEqualTo(end + RECORD_HEADER + 200); // the torn record is on disk

            assertThat(region.read(0, 0)).isEqualTo(a1);
            region.write(0, 0, a3, 3);
            assertThat(region.entry(0, 0).orElseThrow().offset()).as("torn bytes cut off").isEqualTo(end);
        }
        try (RegionContainer region = RegionContainer.open(file, 0, 0, OPTS)) {
            assertThat(region.read(0, 0)).isEqualTo(a3);
            assertThat(region.entry(0, 0).orElseThrow().offset()).isEqualTo(HEADER + RECORD_HEADER + 300);
        }
    }

    @Test
    void interruptedCompactionLeavesTheRegionWorking(@TempDir Path dir) throws Exception {
        Path file = dir.resolve(RegionContainer.fileName(0, 0));
        EncodedChunk[] latest = new EncodedChunk[20];
        try (RegionContainer region = RegionContainer.open(file, 0, 0, OPTS)) {
            for (int round = 0; round < 2; round++) {
                for (int i = 0; i < latest.length; i++) {
                    latest[i] = randomChunk(round * 100L + i, 200);
                    region.write(i, 0, latest[i], round);
                }
            }
            byte[] before = Files.readAllBytes(file);

            AtomicBoolean interrupted = new AtomicBoolean();
            Throwable thrown = onInterruptedThread(() -> region.compact(i -> false), interrupted);
            assertThat(thrown).isInstanceOf(ClosedByInterruptException.class);
            assertThat(interrupted).isTrue();
            assertThat(Files.readAllBytes(file)).isEqualTo(before);
            assertThat(Files.exists(CompactionTest.compactTmp(file))).isFalse();

            for (int i = 0; i < latest.length; i++) {
                assertThat(region.read(i, 0)).as("chunk %d", i).isEqualTo(latest[i]);
            }
            region.compact(i -> false);
            assertThat(region.garbageBytes()).isZero();
        }
    }

    @Test
    void explicitCloseStaysFinal(@TempDir Path dir) throws Exception {
        Path file = dir.resolve(RegionContainer.fileName(0, 0));
        RegionContainer region = RegionContainer.open(file, 0, 0, OPTS);
        region.write(0, 0, randomChunk(1, 10), 1);
        AtomicBoolean interrupted = new AtomicBoolean();
        onInterruptedThread(() -> region.read(0, 0), interrupted);
        region.close();

        assertThatThrownBy(() -> region.read(0, 0)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> region.compact(i -> false)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(region::needsCompaction).isInstanceOf(IllegalStateException.class);
    }
}
