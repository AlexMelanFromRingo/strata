package org.alex_melan.strata.format.testutil;

import java.io.File;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.concurrent.Executor;
import org.junit.jupiter.api.Assumptions;

/** What tests do to files and threads that not every platform, or not every user, can do. */
public final class TestFiles {

    /**
     * One daemon thread per task. The common pool of {@code CompletableFuture} has a single thread on a machine with two
     * cores, so there a task that waits for another one would wait for ever.
     */
    public static final Executor OWN_THREAD = task -> Thread.ofPlatform().daemon().start(task);

    private TestFiles() {}

    /** Whether files have POSIX permissions here; on Windows they have not. */
    public static boolean posix(Path path) {
        return path.getFileSystem().supportedFileAttributeViews().contains("posix");
    }

    /** Skips the test where files have no POSIX permissions. */
    public static void assumePosix(Path path) {
        Assumptions.assumeTrue(posix(path), "needs POSIX permissions");
    }

    /** Makes {@code folder} unreadable; false where permissions do not apply (not POSIX, or running as root). */
    public static boolean lockOut(Path folder) throws IOException {
        if (!posix(folder)) {
            return false;
        }
        Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString("---------"));
        return !Files.isReadable(folder);
    }

    /** Undoes {@link #lockOut}, also where that did nothing. */
    public static void unlock(Path folder) throws IOException {
        if (posix(folder)) {
            Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString("rwx------"));
        }
    }

    /**
     * Creates a symbolic link to a folder. Windows allows that to administrators and in the developer mode only; anyone
     * may create a junction, which leads to a folder in the same way. Skips the test where neither is possible.
     */
    public static Path link(Path link, Path target) {
        try {
            return Files.createSymbolicLink(link, target);
        } catch (UnsupportedOperationException | IOException e) {
            if (File.separatorChar == '\\' && junction(link, target)) {
                return link;
            }
            return Assumptions.abort("symbolic links are not available here: " + e);
        }
    }

    private static boolean junction(Path link, Path target) {
        try {
            Process mklink = new ProcessBuilder("cmd.exe", "/c", "mklink", "/J", link.toString(), target.toString())
                    .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            return mklink.waitFor() == 0;
        } catch (IOException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /**
     * Opens a channel on {@code folder}, so that a test can make its {@code force} fail. Windows has no such channels:
     * there it is one on an empty file.
     */
    public static FileChannel openFolder(Path folder, OpenOption... options) throws IOException {
        try {
            return FileChannel.open(folder, options);
        } catch (AccessDeniedException e) {
            return FileChannel.open(Files.createTempFile("folder", null), StandardOpenOption.WRITE,
                    StandardOpenOption.DELETE_ON_CLOSE);
        }
    }
}
