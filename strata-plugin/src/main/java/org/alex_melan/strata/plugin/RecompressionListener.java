package org.alex_melan.strata.plugin;

import java.util.Objects;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.server.ServerLoadEvent;
import org.bukkit.event.world.WorldUnloadEvent;

/** Starts the {@link Recompressor} when the server has started, and keeps it out of worlds that are unloaded. */
final class RecompressionListener implements Listener {

    private final Recompressor recompressor;

    RecompressionListener(Recompressor recompressor) {
        this.recompressor = Objects.requireNonNull(recompressor, "recompressor");
    }

    @EventHandler
    public void onServerLoad(ServerLoadEvent event) {
        recompressor.start();
    }

    /** Whoever unloads a world may delete its folder right afterwards. */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onWorldUnload(WorldUnloadEvent event) {
        recompressor.remove(event.getWorld().getWorldPath());
    }
}
