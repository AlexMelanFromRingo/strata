package org.alex_melan.strata.cli;

import static java.nio.file.StandardOpenOption.READ;
import static java.nio.file.StandardOpenOption.WRITE;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;
import org.alex_melan.strata.format.Links;
import org.jspecify.annotations.Nullable;

/** Small file operations the commands share. */
final class Disk {

    private Disk() {}

    private static final boolean WINDOWS =
            System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows");

    /** Forces the data of a file that someone else wrote (and may not have forced) to disk. */
    static void force(Path file) throws IOException {
        force(file, !WINDOWS);
    }

    /**
     * Forces a file through a channel with write access, or, if it cannot be written, through a read-only one.
     *
     * @param readOnlyForces whether the system flushes a file through a read-only handle. Windows does not, and Java
     *     does not say so: there a file that cannot be written is an error, because what it replaces must not go
     */
    static void force(Path file, boolean readOnlyForces) throws IOException {
        FileChannel opened;
        try {
            opened = FileChannel.open(file, READ, WRITE);
        } catch (FileSystemException e) {
            if (!readOnlyForces) {
                throw new IOException(file.getFileName() + " cannot be opened for writing (" + Text.message(e)
                        + "), which Windows needs to force it to disk", e);
            }
            opened = FileChannel.open(file, READ);
        }
        try (FileChannel channel = opened) {
            channel.force(true);
        }
    }

    /** What deletes a file (true if it was there); a test seam of the commands. */
    @FunctionalInterface
    interface Deleter {
        boolean delete(Path file) throws IOException;
    }

    /** What forces a file or a folder to disk; a test seam of the commands. */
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

    /** Deletes a file, or a folder with everything in it (links are not followed), if it exists. */
    static void deleteTree(Path path) throws IOException {
        if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS) || Links.isLink(path)) {
            Files.deleteIfExists(path);
            return;
        }
        List<Path> tree;
        try (Stream<Path> walk = Files.walk(path)) {
            tree = walk.sorted(Comparator.reverseOrder()).toList();
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
        for (Path part : tree) {
            Files.deleteIfExists(part);
        }
    }

    /**
     * Whether {@code path} is a file (links followed). Unlike {@link Files#isRegularFile}, an answer that the system
     * refuses is an error: a folder that may be listed but not entered would otherwise look empty.
     */
    static boolean isFile(Path path) throws IOException {
        BasicFileAttributes attributes = attributes(path);
        return attributes != null && attributes.isRegularFile();
    }

    /** Whether {@code path} is a folder (links followed); see {@link #isFile}. */
    static boolean isFolder(Path path) throws IOException {
        BasicFileAttributes attributes = attributes(path);
        return attributes != null && attributes.isDirectory();
    }

    /** Null if there is nothing: no such file, or a link that leads nowhere or to itself. */
    private static @Nullable BasicFileAttributes attributes(Path path) throws IOException {
        try {
            return Files.readAttributes(path, BasicFileAttributes.class);
        } catch (NoSuchFileException gone) {
            return null;
        } catch (IOException e) {
            if (!(e instanceof AccessDeniedException) && Links.isLink(path)) {
                return null;
            }
            throw e;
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
