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
 *   <tr><td>not armed</td><td>nothing to do</td></tr>
 *   <tr><td>armed, but no Strata data in the world</td><td>lifted for good (a stale guard)</td></tr>
 *   <tr><td>{@code --forceUpgrade}, {@code --eraseCache} or {@code --recreateRegionFiles}</td><td>stays</td></tr>
 *   <tr><td>{@code plugins/Strata/config.yml} cannot be read or is invalid</td><td>stays</td></tr>
 *   <tr><td>{@link PaperVersionGate} refuses this Paper build</td><td>stays</td></tr>
 *   <tr><td>{@code mode: OFF}</td><td>stays</td></tr>
 *   <tr><td>a dimension with Strata data belongs to a world not listed in {@code worlds}</td><td>stays</td></tr>
 *   <tr><td>otherwise</td><td>lifted for this run</td></tr>
 * </table>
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
 * <p><b>Known limits (accepted, ruling T12-a).</b> From here until the server has started, {@code level.dat} is
 * unarmed on disk: a {@code kill -9} or power loss then leaves the world openable without Strata (see
 * {@link GuardKeeper}). The command line is read as {@link ServerLaunch} describes, with its limits. If the plugin is
 * then never created, or fails to load outside {@code onEnable}'s own error handling, nothing stops the server: the
 * worlds run without Strata until it stops (vanilla writes regenerated chunks to {@code .mca}, never touching the
 * {@code .strata} files), and the {@link ExitGuard} arms them again when the JVM exits, after waiting up to 30 s for
 * the server's last save.
 */
public final class StrataBootstrap implements PluginBootstrap {

    private @Nullable Handover handover;

    /**
     * What the bootstrapper hands to the plugin.
     *
     * @param exitGuard arms the worlds when the JVM exits
     * @param launch which world the server opens; null if unknown
     * @param disarmedRoot the world whose guard was lifted for this run; null if none
     */
    record Handover(ExitGuard exitGuard, @Nullable ServerLaunch launch, @Nullable Path disarmedRoot) {}

    /** {@link ServerLaunch#current()}, replaceable in tests. */
    @FunctionalInterface
    interface LaunchSource {
        ServerLaunch get() throws ServerLaunch.UnknownLaunchException;
    }

    @Override
    public void bootstrap(BootstrapContext context) {
        GuardLog log = GuardLog.of(context.getLogger());
        ExitGuard exitGuard = ExitGuard.forThisJvm(log);
        Handover result;
        try {
            result = guardMainWorld(ServerLaunch::current, context.getDataDirectory().resolve("config.yml"),
                    StrataBootstrap::decide, log, exitGuard);
        } catch (Throwable t) { // before anything was changed: a world that is armed stays armed and is refused
            log.severe("Strata's world guard failed before the worlds were loaded (" + t + "). A world protected by"
                    + " Strata stays protected, and the server will refuse to open it ('incompatible version')");
            result = new Handover(exitGuard, null, null);
        }
        handover = result;
        if (result.disarmedRoot() != null) {
            // The exit hook must work even if the plugin never runs and its class loader is closed by then.
            try {
                ClassPreloader.preload(context.getPluginSource(), StrataBootstrap.class.getClassLoader(),
                        List.of("org/alex_melan/strata/plugin/", "org/alex_melan/strata/format/"));
            } catch (IOException | RuntimeException e) {
                log.warning("Could not preload Strata's classes (" + e + "); protecting the world again when the"
                        + " server exits may fail if the plugin does not start");
            }
        }
    }

    @Override
    public JavaPlugin createPlugin(PluginProviderContext context) {
        return handover != null ? new StrataPlugin(handover) : new StrataPlugin();
    }

