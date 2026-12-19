package org.alex_melan.strata.cli;

import static java.nio.file.StandardOpenOption.READ;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;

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

    /** Deletes a file that a failed operation leaves behind; a failure to delete is attached to {@code primary}. */
    static void deleteQuietly(Path file, Throwable primary) {
        try {
            Files.deleteIfExists(file);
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
