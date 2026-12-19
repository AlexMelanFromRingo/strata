package org.alex_melan.strata.plugin;

import java.util.Objects;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.bukkit.World;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.world.WorldInitEvent;

/**
 * Installs Strata into each selected world as it is created ({@code WorldInitEvent}: the world exists, its chunk I/O
 * has not started). If installing fails the server is stopped: a world that may hold Strata data must not open without
 * Strata (spec 5 and 6.6).
 */
final class WorldInitListener implements Listener {

    private final StrataConfig config;
    private final PaperAdapter adapter;
    private final StrataBackend backend;
    private final ServerShutdown shutdown;
    private final Logger log;

    WorldInitListener(StrataConfig config, PaperAdapter adapter, StrataBackend backend, ServerShutdown shutdown,
            Logger log) {
        this.config = Objects.requireNonNull(config, "config");
        this.adapter = Objects.requireNonNull(adapter, "adapter");
        this.backend = Objects.requireNonNull(backend, "backend");
        this.shutdown = Objects.requireNonNull(shutdown, "shutdown");
        this.log = Objects.requireNonNull(log, "log");
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onWorldInit(WorldInitEvent event) {
        handle(event.getWorld());
    }

    void handle(World world) {
        String name = world.getName();
        if (!config.appliesTo(name)) {
            log.info("World '" + name + "' is not listed in 'worlds'; Strata leaves it alone");
            return;
        }
        try {
            backend.world(world); // resolves the world's dictionaries now: a problem fails here, loudly
            adapter.install(world, backend);
            log.info("Strata (" + config.mode() + ") installed in world '" + name + "'");
        } catch (Throwable t) {
            log.log(Level.SEVERE, "Could not install Strata in world '" + name + "'", t);
            shutdown.shutdown("Strata could not be installed in world '" + name + "' (" + Quarantine.message(t)
                    + "). The world must not run without Strata, so the server stops. Check the log above; if the"
                    + " Paper build is new, update Strata");
        }
    }
}
