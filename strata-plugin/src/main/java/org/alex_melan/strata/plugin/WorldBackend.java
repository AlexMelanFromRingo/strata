package org.alex_melan.strata.plugin;

import java.io.IOException;
import java.nio.file.Path;
import java.util.EnumMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.LongSupplier;
import java.util.logging.Logger;
import org.alex_melan.strata.format.StorageType;
import org.alex_melan.strata.format.codec.ZstdDictionary;
import org.alex_melan.strata.format.dict.DictionaryStore;
import org.jspecify.annotations.Nullable;

/**
 * Strata for one world (one folder with {@code level.dat}, all its dimensions): its dictionaries, encoders, open
 * regions, quarantine and counters (controller ruling R2). Obtained from {@link StrataBackend#world}.
 *
 * <p>The default dictionary of each storage type is resolved once, when the backend is created (which copies a bundled
 * dictionary into the world if needed); {@link DictionaryStore#defaultFor} re-reads files and must not run per chunk.
 * The store restores bundled dictionaries ({@link DictionaryStore#forWorldRestoringBundled}): one that chunks need and
 * that the world lacks, or whose world copy is damaged, is written back into {@code <world>/strata/dicts/} with a
 * warning (ruling R25), so that the world stays self-contained.
 */
public final class WorldBackend {

    private final Path root;
    private final StrataConfig config;
    private final DictionaryStore dictionaries;
    private final WorldMetrics metrics = new WorldMetrics();
    private final Map<StorageType, ChunkEncoder> encoders = new EnumMap<>(StorageType.class);
    private final Quarantine quarantine;
    private final ContainerRegistry registry;
    private final RegionBridge.Context context;

    /**
     * @param root the world folder that holds {@code level.dat}
     * @param clock seconds since the epoch, for record timestamps and quarantine file names
     * @throws IOException if a default dictionary cannot be resolved (a malformed {@code default.properties}, a
     *     missing or damaged dictionary): the world must not run with an encoder that cannot be trusted
     */
    WorldBackend(Path root, StrataConfig config, Logger log, ServerShutdown shutdown, LongSupplier clock)
            throws IOException {
        this.root = root.toAbsolutePath().normalize();
        this.config = Objects.requireNonNull(config, "config");
        // R25: a bundled dictionary that has to stand in for a missing or damaged world copy is written back
        this.dictionaries = DictionaryStore.forWorldRestoringBundled(this.root, log::warning);
        for (StorageType type : StorageType.values()) {
            @Nullable ZstdDictionary dict = dictionaries.defaultFor(type).orElse(null);
            encoders.put(type, new ChunkEncoder(type, config.zstdLevel(), dict, config.verifyWrites(), metrics));
        }
        this.quarantine = new Quarantine(this.root, config.onCorruptChunk(), shutdown, metrics, clock, log);
        this.context = new RegionBridge.Context(ContainerRegistry.folder(this.root), config.mode(), config, dictionaries, metrics, quarantine,
                clock, log, java.util.concurrent.ConcurrentHashMap.newKeySet());
        this.registry = new ContainerRegistry((type, dir, x, z, sync) ->
                RegionBridge.open(context, type, encoders.get(type), dir, x, z, sync));
    }

    /** The world folder (absolute, normalized). */
    public Path root() {
        return root;
    }

    public Mode mode() {
        return config.mode();
    }

    /** The encoder for a storage type: the configured zstd level and the world's default dictionary for the type. */
    public ChunkEncoder encoder(StorageType type) {
        return Objects.requireNonNull(encoders.get(type));
    }

    /**
     * The bridge for region {@code (regionX, regionZ)} of {@code storageDir} (e.g. {@code <world>/region} or
     * {@code <world>/dimensions/minecraft/the_nether/entities}), shared with everyone else who uses that file; give it
     * back with {@link #release}.
     *
     * @param sync whether every write is to be forced to disk before it returns; it then is, for everyone, until the file
     *     is closed
     */
    public RegionBridge acquire(StorageType type, Path storageDir, int regionX, int regionZ, boolean sync)
            throws IOException {
        return registry.acquire(type, storageDir, regionX, regionZ, sync);
    }

    /** Gives back a bridge from {@link #acquire}; the last release closes it. */
    public void release(RegionBridge bridge) throws IOException {
        registry.release(bridge);
    }

    public DictionaryStore dictionaries() {
        return dictionaries;
    }

    public WorldMetrics metrics() {
        return metrics;
    }

    /** Region files currently open. */
    public int openRegions() {
        return registry.openCount();
    }

    /** The bridge of a file with one more reference if it is open, else null; release it when done. */
    @Nullable RegionBridge acquireIfOpen(Path strataFile) throws IOException {
        return registry.acquireIfOpen(strataFile);
    }

    RegionBridge.Context context() {
        return context;
    }

    Quarantine quarantine() {
        return quarantine;
    }

    /** Closes every open region regardless of references: for tests (Paper closes its regions itself). */
    void closeAll() throws IOException {
        registry.closeAll();
    }
}
