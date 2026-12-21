package org.alex_melan.strata.plugin;

/**
 * Halts the JVM at once, while the server is still starting (ruling R15). The plugin passes a halt
 * ({@code Runtime.halt(1)} after the logs are flushed); tests pass a recorder.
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
}
