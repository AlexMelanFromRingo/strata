package org.alex_melan.strata.plugin;

import io.papermc.paper.ServerBuildInfo;
import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Stream;
import org.bukkit.Bukkit;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * The Strata plugin ({@code load: STARTUP}: enabled before the worlds are loaded).
 *
 * <p>{@link #onEnable}: read {@code config.yml}; ask {@link PaperVersionGate} whether this Paper build is supported. If
 * not, or if the configuration is invalid, Strata does not run: when the worlds already hold Strata data the server is
 * stopped (they must not open without Strata, spec 5), otherwise the plugin disables itself. If it may run and the mode
 * is not {@link Mode#OFF}, the adapter is loaded and installed into each selected world on {@code WorldInitEvent};
 * any failure there stops the server too.
 *
 * <p>{@link #onDisable} deliberately leaves the region files alone: Paper saves and closes them after it has disabled
 * the plugins, through Strata's classes, which are loaded in advance for that reason ({@link ClassPreloader}).
 */
public final class StrataPlugin extends JavaPlugin {

    @Override
    public void onEnable() {
        Logger log = getLogger();
        ServerShutdown shutdown = reason -> {
            log.severe(reason);
            Bukkit.shutdown();
        };
        try {
            enable(log, shutdown);
        } catch (Throwable t) { // Paper would only disable the plugin, and the worlds would open without Strata
            log.log(Level.SEVERE, "Strata failed to start", t);
            refuse("unexpected error while starting: " + Quarantine.message(t), shutdown);
        }
    }

    private void enable(Logger log, ServerShutdown shutdown) {
        saveDefaultConfig();
        StrataConfig config;
        try {
            config = StrataConfig.from(getConfig());
        } catch (StrataConfig.InvalidConfigException e) {
            refuse("plugins/Strata/config.yml: " + e.getMessage(), shutdown);
            return;
        }

        ServerBuildInfo build = ServerBuildInfo.buildInfo();
        PaperVersionGate.Decision decision = PaperVersionGate.decide(build.minecraftVersionId(), build.buildNumber(),
                config.paperCompatibility(), Boolean.getBoolean("strata.allowUntestedPaper"),
                () -> runningFingerprint(log), PaperFingerprint.loadTested());
        if (!decision.allowed()) {
            refuse(decision.reason(), shutdown);
            return;
        }
        log.log(decision.warning() ? Level.WARNING : Level.INFO, decision.reason());

        if (config.mode() == Mode.OFF) {
            if (worldsHoldStrataData(Bukkit.getWorldContainer().toPath())) {
                shutdown.shutdown("Strata: 'mode' is OFF, but the worlds hold Strata data, which the server cannot"
                        + " read without Strata (their chunks would be regenerated). Set 'mode' to LAZY or STRATA_ONLY,"
                        + " or convert the worlds back with 'strata-cli export' first");
            } else {
                log.info("'mode' is OFF: Strata does nothing");
            }
            return;
        }

        String adapterClass = Objects.requireNonNull(decision.adapterClass());
        PaperAdapter adapter;
        try {
            adapter = AdapterLoader.load(adapterClass, getClassLoader());
        } catch (AdapterLoader.AdapterLoadException e) {
            log.log(Level.SEVERE, e.getMessage(), e);
            shutdown.shutdown("Strata cannot start: " + e.getMessage());
            return;
        }
        prepareForShutdown(adapterClass, log);

        StrataBackend backend = new StrataBackend(config, log, shutdown);
        getServer().getPluginManager().registerEvents(new WorldInitListener(config, adapter, backend, shutdown, log),
                this);
        getServer().getPluginManager().registerEvents(new ChunkGenerationListener(backend), this);
        StrataCommand command = new StrataCommand(this, backend, log);
        getLifecycleManager().registerEventHandler(LifecycleEvents.COMMANDS, event -> event.registrar()
                .register("strata", "Strata world storage: status, export, verify", List.of(), command));
        log.info("Strata " + getPluginMeta().getVersion() + " enabled: mode " + config.mode() + ", zstd level "
                + config.zstdLevel() + ", worlds " + config.worlds());
    }

    @Override
    public void onDisable() {
        // Nothing to close: Paper saves and closes the region files after this (see the class description).
    }

    /** Strata may not run: stop the server if worlds already depend on it, else just switch the plugin off. */
    private void refuse(String reason, ServerShutdown shutdown) {
        if (worldsHoldStrataData(Bukkit.getWorldContainer().toPath())) {
            shutdown.shutdown("Strata cannot start: " + reason + ". The worlds hold Strata data and must not be"
                    + " opened without Strata (their chunks would be regenerated), so the server stops");
        } else {
            getLogger().severe("Strata is disabled: " + reason);
            getServer().getPluginManager().disablePlugin(this);
        }
    }

    private static Optional<String> runningFingerprint(Logger log) {
        Optional<Path> jar = PaperFingerprint.locateServerJar(Bukkit.getServer().getClass().getClassLoader());
        if (jar.isEmpty()) {
            return Optional.empty();
        }
        try {
            return Optional.of(PaperFingerprint.compute(jar.get()));
        } catch (IOException e) {
            log.log(Level.WARNING, "Cannot compute the fingerprint of " + jar.get(), e);
            return Optional.empty();
        }
    }

    /** Loads what region I/O needs after the plugin's class loader is closed (see {@link ClassPreloader}). */
    private void prepareForShutdown(String adapterClass, Logger log) {
        com.github.luben.zstd.util.Native.load(); // the native library is a resource of this jar
        String adapterPackage = adapterClass.substring(0, adapterClass.lastIndexOf('.') + 1).replace('.', '/');
        try {
            int n = ClassPreloader.preload(getFile().toPath(), getClassLoader(), List.of(
                    "org/alex_melan/strata/plugin/", "org/alex_melan/strata/format/", "com/github/luben/zstd/",
                    adapterPackage));
            log.fine("Preloaded " + n + " classes");
        } catch (IOException e) {
            log.log(Level.WARNING, "Could not preload Strata's classes; saving on shutdown may fail", e);
        }
    }

    /**
     * Whether any world in the world container holds {@code .strata} files: a folder with {@code level.dat} directly in
     * the container, searched to any depth (dimensions, storage folders) except its own {@code strata/} folder.
     */
    static boolean worldsHoldStrataData(Path container) {
        List<Path> worlds;
        try (Stream<Path> children = Files.list(container)) {
            worlds = children.filter(p -> Files.isRegularFile(p.resolve("level.dat"))).toList();
        } catch (IOException e) {
            return false;
        }
        for (Path world : worlds) {
            Path own = world.resolve("strata");
            try (Stream<Path> walk = Files.walk(world)) {
                if (walk.anyMatch(p -> !p.startsWith(own) && p.getFileName().toString().endsWith(".strata"))) {
                    return true;
                }
            } catch (IOException | java.io.UncheckedIOException e) {
                return true; // cannot tell: assume it does, which errs towards not opening the world without Strata
            }
        }
        return false;
    }
}
