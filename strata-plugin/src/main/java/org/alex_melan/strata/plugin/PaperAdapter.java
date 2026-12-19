package org.alex_melan.strata.plugin;

import org.bukkit.World;

/**
 * Hooks Strata into the region storage of one world for one Paper version. Implementations
 * ({@code org.alex_melan.strata.paper.v26_1_2.Adapter}, {@code org.alex_melan.strata.paper.v26_3.Adapter}) have a public
 * no-argument constructor and are loaded by {@link AdapterLoader} with the class name {@link PaperVersionGate} decided.
 */
public interface PaperAdapter {

    /**
     * Replaces the region storage of {@code world} (chunks, entities, poi) with Strata. Called from {@code WorldInitEvent},
     * before the world's first chunk I/O. Use {@link StrataBackend#world(World)} for the world's backend.
     *
     * @throws Exception if Strata cannot be installed; the server is then stopped, since the world must not open
     *     without Strata
     */
    void install(World world, StrataBackend backend) throws Exception;
}
