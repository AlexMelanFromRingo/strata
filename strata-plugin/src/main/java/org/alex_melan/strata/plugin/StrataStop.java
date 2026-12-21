package org.alex_melan.strata.plugin;

import java.util.Objects;
import java.util.function.BooleanSupplier;

/**
 * Stops the server because a world that holds Strata data cannot run with Strata (spec 5 and 6.6; rulings R15, R16).
 *
 * <ul>
 *   <li><b>While the server is starting</b>, before it has loaded its worlds and fired {@code ServerLoadEvent}:
 *       {@code Bukkit.shutdown()} would not stop the startup, which would load the world without Strata and write
 *       regenerated chunks. So every protected world is armed now and the JVM is halted ({@link ServerHalt}). No
 *       shutdown hook runs, and none is needed: nothing has been loaded that a save would keep.
 *   <li><b>Once the server has started</b> (a world created later, e.g. by Multiverse), and always for a plugin that
 *       was enabled into a running server: {@code Bukkit.shutdown()} ({@link ServerShutdown}), which saves the other
 *       worlds; the keeper and the exit hook keep the worlds armed. A halt there would lose everything since the last
 *       save.
 * </ul>
 */
final class StrataStop {

    private final BooleanSupplier serverStarted;
    private final GuardKeeper keeper;
    private final ServerShutdown graceful;
    private final ServerHalt halt;

    /**
     * @param serverStarted whether the server has finished starting; see {@link #serverStarted(boolean, GuardKeeper)}
     */
    StrataStop(BooleanSupplier serverStarted, GuardKeeper keeper, ServerShutdown graceful, ServerHalt halt) {
        this.serverStarted = Objects.requireNonNull(serverStarted, "serverStarted");
        this.keeper = Objects.requireNonNull(keeper, "keeper");
        this.graceful = Objects.requireNonNull(graceful, "graceful");
        this.halt = Objects.requireNonNull(halt, "halt");
    }

    /**
     * The server-level signal "the server has finished starting" (ruling R16): it had loaded worlds when the plugin was
     * enabled, or it has fired {@code ServerLoadEvent} since ({@link GuardKeeper#serverStarted()}).
     *
     * <p>Why this pair. Paper has no API for "started". A {@code load: STARTUP} plugin is enabled strictly before the
     * server loads any world ({@code DedicatedServer.initServer}: {@code enablePlugins(STARTUP)}, then
     * {@code loadLevel}), and an instance enabled into a running server ({@code /reload}, a plugin manager) always
     * finds the worlds loaded, so {@code !Bukkit.getWorlds().isEmpty()} at enable time is exact for "enabled into a
     * running server". During a real startup, worlds appear long before the startup is over (each
     * {@code WorldInitEvent} already sees its world in the list), so for later decisions the plugin's own
     * {@code ServerLoadEvent} (STARTUP) is the exact end: before it no player has joined and nothing has been saved.
     * A JVM-wide marker (a system property set at {@code ServerLoadEvent}) would add nothing: an instance installed
     * after the startup never set it and needs the worlds test anyway.
     *
     * @param worldsLoadedAtEnable {@code !Bukkit.getWorlds().isEmpty()} when the plugin was enabled
     */
    static BooleanSupplier serverStarted(boolean worldsLoadedAtEnable, GuardKeeper keeper) {
        Objects.requireNonNull(keeper, "keeper");
        return () -> worldsLoadedAtEnable || keeper.serverStarted();
    }

    /** A world with Strata data cannot get Strata: halt while the server is starting, else a graceful shutdown. */
    void stop(String reason) {
        if (serverStarted.getAsBoolean()) {
            graceful.shutdown(reason);
            return;
        }
        keeper.armAll(); // a halt runs no exit hook
        halt.halt(reason + ". The server is halted now, while it is still starting, so that the world is not loaded"
                + " without Strata");
    }

    /**
     * Stops with {@code Bukkit.shutdown()} at any time: for a problem of the configuration while Strata does serve the
     * world's chunks, so that nothing is at risk while the server goes on to stop.
     */
    void stopGracefully(String reason) {
        graceful.shutdown(reason);
    }
}