    /** The table in the class description. Never throws for a problem of the world, the files or the settings. */
    static Handover guardMainWorld(LaunchSource launchSource, Path configFile,
            Function<Compatibility, PaperVersionGate.Decision> gate, GuardLog log, ExitGuard exitGuard) {
        ServerLaunch launch;
        try {
            launch = launchSource.get();
        } catch (ServerLaunch.UnknownLaunchException e) {
            log.severe("Strata cannot tell which world this server opens: " + e.getMessage() + ". A world protected"
                    + " by Strata stays protected, and the server will refuse to open it ('This world was created by"
                    + " an incompatible version'). Start the server with the java launcher (java -jar paper.jar ...)");
            return new Handover(exitGuard, null, null);
        }
        Path root = launch.worldRoot().toAbsolutePath().normalize();
        String world = "World '" + launch.levelName() + "' (" + root + ")";
        if (!GuardKeeper.saved(root)) {
            return new Handover(exitGuard, launch, null); // a new world: nothing is protected
        }
        // R18: never touch the level.dat of a world another server holds. The probe keeps session.lock while the
        // guard is decided and written, and releases it before returning, so that Paper can take it later in Main
        // (after Bootstrap.bootStrap, the EULA check, Services.create: probably seconds; that gap is accepted, T12-a).
        try (SessionLock lock = SessionLock.probe(root)) {
            if (lock.inUse()) {
                log.warning(world + " is in use by another process (" + lock.describe() + "). Strata leaves its"
                        + " level.dat exactly as it is; this server will refuse to open the world (Paper's own"
                        + " session.lock)");
                return new Handover(exitGuard, launch, null);
            }
            return guardFreeWorld(launch, root, world, configFile, gate, log, exitGuard);
        }
    }

