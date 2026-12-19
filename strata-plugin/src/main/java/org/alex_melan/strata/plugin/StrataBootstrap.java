package org.alex_melan.strata.plugin;

import io.papermc.paper.plugin.bootstrap.BootstrapContext;
import io.papermc.paper.plugin.bootstrap.PluginBootstrap;

/**
 * Runs before the server reads {@code level.dat}. Stage 1 placeholder: the world guard (Task 12) disarms protected
 * worlds here when Strata can run.
 */
public final class StrataBootstrap implements PluginBootstrap {

    @Override
    public void bootstrap(BootstrapContext context) {
        // Nothing yet (Task 12).
    }
}
