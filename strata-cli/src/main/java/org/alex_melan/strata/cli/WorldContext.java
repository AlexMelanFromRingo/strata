package org.alex_melan.strata.cli;

import static java.nio.file.StandardOpenOption.READ;

import java.io.IOException;
import java.io.PrintWriter;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.alex_melan.strata.cli.WorldScanner.StorageDir;
import org.alex_melan.strata.format.StorageType;
import org.alex_melan.strata.format.codec.ZstdDictionary;
import org.alex_melan.strata.format.dict.DictionaryStore;

/** What one command run knows about its world: where it is, its storage folders, its dictionaries, where to print. */
final class WorldContext {

    private final Path root;
    private final List<StorageDir> storageDirs;
    private final DictionaryStore dictionaries;
    private final PrintWriter out;
    private final Reporter reporter;
    /** The default dictionary of each storage type, resolved once per run: {@code defaultFor} re-reads its files. */
    private final Map<StorageType, Object> defaults = new EnumMap<>(StorageType.class);

    private WorldContext(Path root, List<StorageDir> storageDirs, PrintWriter out, PrintWriter err) {
        this.root = root;
        this.storageDirs = storageDirs;
        this.dictionaries = DictionaryStore.forWorld(root);
        this.out = out;
        this.reporter = new Reporter(err);
    }

    static WorldContext open(Path world, PrintWriter out, PrintWriter err) throws IOException {
        Path root = world.toAbsolutePath().normalize();
        return new WorldContext(root, WorldScanner.scan(root), out, err);
    }

    Path root() {
        return root;
    }

    List<StorageDir> storageDirs() {
        return storageDirs;
    }

    /** The world's dictionaries; also the resolver that decoding needs. */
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
