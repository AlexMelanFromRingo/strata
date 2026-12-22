package org.alex_melan.strata.plugin;

import java.io.IOException;
import java.nio.file.NoSuchFileException;
import java.nio.file.NotDirectoryException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;
import org.alex_melan.strata.format.StorageType;
import org.alex_melan.strata.format.container.RegionContainer;
import org.jspecify.annotations.Nullable;

/**
 * The open {@link RegionBridge}s of one world, one per region file, with reference counts. Everything that touches a
 * region while the server runs (Paper's region cache through the adapters, {@code /strata export},
 * {@code /strata verify}) goes through here, so there is never a second writable {@link RegionContainer} on a file.
 *
 * <p>Two paths that lead to the same file (a dimension folder that is a symbolic link, say) are one region: files are
 * told apart by the real path of their folder ({@link #folder}).
 *
 * <p><b>Locks.</b> Opening and the final close of a file, which may read, retire and compact it, run under the lock of
 * that file ({@link Ref}), so it is never closed by one caller while another opens it, and nobody waits for a file they
 * do not use. The registry's own lock guards only the map and the reference counts and is never held during I/O; it is
 * taken after a file's lock, never before one.
 */
final class ContainerRegistry {

    /** Opens the bridge for a file that is not open yet. */
    @FunctionalInterface
    interface Opener {
        RegionBridge open(StorageType type, Path storageDir, int regionX, int regionZ, boolean sync)
                throws IOException;
    }

    /** A region file somebody uses, or waits for; also the lock of that file. */
    private static final class Ref {
        /** Callers that have the bridge or wait for it (guarded by the registry). */
        int count;
        /** Null before it is opened and after it is closed (guarded by this object). */
        @Nullable RegionBridge bridge;
    }

    private final Opener opener;
    /** Guarded by this registry. */
    private final Map<Path, Ref> refs = new HashMap<>();
    /** Bridges open now, readable without a lock (/strata status). */
    private final AtomicInteger openCount = new AtomicInteger();

    ContainerRegistry(Opener opener) {
        this.opener = Objects.requireNonNull(opener, "opener");
    }

    /**
     * The one path a storage folder is known by: its real path (links resolved); of a folder that does not exist yet,
     * the real path of the nearest folder above it that does, and the rest.
     */
    static Path folder(Path storageDir) throws IOException {
        Path wanted = storageDir.toAbsolutePath().normalize();
        for (Path existing = wanted; existing != null; existing = existing.getParent()) {
            try {
                return existing.toRealPath().resolve(existing.relativize(wanted)).normalize();
            } catch (NoSuchFileException | NotDirectoryException e) {
                DimensionFolders.requireReachable(existing); // else a link to nowhere would pass for a new folder
            }
        }
        return wanted;
    }

    /**
     * The bridge for the file, opened if needed, with one more reference.
     *
     * @param sync whether every write is to be forced to disk before it returns; it then is, for everyone, until the
     *     file is closed
     */
    RegionBridge acquire(StorageType type, Path storageDir, int regionX, int regionZ, boolean sync)
            throws IOException {
        Path folder = folder(storageDir);
        Path key = folder.resolve(RegionContainer.fileName(regionX, regionZ));
        Ref ref;
        synchronized (this) {
            ref = refs.computeIfAbsent(key, k -> new Ref());
            ref.count++;
        }
        boolean acquired = false;
        try {
            synchronized (ref) {
                RegionBridge bridge = ref.bridge;
                if (bridge == null) {
                    bridge = opener.open(type, folder, regionX, regionZ, sync);
                    ref.bridge = bridge;
                    openCount.incrementAndGet();
                } else if (bridge.type() != type) {
                    throw new IllegalArgumentException(key + " is open as " + bridge.type() + ", not " + type);
                } else if (sync) {
                    bridge.forceWrites(); // without waiting: Paper holds the lock of the whole folder here
                }
                acquired = true;
                return bridge;
            }
        } finally {
            if (!acquired) {
                giveUp(key, ref);
            }
        }
    }

    /** The bridge with one more reference if the file is open; null (and nothing opened) if it is not. */
    @Nullable RegionBridge acquireIfOpen(Path strataFile) throws IOException {
        Path parent = Objects.requireNonNull(strataFile.toAbsolutePath().normalize().getParent());
        Path key = folder(parent).resolve(strataFile.getFileName().toString());
        Ref ref;
        synchronized (this) {
            ref = refs.get(key);
            if (ref == null) {
                return null;
            }
            ref.count++;
        }
        synchronized (ref) { // waits for an opening or a close under way
            if (ref.bridge != null) {
                return ref.bridge;
            }
        }
        giveUp(key, ref);
        return null;
    }

    /** Takes back a reference that never got a bridge. */
    private synchronized void giveUp(Path key, Ref ref) {
        if (--ref.count == 0) {
            refs.remove(key, ref);
        }
    }

    /**
     * Gives back one reference; the last one closes the bridge (the registry forgets it even if closing fails).
     *
     * @throws IllegalStateException if the bridge is not open in this registry
     */
    void release(RegionBridge bridge) throws IOException {
        Path key = bridge.file();
        Ref ref;
        synchronized (this) {
            ref = refs.get(key);
        }
        if (ref == null) {
            throw notOpen(key);
        }
        synchronized (ref) {
            if (ref.bridge != bridge) {
                throw notOpen(key);
            }
            synchronized (this) {
                if (--ref.count > 0) {
                    return; // used by others, or waited for
                }
            }
            ref.bridge = null; // whoever asks for the file from here on waits for the close, then opens it anew
            openCount.decrementAndGet();
            try {
                bridge.close();
            } finally {
                synchronized (this) {
                    if (ref.count == 0) {
                        refs.remove(key, ref);
                    }
                }
            }
        }
    }

    private static IllegalStateException notOpen(Path key) {
        return new IllegalStateException("region " + key + " is not open (released more often than acquired?)");
    }

    /** Region files open now; never waits for a lock. */
    int openCount() {
        return openCount.get();
    }

    /** Closes every open bridge regardless of references (tests, and a last resort). Returns the first failure. */
    void closeAll() throws IOException {
        List<Ref> all;
        synchronized (this) {
            all = new ArrayList<>(refs.values());
            refs.clear();
        }
        IOException first = null;
        for (Ref ref : all) {
            synchronized (ref) {
                RegionBridge bridge = ref.bridge;
                if (bridge == null) {
                    continue;
                }
                ref.bridge = null;
                openCount.decrementAndGet();
                try {
                    bridge.close();
                } catch (IOException e) {
                    if (first == null) {
                        first = e;
                    } else {
                        first.addSuppressed(e);
                    }
                }
            }
        }
        if (first != null) {
            throw first;
        }
    }
}
