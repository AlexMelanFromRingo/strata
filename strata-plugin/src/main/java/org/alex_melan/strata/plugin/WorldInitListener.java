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

/**
 * Installs Strata into each selected world as it is created ({@code WorldInitEvent}: the world exists, its chunk I/O
 * has not started), and keeps its world folder armed against servers without Strata ({@link GuardKeeper}, spec 6.6).
 *
 * <p>If installing fails in a world that holds Strata data, the world must not open without Strata (spec 5 and 6.6):
 * the server is stopped through {@link StrataStop}, which halts the JVM at once while the server is still starting
 * and stops it gracefully afterwards (ruling R15). A world without Strata data loses nothing by running without
 * Strata: the failure is logged and the server goes on (in {@code STRATA_ONLY} mode, what that world writes to
 * {@code .mca} files then is ignored once Strata runs in it again).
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
    private final StrataStop stop;
    private final Logger log;
    private final GuardKeeper keeper;

    WorldInitListener(StrataConfig config, PaperAdapter adapter, StrataBackend backend, StrataStop stop,
            Logger log, GuardKeeper keeper) {
        this.config = Objects.requireNonNull(config, "config");
        this.adapter = Objects.requireNonNull(adapter, "adapter");
        this.backend = Objects.requireNonNull(backend, "backend");
        this.stop = Objects.requireNonNull(stop, "stop");
        this.log = Objects.requireNonNull(log, "log");
        this.keeper = Objects.requireNonNull(keeper, "keeper");
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onWorldInit(WorldInitEvent event) {
        handle(event.getWorld());
    }

    void handle(World world) {
        String name = world.getName();
        boolean strataData = holdsStrataData(world.getWorldPath());
        if (!config.appliesTo(name)) {
            if (!strataData) {
                log.info("World '" + name + "' is not listed in 'worlds'; Strata leaves it alone");
                return;
            }
            if (install(world, true)) {
                // Strata serves the world's chunks, so nothing is at risk while the server goes on to stop.
                stop.stopGracefully("World '" + name + "' holds Strata data but is not listed in 'worlds' in"
                        + " plugins/Strata/config.yml; without Strata its chunks would be generated anew. Strata was"
                        + " installed in it anyway until the server has stopped. List the world in 'worlds', or"
                        + " convert it back with 'strata-cli export'");
            }
            return;
        }
        install(world, strataData);
    }

    /**
     * Installs Strata. A failure stops the server if the world holds Strata data (see the class description).
     *
     * @return whether Strata is installed
     */
    private boolean install(World world, boolean strataData) {
        String name = world.getName();
        Path root = StrataBackend.worldRootOf(world.getWorldPath());
        if (strataData) {
            keeper.protect(root); // before anything can fail: it must stay armed whatever happens next
        }
        try {
            backend.world(world); // resolves the world's dictionaries now: a problem fails here, loudly
            adapter.install(world, backend);
        } catch (Throwable t) {
            log.log(Level.SEVERE, "Could not install Strata in world '" + name + "'", t);
            String why = Quarantine.message(t);
            if (strataData) {
                stop.stop("Strata could not be installed in world '" + name + "' (" + why + "), which holds Strata"
                        + " data and must not run without Strata. Check the log above; if the Paper build is new,"
                        + " update Strata");
            } else {
                log.severe("Strata is not active in world '" + name + "' (" + why + "). The world holds no Strata"
                        + " data, so it runs without Strata and the server goes on. Check the log above; if the Paper"
                        + " build is new, update Strata");
            }
            return false;
        }
        keeper.protect(root); // a world Strata runs in holds Strata data from its first save on
        log.info("Strata (" + config.mode() + ") installed in world '" + name + "'");
        return true;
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
