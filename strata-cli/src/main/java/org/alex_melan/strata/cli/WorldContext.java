package org.alex_melan.strata.cli;

import static java.nio.file.StandardOpenOption.CREATE_NEW;
import static java.nio.file.StandardOpenOption.READ;
import static java.nio.file.StandardOpenOption.WRITE;

import java.io.IOException;
import java.io.PrintWriter;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.alex_melan.strata.cli.WorldScanner.StorageDir;
import org.alex_melan.strata.format.StorageType;
import org.alex_melan.strata.format.anvil.AnvilRegionReader;
import org.alex_melan.strata.format.codec.ZstdDictionary;
import org.alex_melan.strata.format.dict.DictionaryStore;

/**
 * What one command run knows about its world: where it is, its storage folders, its dictionaries, where to print.
 * Several threads may read regions with it at a time.
 */
final class WorldContext {

    private final Path root;
    private final WorldScanner.Scan scan;
    private final DictionaryStore dictionaries;
    private final PrintWriter out;
    private final Reporter reporter;
    /** The default dictionary of each storage type, resolved once per run: {@code defaultFor} re-reads its files. */
    private final Map<StorageType, Object> defaults = new EnumMap<>(StorageType.class);
    /** The {@code .mca} files whose header turned out to be damaged while their chunks were read (R24). */
    private final Set<Path> damagedHeaders = ConcurrentHashMap.newKeySet();

    private final ExternalFiles externalFiles = new ExternalFiles();

    private WorldContext(Path root, WorldScanner.Scan scan, PrintWriter out, PrintWriter err) {
        this.root = root;
        this.scan = scan;
        this.out = out;
        this.reporter = new Reporter(err);
        this.dictionaries = DictionaryStore.forWorldReporting(root, reporter::warningOnce);
    }

    static WorldContext open(Path world, PrintWriter out, PrintWriter err) throws IOException {
        Path root = world.toAbsolutePath().normalize();
        return new WorldContext(root, WorldScanner.scan(root), out, err);
    }

    Path root() {
        return root;
    }

    List<StorageDir> storageDirs() {
        return scan.storageDirs();
    }

    /**
     * Reports the folders of the world that could not be searched: an error where a server keeps regions (they are
     * missing from what the command does), a warning elsewhere.
     */
    void reportUnreadableFolders() {
        for (WorldScanner.Unreadable folder : scan.unreadable()) {
            String line = label(folder.dir()) + ": cannot be read (" + Text.message(folder.why()) + "), so ";
            if (folder.mayHoldRegions()) {
                reporter.error(line + "the regions in it, if any, are left out");
            } else {
                reporter.warning(line + "it was not searched for region files; a server keeps none there");
            }
        }
    }

    /**
     * Removes what interrupted runs left in the storage folders ({@link WorldScanner#temporaryFiles}). Only for a
     * command that holds the lock of the world: a running plugin may be compacting.
     */
    void removeTemporaryFiles() {
        int removed = 0;
        for (StorageDir storage : storageDirs()) {
            try {
                for (Path file : WorldScanner.temporaryFiles(storage)) {
                    try {
                        Disk.deleteTree(file);
                        removed++;
                    } catch (IOException e) {
                        reporter.warning(label(file) + ": left by an interrupted run, and it cannot be removed: "
                                + Text.message(e));
                    }
                }
            } catch (IOException e) {
                // the command reports a folder that it cannot list
            }
        }
        if (removed > 0) {
            out.println("info: removed " + removed + " temporary files that interrupted runs had left");
        }
    }

    /** The {@code .mcc} files of the region whose {@code .mca} is (or would be) {@code mca} ({@link ExternalFiles}). */
    List<Path> externalFiles(Path mca) throws IOException {
        return externalFiles.of(mca);
    }

    /** How often {@link #externalFiles} has listed a folder. */
    int externalFileListings() {
        return externalFiles.listings();
    }

    /**
     * The world's dictionaries; also the resolver that decoding needs. If a chunk needs a dictionary of which the world
     * has no intact copy, but Strata a bundled one, it is decoded with that and a warning says so once.
     */
    DictionaryStore dictionaries() {
        return dictionaries;
    }

    PrintWriter out() {
        return out;
    }

    Reporter reporter() {
        return reporter;
    }

    /** {@code path} as it is shown to the user: relative to the world folder, with forward slashes. */
    String label(Path path) {
        Path absolute = path.toAbsolutePath().normalize();
        if (!absolute.startsWith(root)) {
            return absolute.toString();
        }
        return root.relativize(absolute).toString().replace('\\', '/');
    }

    /**
     * The dictionary new chunks of this storage type are encoded with, empty if the world has none. Resolved on the
     * first call and kept; a failure is kept too and thrown again, so a broken dictionary file is not read over and
     * over for every region.
     */
    Optional<ZstdDictionary> defaultDictionary(StorageType type) throws IOException {
        Object cached = defaults.get(type);
        if (cached == null) {
            try {
                cached = dictionaries.defaultFor(type);
            } catch (IOException e) {
                cached = e;
            }
            defaults.put(type, cached);
        }
        if (cached instanceof IOException failure) {
            throw failure;
        }
        @SuppressWarnings("unchecked")
        Optional<ZstdDictionary> dictionary = (Optional<ZstdDictionary>) cached;
        return dictionary;
    }

    // ---- an .mca with a damaged header (ruling R24) ----------------------------------------------------------------

