package org.alex_melan.strata.plugin;

import java.io.IOException;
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
 * <p>Opening and the final close happen under the registry's lock, so a file is never being closed by one caller while
 * another opens it again.
 */
final class ContainerRegistry {

    /** Opens the bridge for a file that is not open yet. */
    @FunctionalInterface
    interface Opener {
        RegionBridge open(StorageType type, Path storageDir, int regionX, int regionZ, boolean sync)
                throws IOException;
    }

    private static final class Ref {
        final RegionBridge bridge;
        int count;

        Ref(RegionBridge bridge) {
            this.bridge = bridge;
        }
    }

    private final Opener opener;
    private final Map<Path, Ref> open = new HashMap<>();
    /** {@code open.size()}, readable without the lock: a close or compaction may hold it for long (/strata status). */
    private final AtomicInteger openCount = new AtomicInteger();

    ContainerRegistry(Opener opener) {
        this.opener = Objects.requireNonNull(opener, "opener");
    }

    /** The key of a region file: its absolute, normalized path. */
    static Path key(Path storageDir, int regionX, int regionZ) {
        return storageDir.toAbsolutePath().normalize().resolve(RegionContainer.fileName(regionX, regionZ));
    }

    /**
     * The bridge for the file, opened if needed, with one more reference. A bridge that is already open keeps the
     * {@code sync} setting it was opened with.
     */
    synchronized RegionBridge acquire(StorageType type, Path storageDir, int regionX, int regionZ, boolean sync)
            throws IOException {
        Path key = key(storageDir, regionX, regionZ);
        Ref ref = open.get(key);
        if (ref == null) {
            ref = new Ref(opener.open(type, storageDir, regionX, regionZ, sync));
            open.put(key, ref);
            openCount.set(open.size());
        } else if (ref.bridge.type() != type) {
            throw new IllegalArgumentException(key + " is open as " + ref.bridge.type() + ", not " + type);
        }
        ref.count++;
        return ref.bridge;
    }

    /** The bridge with one more reference if the file is open; null (and nothing opened) if it is not. */
    synchronized @Nullable RegionBridge acquireIfOpen(Path strataFile) {
        Ref ref = open.get(strataFile.toAbsolutePath().normalize());
        if (ref == null) {
            return null;
        }
        ref.count++;
        return ref.bridge;
    }

    /**
     * Gives back one reference; the last one closes the bridge (the registry forgets it even if closing fails).
     *
     * @throws IllegalStateException if the bridge is not open in this registry
     */
    synchronized void release(RegionBridge bridge) throws IOException {
        Path key = bridge.file();
        Ref ref = open.get(key);
        if (ref == null || ref.bridge != bridge) {
            throw new IllegalStateException("region " + key + " is not open (released more often than acquired?)");
        }
        if (--ref.count > 0) {
            return;
        }
        open.remove(key);
        openCount.set(open.size());
        bridge.close();
    }

    /** Region files open now; never waits for the registry's lock. */
    int openCount() {
        return openCount.get();
    }

    /** Closes every open bridge regardless of references (tests, and a last resort). Returns the first failure. */
    synchronized void closeAll() throws IOException {
        List<Ref> refs = new ArrayList<>(open.values());
        open.clear();
        openCount.set(0);
        IOException first = null;
        for (Ref ref : refs) {
            try {
                ref.bridge.close();
            } catch (IOException e) {
                if (first == null) {
                    first = e;
                } else {
                    first.addSuppressed(e);
                }
            }
        }
        if (first != null) {
            throw first;
        }
    }
}
