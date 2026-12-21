package org.alex_melan.strata.plugin;

import java.util.Objects;

/**
 * Stops the server because a world that holds Strata data cannot run with Strata (spec 5 and 6.6; ruling R15).
 *
 * <ul>
 *   <li><b>While the server is starting</b> (before {@code ServerLoadEvent}: the signal {@link GuardKeeper} arms the
 *       worlds by): {@code Bukkit.shutdown()} would not stop the startup, which would load the world without Strata
 *       and write regenerated chunks. So every protected world is armed now and the JVM is halted
 *       ({@link ServerHalt}). No shutdown hook runs, and none is needed: nothing has been loaded that a save would
 *       keep.
 *   <li><b>After the startup</b> (a world created later, e.g. by Multiverse): {@code Bukkit.shutdown()}
 *       ({@link ServerShutdown}), which saves the other worlds; the keeper and the exit hook keep the worlds armed.
 * </ul>
 */
final class StrataStop {

    private final GuardKeeper keeper;
    private final ServerShutdown graceful;
    private final ServerHalt halt;

    StrataStop(GuardKeeper keeper, ServerShutdown graceful, ServerHalt halt) {
        this.keeper = Objects.requireNonNull(keeper, "keeper");
        this.graceful = Objects.requireNonNull(graceful, "graceful");
        this.halt = Objects.requireNonNull(halt, "halt");
    }

    /** A world with Strata data cannot get Strata: halt during the startup, else a graceful shutdown. */
    void stop(String reason) {
        if (keeper.serverStarted()) {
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