    /**
     * The header of an {@code .mca} turned out to be damaged in the middle of the work on its region: which chunks the
     * region has is not what the header said. Thrown once per file; {@link #startingOver} handles it.
     */
    static final class HeaderDamagedException extends IOException {
        private static final long serialVersionUID = 1L;

        HeaderDamagedException(String message) {
            super(message);
        }
    }

    /** What a command does with one region; {@link #startingOver} may run it twice. */
    @FunctionalInterface
    interface RegionWork<T> {
        T run() throws IOException;
    }

    /**
     * Opens an {@code .mca} for reading. If its header is damaged, and that is known by now, the chunks are located by
     * reading the whole file, and a warning says so once.
     */
    AnvilRegionReader openMca(Path mca) throws IOException {
        AnvilRegionReader reader =
                damagedHeaders.contains(mca) ? AnvilRegionReader.openLocatingChunks(mca) : AnvilRegionReader.open(mca);
        reader.headerWarning().ifPresent(warning -> warnOfDamagedHeader(mca, warning));
        return reader;
    }

    /** Notes that the header of {@code mca} is damaged, so that the next {@link #openMca} does not use it. */
    HeaderDamagedException headerDamaged(Path mca, String warning) {
        warnOfDamagedHeader(mca, warning);
        return new HeaderDamagedException(label(mca) + ": the header is damaged");
    }

    private void warnOfDamagedHeader(Path mca, String warning) {
        if (damagedHeaders.add(mca)) {
            reporter.warning(warning.replace(String.valueOf(mca), label(mca)));
        }
    }

    /**
     * Runs the work on one region, and runs it again from the start if the header of its {@code .mca} turned out to be
     * damaged on the way. The work must not have changed anything in the world before it has read every chunk.
     */
    <T> T startingOver(RegionWork<T> work) throws IOException {
        try {
            return work.run();
        } catch (HeaderDamagedException e) {
            return work.run(); // openMca knows the file now
        }
    }

    /** The world is in use by another process (a running server); the message says so. */
    static final class InUseException extends Exception {
        private static final long serialVersionUID = 1L;

        InUseException(String message) {
            super(message);
        }
    }

    /**
     * Locks {@code session.lock} exclusively for a command that changes the world, for as long as the returned handle
     * is open: Minecraft locks the same file when it opens the world and refuses to start if it cannot, so no server
     * can start on the world while the command replaces its files (a server that wrote to a file the command then
     * replaced would lose those writes). A missing file is created for the run, and deleted again (while still locked)
     * when the handle is closed. Where the file system has no locks, or the file cannot be opened for writing, the
     * world is only checked as by {@link #inUse()}.
     *
     * @throws InUseException if another process (or this one) holds the lock: a server is running on the world
     */
    AutoCloseable lockForChanges() throws InUseException {
        Path lock = root.resolve("session.lock");
        String message = "the world is in use: " + label(lock) + " is locked by another process";
        FileChannel channel;
        boolean created;
        try {
            try {
                channel = FileChannel.open(lock, CREATE_NEW, WRITE);
                created = true;
            } catch (FileAlreadyExistsException exists) {
                channel = FileChannel.open(lock, WRITE);
                created = false;
            }
        } catch (IOException e) {
            Optional<String> inUse = inUse(); // e.g. a read-only file: at least look
            if (inUse.isPresent()) {
                throw new InUseException(inUse.get());
            }
            return () -> {};
        }
        FileChannel open = channel;
        boolean ours = created;
        try {
            FileLock held = open.tryLock();
            if (held == null) {
                throw new InUseException(message);
            }
            return () -> {
                try {
                    if (ours) {
                        Files.deleteIfExists(lock); // still locked: no server can have started on it meanwhile
                    }
                } catch (IOException e) {
                    // an empty session.lock is harmless: Minecraft creates one in every world
                } finally {
                    try {
                        held.release();
                    } finally {
                        open.close();
                    }
                }
            };
        } catch (OverlappingFileLockException e) {
            closeQuietly(channel);
            throw new InUseException(message); // locked by this very process
        } catch (InUseException e) {
            closeQuietly(channel);
            throw e;
        } catch (IOException e) {
            closeQuietly(channel);
            return () -> {}; // a file system without locks: nothing to go by
        }
    }

    private static void closeQuietly(FileChannel channel) {
        try {
            channel.close();
        } catch (IOException e) {
            // nothing was written through it
        }
    }

    /**
     * Whether a running server holds the world: Minecraft keeps {@code session.lock} locked for as long as it runs.
     * Converting under a server would lose whatever it writes afterwards to the files that were just replaced, and
     * reading what it is writing may report damage that is only a write in progress.
     *
     * @return what to tell the user, or empty if the world is free (or the file system cannot tell)
     */
    Optional<String> inUse() {
        Path lock = root.resolve("session.lock");
        if (!Files.isRegularFile(lock)) {
            return Optional.empty();
        }
        String message = "the world is in use: " + label(lock) + " is locked by another process";
        try (FileChannel channel = FileChannel.open(lock, READ);
                FileLock held = channel.tryLock(0, Long.MAX_VALUE, true)) {
            return held == null ? Optional.of(message) : Optional.empty();
        } catch (OverlappingFileLockException e) {
            return Optional.of(message); // locked by this very process
        } catch (IOException e) {
            return Optional.empty(); // a file system without locks: nothing to go by
        }
    }
}
