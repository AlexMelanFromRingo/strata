package org.alex_melan.strata.plugin;

import io.papermc.paper.ServerBuildInfo;
import io.papermc.paper.plugin.bootstrap.BootstrapContext;
import io.papermc.paper.plugin.bootstrap.PluginBootstrap;
import io.papermc.paper.plugin.bootstrap.PluginProviderContext;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Stream;
import org.alex_melan.strata.format.guard.WorldGuard;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;
import org.jspecify.annotations.Nullable;

/**
 * Lifts the world guard ({@link WorldGuard}, spec 6.6) of the main world for this run, when Strata will run in it.
 *
 * <p>Paper runs plugin bootstrappers before it reads {@code level.dat} and checks its version series
 * ({@code net.minecraft.server.Main}: {@code PluginInitializerManager.load}, then {@code Bootstrap.bootStrap()}, which
 * enters the bootstrappers, then {@code LevelSummary.isCompatible()}; Paper 26.1.2 and 26.3). An armed world fails that
 * check ("This world was created by an incompatible version.") and the server stops before it creates any chunk. So
 * the bootstrapper decides, for the world the server opens first ({@link ServerLaunch}):
 *
 * <table>
 *   <caption>The decision</caption>
 *   <tr><th>Situation</th><th>Guard</th></tr>
 *   <tr><td>the command line cannot be read</td><td>left as it is (an armed world is refused)</td></tr>
 *   <tr><td>no {@code level.dat} (a new world)</td><td>nothing to do</td></tr>
 *   <tr><td>another server holds the world ({@code session.lock}), or the lock cannot be checked</td><td>left exactly
 *       as it is, warning (R18)</td></tr>
 *   <tr><td>{@code level.dat} cannot be read</td><td>left as it is (Paper reports the damage)</td></tr>
 *   <tr><td>not armed</td><td>nothing to lift; with Strata data in it, the world counts as opened for this run all the
 *       same (mode B arms it now, unless a "stays" below applies)</td></tr>
 *   <tr><td>armed, but no Strata data in the world</td><td>lifted for good (a stale guard)</td></tr>
 *   <tr><td>{@code --forceUpgrade}, {@code --eraseCache} or {@code --recreateRegionFiles}</td><td>stays</td></tr>
 *   <tr><td>{@code plugins/Strata/config.yml} cannot be read or is invalid</td><td>stays</td></tr>
 *   <tr><td>{@link PaperVersionGate} refuses this Paper build</td><td>stays</td></tr>
 *   <tr><td>{@code mode: OFF}</td><td>stays</td></tr>
 *   <tr><td>a dimension with Strata data belongs to a world not listed in {@code worlds}</td><td>stays</td></tr>
 *   <tr><td>otherwise</td><td>lifted for this run</td></tr>
 * </table>
 *
 * <p>How it is lifted depends on the mode ({@link AgentMode}). Without the Strata agent (mode A), {@code level.dat} is
 * disarmed on disk. With it (mode B), nothing on disk changes: only this server's own code reads the original series
 * and writes the armed one ({@link LevelDatHooks}).
 *
 * <p>Every "stays" is logged with the reason and what to do. A guard lifted for this run is put back by the plugin
 * ({@link GuardKeeper}) once the server has started, and in any case when the JVM exits ({@link ExitGuard}), also when
 * the plugin never ran. The bootstrapper reads {@code config.yml} itself (the plugin is not loaded yet). Whether a
 * folder holds Strata data is never answered "no" because of an error: only a missing folder holds none.
 *
 * <p>A world another server holds ({@link SessionLock}: its {@code session.lock} is locked, or cannot be checked) is
 * left exactly as it is, armed or not, with a warning: Paper then refuses it on its own lock (ruling R18). Otherwise
 * the bootstrapper holds that lock while it reads and writes {@code level.dat}, and releases it before returning. Paper
 * takes it only later in {@code Main} (26.3 lines 98 to 175, 26.1.2 lines 97 to 170: {@code Bootstrap.bootStrap()},
 * the EULA check, {@code Services.create} and, in 26.3, {@code JsonRpc.create} run in between, probably seconds); a
 * server started on the world in that gap finds the guard lifted, a gap ruling T12-a accepts.
 *
 * <p><b>Known limits (accepted, ruling T12-a).</b> In mode A, {@code level.dat} is unarmed on disk from here until the
 * server has started: a {@code kill -9} or power loss then leaves the world openable without Strata (see
 * {@link GuardKeeper}). In both modes the command line is read as {@link ServerLaunch} describes, with its limits.
 *
 * <p>If the plugin is then never created, or fails to load outside {@code onEnable}'s own error handling, Paper goes on
 * without it; {@link PluginWatch} halts the server before it uses the world.
 */
