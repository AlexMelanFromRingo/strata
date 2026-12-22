package org.alex_melan.strata.paper.v26_3;

import com.mojang.logging.LogUtils;
import io.papermc.paper.configuration.GlobalConfiguration;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import java.io.IOException;
import java.io.Serial;
import java.nio.file.Path;
import java.util.Objects;
import java.util.Optional;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.storage.RegionFile;
import net.minecraft.world.level.chunk.storage.RegionFileStorage;
import net.minecraft.world.level.chunk.storage.RegionFileVersion;
import net.minecraft.world.level.chunk.storage.RegionStorageInfo;
import org.alex_melan.strata.format.StorageType;
import org.alex_melan.strata.plugin.WorldBackend;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

/**
 * The region cache ({@code RegionFileStorage.regionCache}) of a storage Strata is installed in.
 *
 * <p>Paper 26.3 looks a region up with {@link #getAndMoveToFirst(long)} (key {@code ChunkPos.pack(regionX, regionZ)}),
 * always holding the storage's monitor: in {@code getRegionFile(ChunkPos, boolean create)} (behind
 * {@code moonrise$getRegionFileIfExists}, {@code moonrise$startWrite}/{@code moonrise$finishWrite}, {@code read},
 * {@code scanChunk} and {@code write}) and in {@code moonrise$getRegionFileIfLoaded}. A present entry is answered
 * directly; on a miss (null), Paper would answer "no region" for a lookup without {@code create} when there is no
 * {@code .mca} file (remembering it in its {@code nonExistingRegionFiles}), and otherwise evict
 * ({@code removeLast()}, closing it) and create a vanilla {@code RegionFile} on an {@code .mca} path. Here every lookup
 * is answered with {@code Optional.of(a StrataRegionFile)}, never null or empty: a region's data may be in its
 * {@code .strata} file or, in lazy mode, its {@code .mca}, so it always "exists". A miss creates the region file after
 * the same eviction (same cache size: {@code region-file-cache-size}, 256 without Paper's configuration), so Paper's
 * own creation code and its negative cache are never reached. Everything else is the plain
 * {@link Long2ObjectLinkedOpenHashMap}: Paper's {@code close()}/{@code flush()} iterate {@link #values()}.
 *
 * <p>Creating a region file opens its Strata bridge, which may fail with an {@link IOException}. The map interface
 * cannot declare it, so it is thrown undeclared: Paper's callers declare {@code throws IOException}, and Paper treats
 * an {@code IOException} as an I/O error (a failed save is kept and retried), unlike an unchecked exception.
 *
 * <p>{@code moonrise$getRegionFileIfLoaded} is no exception: the map cannot tell who asks. Paper calls it only with
 * {@code flush-regions-on-save}, right after a write to the same region, so it misses only if another thread evicted
 * the region in between. The region is then opened again to be flushed: more work than needed, but correct.
 *
 * <p>Closing the region file that is evicted to make room may fail too (its bridge writes a last checkpoint). That
 * failure belongs to the evicted region, not to the one asked for: it is logged and the lookup goes on, since Paper
 * answers a failed read by generating the chunk anew.
 */
final class StrataRegionCache extends Long2ObjectLinkedOpenHashMap<Optional<RegionFile>> {

    @Serial
    private static final long serialVersionUID = 1L;

    private static final Logger LOGGER = LogUtils.getLogger();

    /** Paper's default when its configuration is not loaded ({@code RegionFileStorage.MAX_CACHE_SIZE}). */
    static final int DEFAULT_CACHE_SIZE = 256;

    private final transient RegionFileStorage storage;
    private final transient RegionStorageInfo info;
    private final transient Path folder;
    private final boolean sync;
    private final transient RegionFileVersion version;
    private final transient WorldBackend world;
    private final StorageType type;

    /**
     * @param storage the storage whose field this cache replaces; its monitor guards creation
     * @param sync the storage's {@code sync} ({@code sync-chunk-writes}), passed to every bridge
     * @param version Strata's {@code RegionFileVersion} for this world and storage type
     */
    StrataRegionCache(RegionFileStorage storage, RegionStorageInfo info, Path folder, boolean sync,
            RegionFileVersion version, WorldBackend world, StorageType type) {
        this.storage = Objects.requireNonNull(storage, "storage");
        this.info = Objects.requireNonNull(info, "info");
        this.folder = Objects.requireNonNull(folder, "folder");
        this.sync = sync;
        this.version = Objects.requireNonNull(version, "version");
        this.world = Objects.requireNonNull(world, "world");
        this.type = Objects.requireNonNull(type, "type");
    }

    /**
     * The region file for {@code key}, moved to the front; on a miss, the least recently used one is evicted (closed)
     * if the cache is full, and a {@link StrataRegionFile} is created. Never null, never empty.
     */
    @Override
    public Optional<RegionFile> getAndMoveToFirst(long key) {
        synchronized (storage) { // Paper already holds it (re-entered); guarantees creation under it regardless
            Optional<RegionFile> existing = super.getAndMoveToFirst(key);
            if (existing != null && existing.isPresent()) {
                return existing;
            }
            if (existing != null) {
                super.remove(key); // an empty entry (Paper stores none): replaced like a miss, never answered
            }
            // RegionFileStorage.getRegionFile: if (size >= cacheSize) { evicted = removeLast(); close if present }
            if (size() >= cacheSize() && !isEmpty()) {
                Optional<RegionFile> evicted = removeLast();
                if (evicted != null && evicted.isPresent()) {
                    closeEvicted(evicted.get());
                }
            }
            try {
                Optional<RegionFile> created = Optional.of(StrataRegionFile.open(info, folder, sync, version, world,
                        type, ChunkPos.getX(key), ChunkPos.getZ(key)));
                super.putAndMoveToFirst(key, created);
                return created;
            } catch (IOException e) {
                throw sneaky(e);
            }
        }
    }

    /**
     * Closes the region file the cache just dropped (P-C1). A failure there (the bridge's last checkpoint could not be
     * written: a full disk, a quota) is logged and does not fail this lookup, which is for another region: Paper would
     * answer a failed read of that region by generating its chunk anew. The registry has given up the dropped bridge
     * already, and the next open of its file recovers what reached the disk by scanning.
     */
    private static void closeEvicted(@Nullable RegionFile evicted) {
        if (evicted == null) {
            return;
        }
        try {
            evicted.close();
        } catch (IOException | RuntimeException e) {
            LOGGER.error("Strata: closing the region file {}, which the region cache evicted, failed ({}); it is out of"
                    + " the cache all the same, its data is recovered when it is opened again, and the region that was"
                    + " asked for is opened", evicted.getPath(), e.toString(), e);
        }
    }

    private static int cacheSize() {
        @Nullable GlobalConfiguration config = GlobalConfiguration.get();
        return config == null ? DEFAULT_CACHE_SIZE : config.misc.regionFileCacheSize;
    }

    /** The storage's {@code sync-chunk-writes}, as read when Strata was installed. */
    boolean sync() {
        return sync;
    }

    StorageType type() {
        return type;
    }

    Path folder() {
        return folder;
    }

    @SuppressWarnings("unchecked")
    private static <T extends Throwable> RuntimeException sneaky(Throwable t) throws T {
        throw (T) t;
    }
}
