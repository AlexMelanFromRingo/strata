package org.alex_melan.strata.plugin;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;
import java.util.logging.Logger;
import org.bukkit.World;

/**
 * Strata on this server: the configuration and one {@link WorldBackend} per world folder (controller ruling R2). This
 * is what the Paper adapters get in {@link PaperAdapter#install}. Thread-safe.
 */
public final class StrataBackend {

    private final StrataConfig config;
    private final Logger log;
    private final ServerShutdown shutdown;
    private final LongSupplier clock;
    private final Map<Path, WorldBackend> worlds = new ConcurrentHashMap<>();

    /**
     * @param shutdown how to stop the server ({@code on-corrupt-chunk: shutdown})
     */
    public StrataBackend(StrataConfig config, Logger log, ServerShutdown shutdown) {
        this(config, log, shutdown, () -> System.currentTimeMillis() / 1000);
    }

    StrataBackend(StrataConfig config, Logger log, ServerShutdown shutdown, LongSupplier clock) {
        this.config = Objects.requireNonNull(config, "config");
        this.log = Objects.requireNonNull(log, "log");
        this.shutdown = Objects.requireNonNull(shutdown, "shutdown");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    public StrataConfig config() {
        return config;
    }

    public Mode mode() {
        return config.mode();
    }

    /**
     * The backend of the world whose folder (with {@code level.dat}) is {@code worldRoot}; created on first use, then
     * the same instance for any spelling of the path.
     *
     * @throws IOException if the world's default dictionaries cannot be resolved (see {@link WorldBackend})
     */
    public WorldBackend world(Path worldRoot) throws IOException {
        Path key = worldRoot.toAbsolutePath().normalize();
        WorldBackend existing = worlds.get(key);
        if (existing != null) {
            return existing;
        }
        synchronized (worlds) {
            existing = worlds.get(key);
            if (existing == null) {
                existing = new WorldBackend(key, config, log, shutdown, clock);
                worlds.put(key, existing);
            }
            return existing;
        }
    }

    /** The backend of a Bukkit world: {@link #world(Path)} of {@link #worldRootOf} its dimension folder. */
    public WorldBackend world(World world) throws IOException {
        return world(worldRootOf(world.getWorldPath()));
    }

    /** The backend of the world, if one was created. */
    public Optional<WorldBackend> existingWorld(Path worldRoot) {
        return Optional.ofNullable(worlds.get(worldRoot.toAbsolutePath().normalize()));
    }

    /** All world backends created so far. */
    public List<WorldBackend> worlds() {
        return new ArrayList<>(worlds.values());
    }

    /**
     * The world folder a dimension folder belongs to: the nearest of {@code folder} and its ancestors that holds
     * {@code level.dat}; failing that (a world so new that {@code level.dat} is not written yet), the nearest that holds
     * {@code session.lock}, which the server creates when it opens a world; failing that, {@code folder} itself.
     */
    public static Path worldRootOf(Path folder) {
        Path start = folder.toAbsolutePath().normalize();
        for (String marker : new String[] {"level.dat", "session.lock"}) {
            for (Path p = start; p != null; p = p.getParent()) {
                if (Files.isRegularFile(p.resolve(marker))) {
                    return p;
                }
            }
        }
        return start;
    }
}
