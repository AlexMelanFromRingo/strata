package org.alex_melan.strata.plugin;

import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.bukkit.World;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.world.ChunkLoadEvent;

/** Counts chunks that Paper generated ({@code ChunkLoadEvent#isNewChunk}) for {@code /strata status}. */
final class ChunkGenerationListener implements Listener {

    private final StrataBackend backend;
    /** Per world: its counters, or empty for a world Strata is not installed in (looked up once, not per chunk). */
    private final Map<UUID, Optional<WorldMetrics>> metrics = new ConcurrentHashMap<>();

    ChunkGenerationListener(StrataBackend backend) {
        this.backend = Objects.requireNonNull(backend, "backend");
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onChunkLoad(ChunkLoadEvent event) {
        if (!event.isNewChunk()) {
            return;
        }
        World world = event.getWorld();
        // Strata is installed at WorldInitEvent, before the world's first chunk loads, so the answer does not change.
        metrics.computeIfAbsent(world.getUID(), id -> backend
                        .existingWorld(StrataBackend.worldRootOf(world.getWorldPath()))
                        .map(WorldBackend::metrics))
                .ifPresent(WorldMetrics::recordGenerated);
    }
}
