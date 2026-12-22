package org.alex_melan.strata.plugin;

import java.util.logging.Handler;
import java.util.logging.Logger;
import org.apache.logging.log4j.LogManager;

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

    /**
     * The real halt: logs, waits until the reason is written, and halts the JVM with exit code 1. A log that cannot be
     * written (a console that nobody reads) holds that up for two seconds at most: until the halt, the rest of the
     * server goes on.
     */
    static void now(GuardLog log, String reason) {
        try {
            Thread report = new Thread(() -> report(log, reason), "Strata halt");
            report.setDaemon(true);
            report.start();
            Thread.interrupted(); // also an interrupted thread waits
            report.join(2_000);
        } catch (Throwable t) {
            // best effort: the halt must happen anyway
        } finally {
            Runtime.getRuntime().halt(1);
        }
    }

    private static void report(GuardLog log, String reason) {
        log.severe(reason);
        for (Handler handler : Logger.getLogger("").getHandlers()) {
            try {
                handler.flush();
            } catch (RuntimeException e) {
                // best effort
            }
        }
        try {
            // Paper's logs go through log4j, and a thread of an asynchronous appender writes them: stopping the context
            // waits for it. It has to be named by the class loader of the server: LogManager.shutdown() looks for one
            // of its caller's loader, which is the plugin's, finds none and does nothing.
            LogManager.shutdown(LogManager.getContext(LogManager.class.getClassLoader(), false));
        } catch (Throwable t) {
            // best effort
        }
        System.out.flush();
        System.err.flush();
    }
}
