package org.alex_melan.strata.plugin;

import io.papermc.paper.ServerBuildInfo;
import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Stream;
import org.alex_melan.strata.format.StrataFormatException;
import org.alex_melan.strata.format.codec.dense.DenseModels;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.plugin.java.JavaPlugin;
import org.jspecify.annotations.Nullable;

/**
 * The Strata plugin ({@code load: STARTUP}: enabled before the worlds are loaded).
 *
 * <p>{@link #onEnable}: read {@code config.yml}; ask {@link PaperVersionGate} whether this Paper build is supported. If
 * not, if the configuration is invalid, or if the adapter cannot be loaded, Strata does not run: when the worlds
 * already hold Strata data they are armed and the JVM is halted at once (they must not open without Strata, spec 5;
 * {@code Bukkit.shutdown()} would let the startup load them, ruling R15), otherwise the plugin disables itself. If it
 * may run and the mode is not {@link Mode#OFF}, the adapter is loaded and installed into each selected world on
 * {@code WorldInitEvent}; a failure there in a world with Strata data halts the server during the startup and stops it
 * gracefully after it ({@link StrataStop}).
 *
 * <p>The world guard (spec 6.6): {@link StrataBootstrap} lifts the guard of the main world for this run and hands it
 * over in the constructor; a {@link GuardKeeper} keeps every world Strata is installed in, and every world that holds
 * Strata data while Strata refuses to run, armed from the end of the startup on, and when the server stops.
 *
 * <p>{@link #onDisable} deliberately leaves the region files alone: Paper saves and closes them after it has disabled
 * the plugins, through Strata's classes, which are loaded in advance for that reason ({@link ClassPreloader}).
 */
public final class StrataPlugin extends JavaPlugin {

    private final StrataBootstrap.@Nullable Handover handover;
    private @Nullable GuardKeeper keeper;
    private @Nullable Recompressor recompressor;
    /** The server had loaded worlds when this plugin was enabled: /reload or a plugin manager (ruling R16). */
    private boolean enabledIntoRunningServer;

    /** Without the bootstrapper's handover: Paper creates the plugin through {@link StrataBootstrap#createPlugin}. */
    public StrataPlugin() {
        this(null);
    }

    StrataPlugin(StrataBootstrap.@Nullable Handover handover) {
        this.handover = handover;
    }

