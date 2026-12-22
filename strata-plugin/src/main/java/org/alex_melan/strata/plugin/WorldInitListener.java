package org.alex_melan.strata.plugin;

import java.nio.file.Path;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;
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
 * Strata: the failure is logged and the server goes on (what that world writes to {@code .mca} files then is read,
 * in LAZY and STRATA_ONLY mode alike, once Strata runs in it again: ruling R26).
 *
 * <p>Worlds created after the startup ({@code Bukkit.createWorld}, e.g. by Multiverse) pass no version check of their
 * own: in Paper 26.x they are dimensions of the main world ({@code CraftServer.createWorld} uses the main world's
 * storage and {@code level.dat}), checked once at startup. So this listener is their check. A world that is not
 * listed in {@code worlds} but holds Strata data would open without Strata and have its chunks generated anew: Strata
 * is installed in it anyway, so that its chunks are read and not regenerated, and the server is stopped with the
 * reason.
 *
 * <p>If installing fails half-way and cannot be undone ({@link PaperAdapter.PartialInstallException}), the server is
 * stopped whatever the world holds.
 */
final class WorldInitListener implements Listener {

    private final StrataConfig config;
    private final PaperAdapter adapter;
    private final StrataBackend backend;
    private final StrataStop stop;
    private final Logger log;
    private final GuardKeeper keeper;
    private final Consumer<World> installed;

    /** @param installed told of every world that Strata was installed in */
    WorldInitListener(StrataConfig config, PaperAdapter adapter, StrataBackend backend, StrataStop stop,
            Logger log, GuardKeeper keeper, Consumer<World> installed) {
        this.config = Objects.requireNonNull(config, "config");
        this.adapter = Objects.requireNonNull(adapter, "adapter");
        this.backend = Objects.requireNonNull(backend, "backend");
        this.stop = Objects.requireNonNull(stop, "stop");
        this.log = Objects.requireNonNull(log, "log");
        this.keeper = Objects.requireNonNull(keeper, "keeper");
        this.installed = Objects.requireNonNull(installed, "installed");
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onWorldInit(WorldInitEvent event) {
        handle(event.getWorld());
    }

    void handle(World world) {
        String name = world.getName();
        Path folder = world.getWorldPath();
        GuardKeeper.StrataData data = GuardKeeper.strataData(folder, GuardLog.of(log));
        boolean strataData = data != GuardKeeper.StrataData.NONE;
        // The bootstrapper knows only the folder, so its names count here too: both must agree on what is listed.
        if (!config.appliesTo(name) && !config.appliesToAny(WorldNames.of(StrataBackend.worldRootOf(folder), folder))) {
            if (!strataData) {
                log.info("World '" + name + "' is not listed in 'worlds'; Strata leaves it alone");
                return;
            }
            if (install(world, data)) {
                // Strata serves the world's chunks, so nothing is at risk while the server goes on to stop.
                stop.stopGracefully("World '" + name + "' " + data.verb() + " Strata data but is not listed in 'worlds' in"
                        + " plugins/Strata/config.yml; without Strata its chunks would be generated anew. Strata was"
                        + " installed in it anyway until the server has stopped. List the world in 'worlds', or"
                        + " convert it back with 'strata-cli export'");
            }
            return;
        }
        install(world, data);
    }

    /**
     * Installs Strata. A failure stops the server if the world holds Strata data (see the class description).
     *
     * @return whether Strata is installed
     */
    private boolean install(World world, GuardKeeper.StrataData data) {
        boolean strataData = data != GuardKeeper.StrataData.NONE;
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
            if (t instanceof PaperAdapter.PartialInstallException) {
                keeper.protect(root); // some of its storages write .strata files from now on
                stop.stop("Strata was only partly installed in world '" + name + "' (" + why + "). The world must not"
                        + " go on like this: its chunks would be split between Strata's files and Paper's. Check the"
                        + " log above");
            } else if (strataData) {
                stop.stop("Strata could not be installed in world '" + name + "' (" + why + "), which " + data.verb()
                        + " Strata data and must not run without Strata. Check the log above; if the Paper build is new,"
                        + " update Strata");
            } else {
                log.severe("Strata is not active in world '" + name + "' (" + why + "). The world holds no Strata"
                        + " data, so it runs without Strata and the server goes on. Check the log above; if the Paper"
                        + " build is new, update Strata");
            }
            return false;
        }
        keeper.serve(root);
        keeper.protect(root); // a world Strata runs in holds Strata data from its first save on
        installed.accept(world);
        log.info("Strata (" + config.mode() + ") installed in world '" + name + "'");
        return true;
    }
}