public final class StrataBootstrap implements PluginBootstrap {

    private @Nullable Handover handover;

    /**
     * What the bootstrapper hands to the plugin.
     *
     * @param exitGuard arms the worlds when the JVM exits
     * @param launch which world the server opens; null if unknown
     * @param openedRoot the world with Strata data that this server may open: its guard was lifted for this run (on
     *     disk, or in mode B only for this server), or it was not armed; null if there is none
     * @param hooks mode B's way to keep {@code level.dat} armed all the time; null without the Strata agent
     */
    record Handover(ExitGuard exitGuard, @Nullable ServerLaunch launch, @Nullable Path openedRoot,
            @Nullable LevelDatHooks hooks) {}

    /** {@link ServerLaunch#current()}, replaceable in tests. */
    @FunctionalInterface
    interface LaunchSource {
        ServerLaunch get() throws ServerLaunch.UnknownLaunchException;
    }

    @Override
    public void bootstrap(BootstrapContext context) {
        GuardLog log = GuardLog.of(context.getLogger());
        ExitGuard exitGuard = ExitGuard.forThisJvm(log);
        if (StrataBootstrap.class.getClassLoader() == ClassLoader.getSystemClassLoader()) {
            // Paper runs from the JVM's class path, where -javaagent puts Strata's jar, too: Paper takes the plugin's
            // classes from there, and then refuses to create a plugin that its own plugin loader did not load.
            log.severe("This server does not run from its paper.jar (java -jar paper.jar ...) but from the JVM's class"
                    + " path; there, Strata's jar cannot be the plugin and a -javaagent at the same time, and Paper"
                    + " will not load the plugin. A world protected by Strata stays protected, and the server will"
                    + " refuse to open it ('incompatible version'). Remove the -javaagent, or start paper.jar");
            handover = new Handover(exitGuard, null, null, null);
            return;
        }
        AgentMode.checkAgentJar(context.getPluginSource(), log);
        LevelDatHooks hooks = null;
        Handover result;
        try {
            hooks = AgentMode.levelDatHooks(log);
            result = guardMainWorld(ServerLaunch::current, context.getDataDirectory().resolve("config.yml"),
                    StrataBootstrap::decide, log, exitGuard, hooks);
        } catch (Throwable t) { // before anything was changed: a world that is armed stays armed and is refused
            log.severe("Strata's world guard failed before the worlds were loaded (" + t + "). A world protected by"
                    + " Strata stays protected, and the server will refuse to open it ('incompatible version')");
            result = new Handover(exitGuard, null, null, hooks);
        }
        handover = result;
        if (result.openedRoot() != null) {
            // The watch and the exit hook must work even if the plugin never runs and its class loader is closed
            try {
                ClassPreloader.preload(context.getPluginSource(), StrataBootstrap.class.getClassLoader(),
                        List.of("org/alex_melan/strata/plugin/", "org/alex_melan/strata/format/"));
            } catch (IOException | RuntimeException e) {
                log.warning("Could not preload Strata's classes (" + e + "); protecting the world again when the"
                        + " server exits may fail if the plugin does not start");
            }
            PluginWatch.start(exitGuard, result.openedRoot(), log);
        }
    }

    @Override
    public JavaPlugin createPlugin(PluginProviderContext context) {
        return handover != null ? new StrataPlugin(handover) : new StrataPlugin();
    }

    /**
     * The table in the class description. Never throws for a problem of the world, the files or the settings.
     *
     * @param hooks mode B; null for mode A
     */
    static Handover guardMainWorld(LaunchSource launchSource, Path configFile,
            Function<Compatibility, PaperVersionGate.Decision> gate, GuardLog log, ExitGuard exitGuard,
            @Nullable LevelDatHooks hooks) {
        ServerLaunch launch;
        try {
            launch = launchSource.get();
        } catch (ServerLaunch.UnknownLaunchException e) {
            log.severe("Strata cannot tell which world this server opens: " + e.getMessage() + ". A world protected"
                    + " by Strata stays protected, and the server will refuse to open it ('This world was created by"
                    + " an incompatible version'). Start the server with the java launcher (java -jar paper.jar ...)");
            return new Handover(exitGuard, null, null, hooks);
        }
        Handover nothingOpened = new Handover(exitGuard, launch, null, hooks);
        Path root = launch.worldRoot().toAbsolutePath().normalize();
        String world = "World '" + launch.levelName() + "' (" + root + ")";
        if (!GuardKeeper.saved(root)) {
            return nothingOpened; // a new world: nothing is protected
        }
        // R18: never touch the level.dat of a world another server holds. The probe keeps session.lock while the
        // guard is decided and written, and releases it before returning, so that Paper can take it later in Main
        // (after Bootstrap.bootStrap, the EULA check, Services.create: probably seconds; that gap is accepted, T12-a).
        try (SessionLock lock = SessionLock.probe(root)) {
            if (lock.inUse()) {
                log.warning(world + " " + lock.describeUse() + ". Strata leaves its level.dat exactly as it is; this"
                        + " server will refuse to open the world (Paper's own session.lock)");
                return nothingOpened;
            }
            return guardFreeWorld(nothingOpened, launch, root, world, configFile, gate, log);
        }
    }