    @Override
    public void onEnable() {
        Logger log = getLogger();
        // A STARTUP plugin is enabled before the server loads any world: worlds mean a running server (R16).
        enabledIntoRunningServer = !Bukkit.getWorlds().isEmpty();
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
        if (enabledIntoRunningServer) {
            log.warning("Strata was enabled while the server is running (/reload or a plugin manager). The worlds that"
                    + " are already loaded are not handled by Strata until the server restarts; if one of them holds"
                    + " Strata data, restart the server now");
        }
        saveDefaultConfig();
        StrataConfig config;
        try {
            // Read as the bootstrapper reads it: Bukkit's getConfig() would answer a file that is not valid YAML with
            // the jar's defaults (mode LAZY, every world), which the bootstrapper refused to run on.
            config = loadConfig(getDataFolder().toPath().resolve("config.yml"), "plugins/Strata/config.yml");
        } catch (ConfigProblem e) {
            refuse(e.getMessage(), shutdown);
            return;
        }
        List<String> unknown = StrataConfig.unknownKeys(getConfig());
        if (!unknown.isEmpty()) {
            log.warning("plugins/Strata/config.yml: unknown key(s) " + String.join(", ", unknown) + " are ignored"
                    + " (misspelled?); the settings they were meant for keep their defaults");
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
            List<Path> protect = worldsToProtect();
            if (!protect.isEmpty()) {
                keepArmed(protect, log);
                stopper(log, shutdown).stop("Strata: 'mode' is OFF, but the worlds hold Strata data ("
                        + describeWorlds(protect) + "), which the server cannot read without Strata (their chunks"
                        + " would be regenerated). Set 'mode' to LAZY or STRATA_ONLY, or convert the world back with"
                        + " 'strata-cli export' first");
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
            refuse(e.getMessage(), shutdown);
            return;
        }
        try {
            prepareForShutdown(adapterClass, log);
        } catch (StrataFormatException e) {
            refuse(e.getMessage(), shutdown);
            return;
        }

        GuardKeeper guard = startKeeper(log);
        if (handover != null && handover.openedRoot() != null) {
            guard.protect(handover.openedRoot());
        }
        StrataBackend backend = new StrataBackend(config, log, shutdown);
        Recompressor background = new Recompressor(config.recompression(), getServer()::getAverageTickTime,
                () -> System.currentTimeMillis() / 1000, log);
        recompressor = background;
        getServer().getPluginManager().registerEvents(new RecompressionListener(background), this);
        getServer().getPluginManager().registerEvents(new WorldInitListener(config, adapter, backend,
                stopper(log, shutdown), log, guard, world -> recompress(background, backend, world)), this);
        getServer().getPluginManager().registerEvents(new ChunkGenerationListener(backend), this);
        StrataCommand command = new StrataCommand(this, backend, log, StrataCommand.debugEnabled(getConfig()),
                () -> List.of(AgentMode.describe(hooks()), "Background recompression: " + background.describe()));
        getLifecycleManager().registerEventHandler(LifecycleEvents.COMMANDS, event -> event.registrar()
                .register("strata", "Strata world storage: status, export, verify", List.of(), command));
        log.info("Strata " + getPluginMeta().getVersion() + " enabled: mode " + config.mode() + ", zstd level "
                + config.zstdLevel() + ", worlds " + config.worlds() + ". " + AgentMode.describe(hooks()));
    }

    /** Strata serves this world from now on: its cold chunks may be recompressed. */
    private static void recompress(Recompressor recompressor, StrataBackend backend, World world) {
        Path dimension = world.getWorldPath();
        backend.existingWorld(StrataBackend.worldRootOf(dimension)).ifPresent(
                served -> recompressor.add(served, dimension, OptionalLong.of(world.getSeed())));
    }

    @Override
    public void onDisable() {
        Recompressor background = recompressor;
        if (background != null) {
            background.stop();
        }
        // No region file to close: Paper saves and closes them after this (see the class description). Paper writes
        // level.dat once more after this, too: the keeper and the exit hook arm it again.
        GuardKeeper guard = keeper;
        if (guard != null) {
            guard.disable();
        }
    }

    /**
     * Strata may not run: if worlds already depend on it, arm them and halt the server (it is still starting, ruling
     * R15), else just switch the plugin off.
     */
    private void refuse(String reason, ServerShutdown shutdown) {
        List<Path> protect = worldsToProtect();
        if (!protect.isEmpty()) {
            keepArmed(protect, getLogger());
            stopper(getLogger(), shutdown).stop("Strata cannot start: " + reason + ". The worlds hold Strata data ("
                    + describeWorlds(protect) + ") and must not be opened without Strata (their chunks would be"
                    + " regenerated)");
        } else {
            getLogger().severe("Strata is disabled: " + reason);
            getServer().getPluginManager().disablePlugin(this);
        }
    }

    /** Stops the server for a world that cannot get Strata: a halt during the startup, else gracefully (R15). */
    private StrataStop stopper(Logger log, ServerShutdown shutdown) {
        GuardKeeper guard = startKeeper(log);
        return new StrataStop(StrataStop.serverStarted(enabledIntoRunningServer, guard), guard, shutdown,
                reason -> ServerHalt.now(GuardLog.of(log), reason));
    }

    /** Mode B's part of the world guard, which the bootstrapper installed; null in mode A. */
    private @Nullable LevelDatHooks hooks() {
        return handover != null ? handover.hooks() : null;
    }

    /** The world guard's keeper of this plugin, created on the first call. */
    private GuardKeeper startKeeper(Logger log) {
        GuardKeeper guard = keeper;
        if (guard != null) {
            return guard;
        }
        GuardLog guardLog = GuardLog.of(log);
        ExitGuard exitGuard = handover != null ? handover.exitGuard() : ExitGuard.forThisJvm(guardLog);
        guard = new GuardKeeper(guardLog, exitGuard, task -> getServer().getScheduler().runTask(this, task),
                this::mainWorldRoot, hooks());
        keeper = guard;
        if (enabledIntoRunningServer) {
            guard.activate(); // ServerLoadEvent (STARTUP) has fired already: the worlds are loaded, arm from now on
        }
        getServer().getPluginManager().registerEvents(guard, this);
        getServer().getScheduler().runTaskTimer(this, guard::checkAll, GuardKeeper.CHECK_PERIOD_TICKS,
                GuardKeeper.CHECK_PERIOD_TICKS);
        return guard;
    }

    /**
     * Strata does not run, but these worlds hold Strata data: they are kept armed (spec 6.6), from the end of the
     * startup on and when the server stops, so that the next start is refused by Paper itself until Strata can run.
     */
    private void keepArmed(List<Path> roots, Logger log) {
        if (roots.isEmpty()) {
            return;
        }
        try {
            int n = ClassPreloader.preload(getFile().toPath(), getClassLoader(),
                    List.of("org/alex_melan/strata/plugin/", "org/alex_melan/strata/format/"));
            log.fine("Preloaded " + n + " classes");
        } catch (IOException e) {
            log.log(Level.WARNING, "Could not preload Strata's classes; protecting the worlds on shutdown may fail", e);
        }
        GuardKeeper guard = startKeeper(log);
        roots.forEach(guard::protect);
    }

    /**
     * The world the server opens if it holds Strata data, and the one the bootstrapper lifted the guard of (ruling R27:
     * not every folder of the world container; a backup copy next to the world is not opened).
     */
    private List<Path> worldsToProtect() {
        List<Path> roots = new java.util.ArrayList<>(worldsWithStrataData(Bukkit.getWorldContainer().toPath(),
                worldTheServerOpens().orElse(null), GuardLog.of(getLogger())));
        if (handover != null && handover.openedRoot() != null && !roots.contains(handover.openedRoot())) {
            roots.add(handover.openedRoot());
        }
        return roots;
    }

    /** The folder of the world the server opens (all its dimensions), as the bootstrapper found it, or as it is now. */
    private Optional<Path> worldTheServerOpens() {
        if (handover != null && handover.launch() != null) {
            return Optional.of(handover.launch().worldRoot());
        }
        try {
            return Optional.of(ServerLaunch.current().worldRoot());
        } catch (ServerLaunch.UnknownLaunchException e) {
            return Optional.empty(); // every world of the container is then looked at
        }
    }

    /** A problem with {@code config.yml}: it cannot be read, is not valid YAML, or holds a value Strata cannot use. */
    static final class ConfigProblem extends Exception {
        private static final long serialVersionUID = 1L;

        ConfigProblem(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /**
     * {@code config.yml} exactly as the bootstrapper reads it ({@link StrataBootstrap#readConfig}).
     *
     * @param name how messages name the file
     */
    static StrataConfig loadConfig(Path file, String name) throws ConfigProblem {
        try {
            return StrataBootstrap.readConfig(file);
        } catch (IOException | org.bukkit.configuration.InvalidConfigurationException
                | StrataConfig.InvalidConfigException e) {
            throw new ConfigProblem(name + ": " + e.getMessage(), e);
        }
    }

    /** {@code 'world' (/srv/world)}, comma-separated: which worlds a stop message is about (R27). */
    static String describeWorlds(List<Path> roots) {
        return String.join(", ", roots.stream().map(r -> "'" + r.getFileName() + "' (" + r + ")").toList());
    }

    /** The folder of the server's first world, whose {@code level.dat} the server writes. */
    private Optional<Path> mainWorldRoot() {
        List<org.bukkit.World> worlds = Bukkit.getWorlds();
        if (!worlds.isEmpty()) {
            return Optional.of(StrataBackend.worldRootOf(worlds.getFirst().getWorldPath()));
        }
        return Optional.ofNullable(handover != null && handover.launch() != null ? handover.launch().worldRoot()
                : null);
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
    private void prepareForShutdown(String adapterClass, Logger log) throws StrataFormatException {
        com.github.luben.zstd.util.Native.load(); // the native library is a resource of this jar
        DenseModels.loadAll(); // so are the dense models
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

    /** Whether a world the server opens holds {@code .strata} files (see {@link #worldsWithStrataData}). */
    static boolean worldsHoldStrataData(Path container, @Nullable Path mainWorld, GuardLog log) {
        return !worldsWithStrataData(container, mainWorld, log).isEmpty();
    }

    /**
     * The worlds the server opens that hold {@code .strata} files (ruling R27): the world it opens first,
     * {@code mainWorld}, which in Paper 26.x holds every world as a dimension; if that is not known, every folder with
     * {@code level.dat} (or {@code level.dat_old}, which Paper falls back to) directly in the container. Only the
     * storage folders a server with Strata writes are looked at ({@link GuardKeeper#holdsStrataData}); a world whose
     * storage folders cannot be read counts as holding them, and is logged. If not even the container can be read, it
     * stands for the worlds that may be in it.
     */
    static List<Path> worldsWithStrataData(Path container, @Nullable Path mainWorld, GuardLog log) {
        List<Path> worlds;
        if (mainWorld != null) {
            worlds = List.of(mainWorld); // also without level.dat: the server would make a new one for the old chunks
        } else {
            try (Stream<Path> children = Files.list(container)) {
                worlds = children.filter(GuardKeeper::saved).sorted().toList();
            } catch (java.nio.file.NoSuchFileException e) {
                return List.of(); // no container, no worlds
            } catch (IOException | java.io.UncheckedIOException e) {
                log.warning(GuardKeeper.cannotScan(container, e)); // one of them may be opened, and may hold data
                return List.of(container.toAbsolutePath().normalize());
            }
        }
        List<Path> holding = new java.util.ArrayList<>();
        for (Path world : worlds) {
            if (GuardKeeper.holdsStrataData(world, log)) {
                holding.add(world.toAbsolutePath().normalize());
            }
        }
        return holding;
    }
}
