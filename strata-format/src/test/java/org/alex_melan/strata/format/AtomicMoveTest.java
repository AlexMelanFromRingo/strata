package org.alex_melan.strata.format;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AtomicMoveTest {

    private static final Path FROM = Path.of("a.tmp");
    private static final Path TO = Path.of("a");

    /** A mover that is refused {@code refusals} times. */
    private static AtomicMove.Mover refused(int refusals, IOException refusal, AtomicInteger attempts) {
        return (from, to) -> {
            if (attempts.incrementAndGet() <= refusals) {
                throw refusal;
            }
        };
    }

    @Test
    void replacesAFileAndCreatesOne(@TempDir Path dir) throws IOException {
        Path to = dir.resolve("a");
        for (String text : new String[] {"first", "second"}) {
            AtomicMove.move(Files.writeString(dir.resolve("a.tmp"), text), to);
            assertThat(to).hasContent(text);
            assertThat(dir.resolve("a.tmp")).doesNotExist();
        }
    }

    /** On Windows the move is refused as long as the reader is there. */
    @Test
    void aFileThatSomebodyReadsIsReplacedOnceTheyAreDone(@TempDir Path dir) throws Exception {
        Path to = Files.writeString(dir.resolve("a"), "old");
        Path from = Files.writeString(dir.resolve("a.tmp"), "new");
        FileChannel reader = FileChannel.open(to, StandardOpenOption.READ);
        Thread done = new Thread(() -> {
            try (reader) {
                Thread.sleep(100);
            } catch (IOException | InterruptedException e) {
                throw new IllegalStateException(e);
            }
        });
        done.start();
        AtomicMove.move(from, to);
        assertThat(to).hasContent("new");
        done.join();
    }

    @Test
    void aFileInUseIsTriedAgainOnWindowsOnly() throws IOException {
        for (IOException refusal : new IOException[] {new AccessDeniedException("a.tmp -> a"),
                new FileSystemException("a.tmp", "a", "The process cannot access the file because it is being used")}) {
            AtomicInteger attempts = new AtomicInteger();
            AtomicMove.move(FROM, TO, true, refused(3, refusal, attempts));
            assertThat(attempts).hasValue(4);

            attempts.set(0);
            assertThatThrownBy(() -> AtomicMove.move(FROM, TO, false, refused(3, refusal, attempts))).isSameAs(refusal);
            assertThat(attempts).hasValue(1);
        }
    }

    @Test
    void aRefusalThatLastsIsReported() {
        IOException refusal = new AccessDeniedException("a.tmp -> a");
        AtomicInteger attempts = new AtomicInteger();
        long start = System.nanoTime();
        assertThatThrownBy(() -> AtomicMove.move(FROM, TO, true, refused(Integer.MAX_VALUE, refusal, attempts)))
                .isSameAs(refusal);
        assertThat(System.nanoTime() - start).isGreaterThanOrEqualTo(AtomicMove.PATIENCE.toNanos());
        assertThat(attempts).hasValueGreaterThan(1);
    }

    @Test
    void otherFailuresAreReportedAtOnce() {
        for (IOException failure : new IOException[] {new NoSuchFileException("a.tmp"), new IOException("disk")}) {
            AtomicInteger attempts = new AtomicInteger();
            assertThatThrownBy(() -> AtomicMove.move(FROM, TO, true, refused(1, failure, attempts))).isSameAs(failure);
            assertThat(attempts).hasValue(1);
        }
    }

    @Test
    void anInterruptEndsTheWait() {
        IOException refusal = new AccessDeniedException("a.tmp -> a");
        AtomicInteger attempts = new AtomicInteger();
        Thread.currentThread().interrupt();
        assertThatThrownBy(() -> AtomicMove.move(FROM, TO, true, refused(9, refusal, attempts))).isSameAs(refusal);
        assertThat(Thread.interrupted()).as("the interrupt is kept").isTrue();
        assertThat(attempts).hasValue(1);
    }
}