    /** {@link #guardMainWorld} for a world no other server holds, while this JVM holds its {@code session.lock}. */
    private static Handover guardFreeWorld(Handover nothingOpened, ServerLaunch launch, Path root, String world,
            Path configFile, Function<Compatibility, PaperVersionGate.Decision> gate, GuardLog log) {
        LevelDatHooks hooks = nothingOpened.hooks();
        boolean armed;
        try {
            armed = WorldGuard.isArmed(root);
        } catch (IOException e) {
            log.severe(world + ": level.dat cannot be read (" + e.getMessage() + "); Strata leaves it as it is."
                    + (Files.exists(root.resolve(WorldGuard.LEVEL_DAT_OLD)) ? " The server puts level.dat_old in its"
                    + " place. If it then stops because of an 'incompatible version', start it once more" : ""));
            return nothingOpened;
        }
        if (!GuardKeeper.holdsStrataData(root, log)) {
            if (armed) {
                removeStaleGuard(root, world, log);
            }
            return nothingOpened;
        }

        Optional<String> refusal = refusal(launch, root, configFile, gate, log);
        if (refusal.isPresent()) {
            if (armed) {
                log.severe(staysProtected(world) + ": " + refusal.get());
                return nothingOpened;
            }
            // Paper opens it; the plugin finds the same reason, arms the world and halts the server. It does not look
            // at the upgrade options: Paper 26.x stops at them itself ("not yet implemented"), and ignores a lone
            // --eraseCache.
        } else {
            try {
                if (hooks != null) {
                    openArmed(root, world, hooks, log);
                } else if (armed) {
                    openDisarmed(root, world, log);
                }
            } catch (IOException e) {
                if (armed) {
                    log.severe(staysProtected(world) + ": its protection cannot be lifted: " + e.getMessage());
                    return nothingOpened;
                }
                log.severe(world + " holds Strata data but cannot be protected against servers without Strata: "
                        + e.getMessage());
            }
        }
        nothingOpened.exitGuard().add(root);
        return new Handover(nothingOpened.exitGuard(), launch, root, hooks);
    }

    private static String staysProtected(String world) {
        return world + " holds Strata data and stays protected, so the server will refuse to open it ('This world was"
                + " created by an incompatible version')";
    }

    private static void removeStaleGuard(Path root, String world, GuardLog log) {
        try {
            WorldGuard.disarm(root);
            log.info(world + " was protected against servers without Strata but holds no Strata data; the"
                    + " protection was removed");
        } catch (IOException e) {
            log.severe(world + " is protected against servers without Strata and holds no Strata data, but the"
                    + " protection cannot be removed: " + e.getMessage());
        }
    }

    /** Mode A: lifts the guard on disk, for Paper to open the world. */
    private static void openDisarmed(Path root, String world, GuardLog log) throws IOException {
        Optional<IOException> oldFile = WorldGuard.disarmForServer(root);
        oldFile.ifPresent(e -> log.warning(oldFileProblem(world, e)));
        log.info(world + " holds Strata data: its protection against servers without Strata is lifted for this run"
                + " and put back once the server has started");
    }

    /**
     * Mode B: {@code level.dat} is armed on disk, now if it was not, and stays so; only this server reads the
     * original series.
     */
    private static void openArmed(Path root, String world, LevelDatHooks hooks, GuardLog log) throws IOException {
        try {
            WorldGuard.arm(root);
        } catch (IOException e) {
            if (!WorldGuard.isArmed(root)) {
                throw e;
            }
            log.warning(oldFileProblem(world, e));
        }
        WorldGuard.originalSeries(root); // without it Paper cannot be told what to read: the world stays closed
        hooks.guard(root);
        hooks.open(root);
        log.info(world + " holds Strata data: this server opens it through the Strata agent, and it stays protected"
                + " against servers without Strata all the time");
    }

