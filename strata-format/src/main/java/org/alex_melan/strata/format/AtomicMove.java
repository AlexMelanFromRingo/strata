package org.alex_melan.strata.format;

import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;

import java.io.File;
import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

/**
 * Puts a finished file in the place of another one, or where there is none yet, in one step.
 *
 * <p>Windows refuses that while any process has one of the two files open. Virus scanners, indexers and backup programs
 * open whatever has just been written, for some milliseconds; so there the move is tried again for a moment before it
 * counts as failed. Elsewhere open files do not matter, and a refusal is final.
 */
public final class AtomicMove {

    /**
     * How long a refused move is tried again; the caller may hold up a region meanwhile. Measured on a busy Windows 11,
     * with four threads that replace and read the same file without a break: 0.2 s at worst with pauses of 1 ms, 0.5 s
     * with pauses of 10 ms.
     */
    static final Duration PATIENCE = Duration.ofSeconds(1);
    private static final long PAUSE_MILLIS = 1;
    private static final boolean WINDOWS = File.separatorChar == '\\';

    @FunctionalInterface
    interface Mover {
        void move(Path from, Path to) throws IOException;
    }

    private AtomicMove() {}

    /**
     * Moves {@code from} to {@code to}, which is replaced if it exists.
     *
     * @throws IOException if that is not possible; neither file has changed then
     */
    public static void move(Path from, Path to) throws IOException {
        move(from, to, WINDOWS, (f, t) -> Files.move(f, t, ATOMIC_MOVE, REPLACE_EXISTING));
    }

    static void move(Path from, Path to, boolean windows, Mover mover) throws IOException {
        long start = System.nanoTime();
        while (true) {
            try {
                mover.move(from, to);
                return;
            } catch (FileSystemException e) {
                if (!windows || !mayBeInUse(e) || System.nanoTime() - start >= PATIENCE.toNanos()) {
                    throw e;
                }
                try {
                    Thread.sleep(PAUSE_MILLIS);
                } catch (InterruptedException interrupt) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
    }

    /** "Access denied" and "used by another process"; the latter has no class of its own, only a message. */
    private static boolean mayBeInUse(FileSystemException e) {
        return e instanceof AccessDeniedException || e.getClass() == FileSystemException.class;
    }
}