    /** {@link #guardMainWorld} for a world no other server holds, while this JVM holds its {@code session.lock}. */
    private static Handover guardFreeWorld(ServerLaunch launch, Path root, String world, Path configFile,
            Function<Compatibility, PaperVersionGate.Decision> gate, GuardLog log, ExitGuard exitGuard) {
        boolean armed;
        try {
            armed = WorldGuard.isArmed(root);
        } catch (IOException e) {
            log.severe(world + ": level.dat cannot be read (" + e.getMessage() + "); Strata leaves it as it is");
            return new Handover(exitGuard, launch, null);
        }
        if (!armed) {
            return new Handover(exitGuard, launch, null);
        }
        if (!GuardKeeper.holdsStrataData(root, log)) {
            try {
                WorldGuard.disarm(root);
                log.info(world + " was protected against servers without Strata but holds no Strata data; the"
                        + " protection was removed");
            } catch (IOException e) {
                log.severe(world + " is protected against servers without Strata and holds no Strata data, but the"
                        + " protection cannot be removed: " + e.getMessage());
            }
            return new Handover(exitGuard, launch, null);
        }

        Optional<String> refusal = refusal(launch, root, configFile, gate, log);
        if (refusal.isPresent()) {
            log.severe(world + " holds Strata data and stays protected, so the server will refuse to open it ('This"
                    + " world was created by an incompatible version'): " + refusal.get());
            return new Handover(exitGuard, launch, null);
        }
        try {
            WorldGuard.disarm(root);
        } catch (IOException e) {
            log.severe(world + " holds Strata data and stays protected, so the server will refuse to open it ('This"
                    + " world was created by an incompatible version'): its protection cannot be lifted: "
                    + e.getMessage());
            return new Handover(exitGuard, launch, null);
        }
        exitGuard.add(root);
        log.info(world + " holds Strata data: its protection against servers without Strata is lifted for this run"
                + " and put back once the server has started");
        return new Handover(exitGuard, launch, root);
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
     * The worlds of {@code root} that hold Strata data and that {@code config} does not list. A dimension folder
     * {@code dimensions/<namespace>/<path>} is the world Paper names after it ({@code PaperWorldLoader}): the main
     * world for {@code minecraft:overworld}, {@code <main>_nether}, {@code <main>_the_end}, {@code <main>_<ns>_<path>}
     * for other dimensions of data packs, and {@code <path>} for worlds of plugins (their default key). A path may have
     * several parts ({@code dimensions/foo/bar/baz}, ruling R34): every folder below {@code dimensions/} that holds a
     * storage folder is a dimension, and its path is also matched with {@code _} for {@code /} and by its last part.
     * Names are compared without case. The old layout ({@code region}, {@code DIM-1}, {@code DIM1} in the world folder)
     * counts too.
     */
    static List<String> excludedWorldsWithStrataData(Path root, String levelName, StrataConfig config,
            GuardLog log) {
        if (config.worlds().contains("*")) {
            return List.of();
        }
        List<String> excluded = new ArrayList<>();
        Path dimensions = root.resolve("dimensions");
        if (Files.isDirectory(dimensions)) {
            List<Path> folders;
            try {
                folders = dimensionFolders(dimensions);
            } catch (IOException e) {
                return List.of("the worlds in " + dimensions + " (the folder cannot be read: " + e.getMessage() + ")");
            }
            for (Path dimension : folders) {
                Path relative = dimensions.relativize(dimension);
                String namespace = relative.getName(0).toString();
                List<String> names = namespace.isEmpty()
                        ? List.of("the dimensions folder itself") // dimensions/region: no namespace; never listed
                        : relative.getNameCount() < 2
                        ? List.of(levelName + "_" + namespace, namespace) // dimensions/<ns>/region: no path at all
                        : dimensionNames(levelName, namespace,
                                relative.subpath(1, relative.getNameCount()).toString().replace('\\', '/'));
                if (GuardKeeper.holdsStrataData(dimension, log) && names.stream().noneMatch(n -> listed(config, n))) {
                    excluded.add("'" + names.getFirst() + "'");
                }
            }
        }
        boolean legacyOverworld = Stream.of("region", "entities", "poi")
                .map(root::resolve)
                .anyMatch(storage -> Files.isDirectory(storage) && GuardKeeper.storageHoldsStrataData(storage, log));
        if (legacyOverworld && !listed(config, levelName)) {
            excluded.add("'" + levelName + "'");
        }
        for (String[] legacy : new String[][] {{"DIM-1", "_nether"}, {"DIM1", "_the_end"}}) {
            Path folder = root.resolve(legacy[0]);
            String name = levelName + legacy[1];
            if (Files.isDirectory(folder) && GuardKeeper.holdsStrataData(folder, log) && !listed(config, name)) {
                excluded.add("'" + name + "'");
            }
        }
        return excluded;
    }

    private static List<String> dimensionNames(String levelName, String namespace, String path) {
        if (namespace.equals("minecraft")) {
            switch (path) {
                case "overworld" -> {
                    return List.of(levelName);
                }
                case "the_nether" -> {
                    return List.of(levelName + "_nether");
                }
                case "the_end" -> {
                    return List.of(levelName + "_the_end");
                }
                default -> {
                    // a world of a plugin (key minecraft:<name>) or another dimension of a data pack
                }
            }
        }
        if (!path.contains("/")) {
            return List.of(path, levelName + "_" + namespace + "_" + path);
        }
        String flat = path.replace('/', '_');
        String last = path.substring(path.lastIndexOf('/') + 1);
        return List.of(levelName + "_" + namespace + "_" + path, path, levelName + "_" + namespace + "_" + flat, flat,
                last);
    }

    /**
     * Every folder below {@code dimensions} that holds a storage folder ({@code region}, {@code entities},
     * {@code poi}), at any depth (R34), sorted. Storage folders are not walked into (R37). Links are followed; a link
     * back up is skipped.
     *
     * @throws IOException if a folder cannot be read
     */
    static List<Path> dimensionFolders(Path dimensions) throws IOException {
        java.util.TreeSet<Path> found = new java.util.TreeSet<>();
        Files.walkFileTree(dimensions, java.util.EnumSet.of(java.nio.file.FileVisitOption.FOLLOW_LINKS),
                Integer.MAX_VALUE, new java.nio.file.SimpleFileVisitor<>() {
                    @Override
                    public java.nio.file.FileVisitResult preVisitDirectory(Path dir,
                            java.nio.file.attribute.BasicFileAttributes attrs) {
                        Path parent = dir.getParent();
                        if (!dir.equals(dimensions) && parent != null
                                && WorldGuard.isStorageFolderName(String.valueOf(dir.getFileName()))) {
                            found.add(parent);
                            return java.nio.file.FileVisitResult.SKIP_SUBTREE; // its region files: not walked (R37)
                        }
                        return java.nio.file.FileVisitResult.CONTINUE;
                    }

                    @Override
                    public java.nio.file.FileVisitResult visitFileFailed(Path file, IOException e) throws IOException {
                        if (e instanceof java.nio.file.FileSystemLoopException
                                || e instanceof java.nio.file.NoSuchFileException) {
                            return java.nio.file.FileVisitResult.CONTINUE; // a link back up; vanished meanwhile
                        }
                        throw e;
                    }
                });
        return List.copyOf(found);
    }

    private static boolean listed(StrataConfig config, String name) {
        return config.appliesTo(name); // the same rule as the plugin's, without case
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
