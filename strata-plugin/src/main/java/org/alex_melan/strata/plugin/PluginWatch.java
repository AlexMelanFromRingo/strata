package org.alex_melan.strata.plugin;

import java.nio.file.Path;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import org.bukkit.Bukkit;

/**
 * Halts the server if it loads its worlds although the plugin never came to life.
 *
 * <p>The bootstrapper has let the server open a world with Strata data. If Paper then cannot create the plugin, it
 * logs that and goes on, and nothing of Strata would keep it from generating the world anew. So a thread waits for one
 * of two things: the plugin runs for the world (it attaches its {@link GuardKeeper} in {@code onEnable}, which for a
 * STARTUP plugin comes before the first world), or the server has a world. In the second case the world is armed and
 * the JVM halted, as in every case where such a world cannot get Strata during the startup (ruling R15): the server
 * has only just created the world, and saved nothing.
 */
final class PluginWatch {

    private static final long POLL_MILLIS = 20;

    private final ExitGuard exitGuard;
    private final Path root;
    private final BooleanSupplier serverHasWorlds;
    private final GuardLog log;
    private final ServerHalt halt;

    PluginWatch(ExitGuard exitGuard, Path root, BooleanSupplier serverHasWorlds, GuardLog log, ServerHalt halt) {
        this.exitGuard = Objects.requireNonNull(exitGuard, "exitGuard");
        this.root = Objects.requireNonNull(root, "root");
        this.serverHasWorlds = Objects.requireNonNull(serverHasWorlds, "serverHasWorlds");
        this.log = Objects.requireNonNull(log, "log");
        this.halt = Objects.requireNonNull(halt, "halt");
    }

    /** Watches this server until the plugin runs. */
    static void start(ExitGuard exitGuard, Path root, GuardLog log) {
        PluginWatch watch = new PluginWatch(exitGuard, root, PluginWatch::bukkitHasWorlds, log,
                reason -> ServerHalt.now(log, reason));
        Thread thread = new Thread(watch::run, "Strata world guard (startup)");
        thread.setDaemon(true); // a server that stops before it has loaded a world just ends
        thread.start();
    }

    private static boolean bukkitHasWorlds() {
        try {
            return Bukkit.getServer() != null && !Bukkit.getWorlds().isEmpty();
        } catch (RuntimeException e) {
            return false; // the server is changing the list just now: asked again in a moment
        }
    }

    /** Returns when the plugin runs, or after the halt. */
    void run() {
        while (!exitGuard.keeperAttached()) {
            // In this order: a plugin that runs was enabled before the first world, so it is seen after that world
            if (serverHasWorlds.getAsBoolean() && !exitGuard.keeperAttached()) {
                GuardKeeper.armSaved(root, log);
                halt.halt("The Strata plugin did not start (see the errors above), but the server opens the world "
                        + root + ", which holds Strata data; without Strata its chunks would be generated anew. The"
                        + " server is halted now, before it uses the world. Reinstall the Strata jar");
                return;
            }
            try {
                Thread.sleep(POLL_MILLIS);
            } catch (InterruptedException e) {
                return;
            }
        }
    }
}
