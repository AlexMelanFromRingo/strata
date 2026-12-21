package org.alex_melan.strata.plugin;

import java.io.IOException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.Objects;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.alex_melan.strata.format.guard.WorldGuard;
import org.bukkit.World;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.world.WorldInitEvent;
import org.jspecify.annotations.Nullable;

/**
 * Installs Strata into each selected world as it is created ({@code WorldInitEvent}: the world exists, its chunk I/O
 * has not started), and keeps its world folder armed against servers without Strata ({@link GuardKeeper}, spec 6.6).
 * If installing fails the server is stopped: a world that may hold Strata data must not open without Strata (spec 5
 * and 6.6).
 *
 * <p>Worlds created after the startup ({@code Bukkit.createWorld}, e.g. by Multiverse) pass no version check of their
 * own: in Paper 26.x they are dimensions of the main world ({@code CraftServer.createWorld} uses the main world's
 * storage and {@code level.dat}), checked once at startup. So this listener is their check. A world that is not
 * listed in {@code worlds} but holds Strata data would open without Strata and have its chunks generated anew: Strata
 * is installed in it anyway, so that its chunks are read and not regenerated, and the server is stopped with the
 * reason.
 */
final class WorldInitListener implements Listener {

    private final StrataConfig config;
    private final PaperAdapter adapter;
    private final StrataBackend backend;
    private final ServerShutdown shutdown;
    private final Logger log;
    private final GuardKeeper keeper;

    WorldInitListener(StrataConfig config, PaperAdapter adapter, StrataBackend backend, ServerShutdown shutdown,
            Logger log, GuardKeeper keeper) {
        this.config = Objects.requireNonNull(config, "config");
        this.adapter = Objects.requireNonNull(adapter, "adapter");
        this.backend = Objects.requireNonNull(backend, "backend");
        this.shutdown = Objects.requireNonNull(shutdown, "shutdown");
        this.log = Objects.requireNonNull(log, "log");
        this.keeper = Objects.requireNonNull(keeper, "keeper");
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onWorldInit(WorldInitEvent event) {
        handle(event.getWorld());
    }

    void handle(World world) {
        String name = world.getName();
        if (!config.appliesTo(name)) {
            if (!holdsStrataData(world.getWorldPath())) {
                log.info("World '" + name + "' is not listed in 'worlds'; Strata leaves it alone");
                return;
            }
            String reason = "World '" + name + "' holds Strata data but is not listed in 'worlds' in"
                    + " plugins/Strata/config.yml; without Strata its chunks would be generated anew. Strata was"
                    + " installed in it anyway until the server has stopped. List the world in 'worlds', or convert it"
                    + " back with 'strata-cli export'";
            install(world, reason);
            return;
        }
        install(world, null);
    }

    /** Installs Strata; stops the server with {@code stopReason} afterwards if it is not null, or if it fails. */
    private void install(World world, @Nullable String stopReason) {
        String name = world.getName();
        keeper.protect(StrataBackend.worldRootOf(world.getWorldPath()));
        try {
            backend.world(world); // resolves the world's dictionaries now: a problem fails here, loudly
            adapter.install(world, backend);
            log.info("Strata (" + config.mode() + ") installed in world '" + name + "'");
        } catch (Throwable t) {
            log.log(Level.SEVERE, "Could not install Strata in world '" + name + "'", t);
            shutdown.shutdown("Strata could not be installed in world '" + name + "' (" + Quarantine.message(t)
                    + "). The world must not run without Strata, so the server stops. Check the log above; if the"
                    + " Paper build is new, update Strata");
            return;
        }
        if (stopReason != null) {
            shutdown.shutdown(stopReason);
        }
    }

    /** Whether the folder holds Strata data; a folder that cannot be read is assumed to (never "no data" by error). */
    private static boolean holdsStrataData(Path folder) {
        try {
            return WorldGuard.hasStrataData(folder);
        } catch (NoSuchFileException e) {
            return false; // a world that is being created
        } catch (IOException e) {
            return true;
        }
    }
}
