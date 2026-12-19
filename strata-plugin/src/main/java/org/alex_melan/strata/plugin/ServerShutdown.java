package org.alex_melan.strata.plugin;

/** Stops the server. The plugin passes {@code Bukkit.shutdown()}; tests pass a recorder. */
@FunctionalInterface
public interface ServerShutdown {

    /**
     * Logs {@code reason} as an error and asks the server to stop. Returns; the server stops on its own schedule.
     *
     * @param reason what went wrong and what the administrator should do, in English
     */
    void shutdown(String reason);
}
