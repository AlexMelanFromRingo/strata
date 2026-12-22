package org.alex_melan.strata.format;

import static java.nio.file.StandardOpenOption.READ;

import java.io.IOException;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.FileChannel;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Makes changes to a folder (a new file, a rename, a deletion) durable. Forcing a file writes its content; that the
 * folder has an entry for it, or no longer has one, reaches the disk only when the folder itself is forced.
 *
 * <p>Not every platform can do that: Windows opens no channel on a folder, and some file systems answer {@code EINVAL}.
 * There the change is as durable as the platform makes it, and nothing is thrown. An error of the disk is something
 * else (the change may be lost with the next power failure), and callers must not go on as if it had not happened. The
 * two are told apart cautiously, since taking an unsupported operation for a failure would make every write on such a
 * file system fail: only a message known to stand for a disk error, or a failure for a folder that this process has
 * forced before, counts as one.
 */
public final class FolderSync {

    /** Opens the channel on a folder; {@code FileChannel::open} except in tests. */
    @FunctionalInterface
    public interface Opener {
        FileChannel open(Path p, OpenOption... o) throws IOException;
    }

    /** What {@code strerror} says for EIO, ENOSPC, EDQUOT, EROFS and ESTALE, in lower case. */
    private static final List<String> DISK_ERRORS = List.of("input/output error", "no space left on device",
            "quota exceeded", "read-only file system", "stale file handle");
    /** Folders that were forced successfully: there the platform can do it. One entry per storage folder used. */
    private static final Set<Path> FORCED = ConcurrentHashMap.newKeySet();

    private FolderSync() {}

    /**
     * Forces {@code folder} to disk, if the platform can do that.
     *
     * @throws IOException if the platform can, but it failed, or the thread is interrupted
     */
    public static void force(Path folder) throws IOException {
        force(folder, FileChannel::open);
    }

    /** Like the other one, for the folder that holds {@code file}. */
    public static void forceEntryOf(Path file) throws IOException {
        forceEntryOf(file, FileChannel::open);
    }

    public static void forceEntryOf(Path file, Opener opener) throws IOException {
        Path folder = file.toAbsolutePath().getParent();
        if (folder != null) {
            force(folder, opener);
        }
    }

    private static void force(Path folder, Opener opener) throws IOException {
        Path key = folder.toAbsolutePath().normalize();
        FileChannel ch;
        try {
            ch = opener.open(folder, READ);
        } catch (IOException | UnsupportedOperationException e) {
            return; // Windows, or a folder this process may write but not read
        }
        try (ch) {
            ch.force(true);
        } catch (ClosedChannelException e) { // an interrupt
            throw e;
        } catch (IOException e) {
            String message = String.valueOf(e.getMessage()).toLowerCase(Locale.ROOT);
            if (FORCED.contains(key) || DISK_ERRORS.stream().anyMatch(message::contains)) {
                throw new IOException("cannot force the folder " + folder + " to disk: " + e.getMessage(), e);
            }
            return;
        }
        FORCED.add(key);
    }
}