    private static String oldFileProblem(String world, IOException e) {
        return world + ": the server can read level.dat, but level.dat_old, the copy it falls back to, has a problem ("
                + e.getMessage() + "). The server's next save replaces it";
    }

    /** Why Strata will not run in the world, if it will not; see the class description. */
    private static Optional<String> refusal(ServerLaunch launch, Path root, Path configFile,
            Function<Compatibility, PaperVersionGate.Decision> gate, GuardLog log) {
        if (launch.upgrades()) {
            return Optional.of("the server was started with " + String.join(", ", launch.upgradeOptions().stream()
                    .map(o -> "--" + o).toList()) + ", and Minecraft's world upgrade does not know Strata's files."
                    + " Start the server without it; to upgrade the world, convert it back with 'strata-cli export'"
                    + " first");
        }
        StrataConfig config;
        try {
            config = readConfig(configFile);
        } catch (IOException | InvalidConfigurationException | StrataConfig.InvalidConfigException e) {
            return Optional.of(configFile + ": " + e.getMessage() + ". Fix plugins/Strata/config.yml");
        }
        PaperVersionGate.Decision decision = gate.apply(config.paperCompatibility());
        if (!decision.allowed()) {
            return Optional.of(decision.reason());
        }
        if (config.mode() == Mode.OFF) {
            return Optional.of("'mode' is OFF in plugins/Strata/config.yml. Set it to LAZY or STRATA_ONLY, or convert"
                    + " the world back with 'strata-cli export'");
        }
        List<String> excluded = excludedWorldsWithStrataData(root, launch.levelName(), config, log);
        if (!excluded.isEmpty()) {
            return Optional.of(String.join(", ", excluded) + " hold Strata data but are not listed in 'worlds' in"
                    + " plugins/Strata/config.yml. List them, or convert them back with 'strata-cli export'");
        }
        return Optional.empty();
    }

    /** {@code config.yml} as the plugin reads it; the defaults if there is none yet. */
    static StrataConfig readConfig(Path file)
            throws IOException, InvalidConfigurationException, StrataConfig.InvalidConfigException {
        if (!Files.exists(file)) {
            return StrataConfig.DEFAULTS;
        }
        YamlConfiguration yaml = new YamlConfiguration();
        yaml.load(file.toFile());
        return StrataConfig.from(yaml);
    }

    /**
     * The worlds of {@code root} that hold Strata data and that {@code config} does not list, under any of the names of
     * {@link WorldNames}: every dimension below {@code dimensions/} ({@link DimensionFolders}) and the old layout
     * ({@code region}, {@code DIM-1}, {@code DIM1} in the world folder).
     */
    static List<String> excludedWorldsWithStrataData(Path root, String levelName, StrataConfig config,
            GuardLog log) {
        if (config.worlds().contains("*")) {
            return List.of();
        }
        List<String> excluded = new ArrayList<>();
        List<Path> folders = new ArrayList<>();
        Path dimensions = root.resolve("dimensions");
        try {
            folders.addAll(DimensionFolders.find(dimensions));
        } catch (IOException e) {
            return List.of("the worlds in " + dimensions + " (the folder cannot be read: " + e.getMessage() + ")");
        }
        folders.add(root.resolve("DIM-1"));
        folders.add(root.resolve("DIM1"));
        for (Path folder : folders) {
            List<String> names = WorldNames.of(root, levelName, folder);
            if (GuardKeeper.holdsStrataData(folder, log) && !config.appliesToAny(names)) {
                excluded.add("'" + names.getFirst() + "'");
            }
        }
        boolean legacyOverworld = Stream.of("region", "entities", "poi")
                .anyMatch(storage -> GuardKeeper.storageHoldsStrataData(root.resolve(storage), log));
        if (legacyOverworld && !config.appliesToAny(WorldNames.of(root, levelName, root))) {
            excluded.add("'" + levelName + "'");
        }
        return excluded;
    }

    /** {@link PaperVersionGate} for the running server, before Bukkit exists. */
    private static PaperVersionGate.Decision decide(Compatibility mode) {
        ServerBuildInfo build = ServerBuildInfo.buildInfo();
        return PaperVersionGate.decide(build.minecraftVersionId(), build.buildNumber(), mode,
                Boolean.getBoolean("strata.allowUntestedPaper"), () -> {
                    Optional<Path> jar = PaperFingerprint.locateServerJar(build.getClass().getClassLoader());
                    if (jar.isEmpty()) {
                        return Optional.empty();
                    }
                    try {
                        return Optional.of(PaperFingerprint.compute(jar.get()));
                    } catch (IOException e) {
                        throw new IllegalStateException(e.getMessage(), e);
                    }
                }, PaperFingerprint.loadTested());
    }
}
