package org.alex_melan.strata.plugin;

import org.bukkit.World;

/**
 * Hooks Strata into the region storage of one world for one Paper version. Implementations
 * ({@code org.alex_melan.strata.paper.v26_1_2.Adapter}, {@code org.alex_melan.strata.paper.v26_3.Adapter}) have a public
 * no-argument constructor and are loaded by {@link AdapterLoader} with the class name {@link PaperVersionGate} decided.
 */
public interface PaperAdapter {

    /**
     * Some region storages of a world are Strata's and some are Paper's, and that could not be undone. The world must
     * not go on like this, whatever it holds: what it writes from now on would be split between {@code .strata} files
     * and {@code .mca} files.
     */
    final class PartialInstallException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        public PartialInstallException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /**
     * Replaces the region storage of {@code world} (chunks, entities, poi) with Strata. Called from {@code WorldInitEvent},
     * before the world's first chunk I/O. Use {@link StrataBackend#world(World)} for the world's backend.
     *
     * @throws PartialInstallException if it failed half-way; the server is then stopped
     * @throws Exception if Strata cannot be installed, and nothing was changed; the server is then stopped if the world
     *     holds Strata data, which must not open without Strata
     */
    void install(World world, StrataBackend backend) throws Exception;
}
