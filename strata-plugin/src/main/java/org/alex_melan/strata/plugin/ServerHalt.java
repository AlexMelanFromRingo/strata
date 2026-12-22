package org.alex_melan.strata.plugin;

import java.util.logging.Handler;
import java.util.logging.Logger;

/**
 * Halts the JVM at once, while the server is still starting (ruling R15). The plugin passes {@link #now}; tests pass a
 * recorder.
 *
 * <p>Used when a world that holds Strata data cannot get Strata before the server has finished starting.
 * {@link ServerShutdown} ({@code Bukkit.shutdown()}) only asks the server to stop: the startup goes on, loads that
 * world without Strata, generates its chunks anew and saves them. At that point nothing has been loaded that a save
 * would keep, so halting loses nothing. A halt runs no shutdown hook: the caller arms the worlds first
 * ({@link StrataStop}).
 */
@FunctionalInterface
public interface ServerHalt {

    /**
     * Logs {@code reason} as an error, flushes the logs and halts the JVM with exit code 1. Does not return (a
     * recorder in tests does).
     *
     * @param reason what went wrong and what the administrator should do, in English
     */
    void halt(String reason);

    /** The real halt: logs, flushes what can be flushed, and halts the JVM with exit code 1. */
    static void now(GuardLog log, String reason) {
        log.severe(reason);
        for (Handler handler : Logger.getLogger("").getHandlers()) {
            try {
                handler.flush();
            } catch (RuntimeException e) {
                // best effort
            }
        }
        System.out.flush();
        System.err.flush();
        try {
            org.apache.logging.log4j.LogManager.shutdown(); // Paper's logs go through log4j: drain its appenders
        } catch (Throwable t) {
            // best effort: the halt must happen anyway
        }
        Runtime.getRuntime().halt(1);
    }
}
