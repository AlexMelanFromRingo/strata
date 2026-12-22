package org.alex_melan.strata.cli;

import static java.nio.file.StandardOpenOption.READ;
import static java.nio.file.StandardOpenOption.WRITE;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.stream.Stream;

/** Small file operations the commands share. */
final class Disk {

    private Disk() {}

    /** Makes a rename or a new file in {@code dir} durable. Best effort: not every platform can open a folder. */
    static void syncDirectory(Path dir) {
        try (FileChannel channel = FileChannel.open(dir, READ)) {
            channel.force(true);
        } catch (IOException | UnsupportedOperationException e) {
            // not supported here; the file data itself was forced before the rename
        }
    }

    /** Forces the data of a file that someone else wrote (and may not have forced) to disk. */
    static void force(Path file) throws IOException {
        // Opened for writing where that is allowed: on Windows FlushFileBuffers needs a handle with write access and
        // does nothing for a read-only one. A file that cannot be written is forced through a read-only channel.
        try (FileChannel channel = open(file)) {
            channel.force(true);
        }
    }

    private static FileChannel open(Path file) throws IOException {
        try {
            return FileChannel.open(file, READ, WRITE);
        } catch (FileSystemException e) {
            return FileChannel.open(file, READ);
        }
    }

    /** What deletes a file (true if it was there); a test seam of the commands. */
    @FunctionalInterface
    interface Deleter {
        boolean delete(Path file) throws IOException;
    }

    /** What forces a file to disk; a test seam of the commands. */
    @FunctionalInterface
    interface FileSync {
        void force(Path file) throws IOException;
    }

    /**
     * A fingerprint of a file as it is now (size and modification time), to see whether anyone wrote to it since:
     * {@code null} if there is no such file.
     */
    static String stamp(Path file) throws IOException {
        if (!Files.exists(file)) {
            return null;
        }
        return Files.size(file) + "@" + Files.getLastModifiedTime(file).toMillis();
    }

    /** Deletes a file that a failed operation leaves behind; a failure to delete is attached to {@code primary}. */
    static void deleteQuietly(Path file, Throwable primary) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            primary.addSuppressed(e);
        }
    }

    /** Deletes a folder with everything in it; a failure to delete is attached to {@code primary}. */
    static void deleteTreeQuietly(Path folder, Throwable primary) {
        if (!Files.isDirectory(folder)) {
            deleteQuietly(folder, primary);
            return;
        }
        try (Stream<Path> walk = Files.walk(folder)) {
            for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
                deleteQuietly(path, primary);
            }
        } catch (IOException e) {
            primary.addSuppressed(e);
        }
    }

    /** Closes after a failure; a failure to close is attached to {@code primary}. */
    static void closeQuietly(AutoCloseable closeable, Throwable primary) {
        try {
            closeable.close();
        } catch (Exception e) {
            primary.addSuppressed(e);
        }
    }
}
