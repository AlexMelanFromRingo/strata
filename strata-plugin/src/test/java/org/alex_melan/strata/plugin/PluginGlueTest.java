package org.alex_melan.strata.plugin;

import static org.alex_melan.strata.plugin.TestSupport.NOW;
import static org.alex_melan.strata.plugin.TestSupport.config;
import static org.alex_melan.strata.plugin.TestSupport.payload;
import static org.alex_melan.strata.plugin.TestSupport.rawEnvelope;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.lang.classfile.ClassFile;
import java.lang.constant.ClassDesc;
import java.lang.reflect.Proxy;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.alex_melan.strata.format.StorageType;
import org.alex_melan.strata.plugin.TestSupport.CapturedLog;
import org.alex_melan.strata.plugin.TestSupport.FakeHalt;
import org.alex_melan.strata.plugin.TestSupport.FakeShutdown;
import org.bukkit.World;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The thin glue that does not need a running server: adapter loading, world selection, data detection. */
class PluginGlueTest {

    @TempDir
    Path tmp;

    private final CapturedLog log = new CapturedLog();
    private final FakeShutdown shutdown = new FakeShutdown();
    private final FakeHalt halt = new FakeHalt();
    private final StrataBootstrapTest.RecordingLog guardLog = new StrataBootstrapTest.RecordingLog();

    /** Records the worlds it is installed into; a world named "boom" makes it fail. */
    public static final class RecordingAdapter implements PaperAdapter {
        static final List<String> INSTALLED = new ArrayList<>();

        @Override
        public void install(World world, StrataBackend backend) {
            if (world.getName().equals("boom")) {
                throw new IllegalStateException("region storage already in use");
            }
            if (world.getName().equals("half")) {
                throw new PartialInstallException("some are Strata's", new StackOverflowError());
            }
            INSTALLED.add(world.getName());
        }
    }

    public static final class NotAnAdapter {}

    public static final class FailingConstructor implements PaperAdapter {
        public FailingConstructor() {
            throw new IllegalStateException("cannot reflect on this JVM");
        }

        @Override
        public void install(World world, StrataBackend backend) {}
    }

    private World world(String name) {
        return world(name, tmp.resolve(name));
    }

    private static World world(String name, Path folder) {
        return (World) Proxy.newProxyInstance(World.class.getClassLoader(), new Class<?>[] {World.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getName" -> name;
                    case "getWorldPath" -> folder;
                    case "toString" -> "World[" + name + "]";
                    case "hashCode" -> name.hashCode();
                    case "equals" -> proxy == args[0];
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }

    @Test
    void adapterLoaderInstantiatesTheDecidedClass() throws AdapterLoader.AdapterLoadException {
        PaperAdapter adapter = AdapterLoader.load(RecordingAdapter.class.getName(), getClass().getClassLoader());

        assertThat(adapter).isInstanceOf(RecordingAdapter.class);
    }

    @Test
    void adapterLoaderExplainsWhatIsWrong() {
        ClassLoader loader = getClass().getClassLoader();

        assertThatThrownBy(() -> AdapterLoader.load("org.alex_melan.strata.paper.v99.Adapter", loader))
                .isInstanceOf(AdapterLoader.AdapterLoadException.class)
                .hasMessageContaining("org.alex_melan.strata.paper.v99.Adapter")
                .hasMessageContaining("not found");
        assertThatThrownBy(() -> AdapterLoader.load(NotAnAdapter.class.getName(), loader))
                .isInstanceOf(AdapterLoader.AdapterLoadException.class)
                .hasMessageContaining("PaperAdapter");
        assertThatThrownBy(() -> AdapterLoader.load(FailingConstructor.class.getName(), loader))
                .isInstanceOf(AdapterLoader.AdapterLoadException.class)
                .hasMessageContaining("cannot reflect on this JVM");
    }

    /** The worlds that {@link WorldInitListener} reported as installed. */
    private final List<World> installed = new java.util.ArrayList<>();

    private GuardKeeper keeper() {
        StrataBootstrapTest.RecordingLog guardLog = new StrataBootstrapTest.RecordingLog();
        ExitGuard exit = new ExitGuard(guardLog, () -> false, java.time.Duration.ofSeconds(1), hook -> {});
        return new GuardKeeper(guardLog, exit, Runnable::run, java.util.Optional::empty, null);
    }

    private WorldInitListener listener(StrataConfig cfg, StrataBackend backend, GuardKeeper keeper) {
        return listener(cfg, backend, keeper, false);
    }

    /** {@code worldsLoadedAtEnable}: the plugin was enabled into a running server (/reload, a plugin manager). */
    private WorldInitListener listener(StrataConfig cfg, StrataBackend backend, GuardKeeper keeper,
            boolean worldsLoadedAtEnable) {
        StrataStop stop =
                new StrataStop(StrataStop.serverStarted(worldsLoadedAtEnable, keeper), keeper, shutdown, halt);
        return new WorldInitListener(cfg, new RecordingAdapter(), backend, stop, log.logger(), keeper,
                installed::add);
    }

    /** Makes {@code folder} unreadable; false where permissions do not apply (not POSIX, or running as root). */
    static boolean lockOut(Path folder) throws IOException {
        if (!folder.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            return false;
        }
        Files.setPosixFilePermissions(folder, java.nio.file.attribute.PosixFilePermissions.fromString("---------"));
        return !Files.isReadable(folder);
    }

    static void unlock(Path folder) throws IOException {
        Files.setPosixFilePermissions(folder, java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));
    }

    /** A world folder of its own (level.dat) that holds Strata data, so that its guard can be observed. */
    private Path worldWithStrataData(String name) throws IOException {
        Path folder = Files.createDirectories(tmp.resolve(name).resolve("region"));
        Files.write(folder.resolve("r.0.0.strata"), new byte[8]);
        StrataBootstrapTest.writeLevelDat(tmp.resolve(name));
        return tmp.resolve(name);
    }

    @Test
    void worldInitInstallsIntoSelectedWorldsAndKeepsThemArmed() {
        RecordingAdapter.INSTALLED.clear();
        StrataConfig cfg = new StrataConfig(Mode.LAZY, 3, true, 256, 0.25, 262_144, List.of("world", "boom"),
                Compatibility.FINGERPRINT, CorruptChunkPolicy.QUARANTINE);
        StrataBackend backend = new StrataBackend(cfg, log.logger(), shutdown, () -> NOW);
        GuardKeeper keeper = keeper();
        WorldInitListener listener = listener(cfg, backend, keeper);

        listener.handle(world("world"));
        listener.handle(world("world_nether")); // not selected, and it holds no Strata data
        assertThat(RecordingAdapter.INSTALLED).containsExactly("world");
        assertThat(shutdown.reasons).isEmpty();
        assertThat(backend.existingWorld(tmp.resolve("world"))).isPresent(); // created before the adapter runs
        assertThat(backend.existingWorld(tmp.resolve("world_nether"))).isEmpty();
        assertThat(keeper.roots()).containsExactly(tmp.resolve("world")); // kept armed from now on

        keeper.close();
    }

    // ---- ruling R15: a world with Strata data that cannot get Strata ----------------------------------------------

    @Test
    void aFailureDuringStartupHaltsTheJvmAtOnceWithTheWorldArmed() throws IOException {
        StrataConfig cfg = config(Mode.LAZY);
        StrataBackend backend = new StrataBackend(cfg, log.logger(), shutdown, () -> NOW);
        Path boom = worldWithStrataData("boom");
        GuardKeeper keeper = keeper(); // the server has not finished starting: no ServerLoadEvent yet

        listener(cfg, backend, keeper).handle(world("boom"));

        // Bukkit.shutdown() would let the startup go on loading the world without Strata; halt stops it now
        assertThat(halt.reasons).singleElement().satisfies(r -> assertThat(r).contains("boom")
                .contains("region storage already in use"));
        assertThat(shutdown.reasons).isEmpty();
        assertThat(org.alex_melan.strata.format.guard.WorldGuard.isArmed(boom)).isTrue(); // no exit hook runs
        keeper.close();
    }

    @Test
    void aHalfInstalledWorldStopsTheServerEvenWithoutStrataData() throws IOException {
        // Some of its storages would write .strata files from now on, the others .mca files
        Files.createDirectories(tmp.resolve("half").resolve("region"));
        StrataBootstrapTest.writeLevelDat(tmp.resolve("half"));
        StrataConfig cfg = config(Mode.LAZY);
        StrataBackend backend = new StrataBackend(cfg, log.logger(), shutdown, () -> NOW);
        GuardKeeper keeper = keeper();

        listener(cfg, backend, keeper).handle(world("half"));

        assertThat(halt.reasons).singleElement().satisfies(r -> assertThat(r).contains("half")
                .contains("partly installed"));
        assertThat(org.alex_melan.strata.format.guard.WorldGuard.isArmed(tmp.resolve("half"))).isTrue();
        keeper.close();
    }

    @Test
    void aFailureAfterStartupStopsTheServerGracefully() throws IOException {
        StrataConfig cfg = config(Mode.LAZY);
        StrataBackend backend = new StrataBackend(cfg, log.logger(), shutdown, () -> NOW);
        Path boom = worldWithStrataData("boom");
        GuardKeeper keeper = keeper();
        keeper.activate(); // ServerLoadEvent: a world created now comes from a plugin (Multiverse...)

        listener(cfg, backend, keeper).handle(world("boom"));

        assertThat(shutdown.reasons).singleElement().satisfies(r -> assertThat(r).contains("boom")
                .contains("region storage already in use"));
        assertThat(halt.reasons).isEmpty();
        assertThat(keeper.roots()).containsExactly(boom);
        assertThat(org.alex_melan.strata.format.guard.WorldGuard.isArmed(boom)).isTrue();
        keeper.close();
    }

    @Test
    void aPluginEnabledIntoARunningServerNeverHalts() throws IOException {
        // ruling R16: /reload or a plugin manager enables Strata while the worlds are loaded. Its keeper never sees
        // ServerLoadEvent, but the server is running: a halt would lose everything since the last save.
        StrataConfig cfg = config(Mode.LAZY);
        StrataBackend backend = new StrataBackend(cfg, log.logger(), shutdown, () -> NOW);
        worldWithStrataData("boom");
        GuardKeeper keeper = keeper();

        listener(cfg, backend, keeper, true).handle(world("boom"));

        assertThat(keeper.serverStarted()).isFalse(); // this keeper's own signal would have said "starting"
        assertThat(halt.reasons).isEmpty();
        assertThat(shutdown.reasons).singleElement().satisfies(r -> assertThat(r).contains("boom"));
        keeper.close();
    }

    @Test
    void anExcludedWorldWhoseFolderCannotBeScannedIsTakenToHoldStrataData() throws IOException {
        RecordingAdapter.INSTALLED.clear();
        StrataConfig cfg = new StrataConfig(Mode.LAZY, 3, true, 256, 0.25, 262_144, List.of("world"),
                Compatibility.FINGERPRINT, CorruptChunkPolicy.QUARANTINE);
        StrataBackend backend = new StrataBackend(cfg, log.logger(), shutdown, () -> NOW);
        Path locked = Files.createDirectories(tmp.resolve("arena/region"));
        GuardKeeper keeper = keeper();
        try {
            org.junit.jupiter.api.Assumptions.assumeTrue(lockOut(locked), "permissions do not apply here");

            listener(cfg, backend, keeper).handle(world("arena"));

            // never "no data" by error: it gets Strata and the server stops, as for an excluded world with data
            assertThat(RecordingAdapter.INSTALLED).containsExactly("arena");
            assertThat(shutdown.reasons).singleElement().satisfies(r -> assertThat(r).contains("arena")
                    .contains("may hold Strata data").doesNotContain("' holds Strata data"));
            assertThat(log.messages(java.util.logging.Level.WARNING)).anySatisfy(m -> assertThat(m)
                    .contains(tmp.resolve("arena").toString()).contains("assumes it does"));
        } finally {
            unlock(locked);
            keeper.close();
        }
    }

    @Test
    void aFailureInAWorldWithoutStrataDataStopsNothing() {
        StrataConfig cfg = config(Mode.LAZY);
        StrataBackend backend = new StrataBackend(cfg, log.logger(), shutdown, () -> NOW);
        GuardKeeper keeper = keeper();

        listener(cfg, backend, keeper).handle(world("boom")); // no .strata file: it runs as a vanilla world

        assertThat(halt.reasons).isEmpty();
        assertThat(shutdown.reasons).isEmpty();
        assertThat(keeper.roots()).isEmpty(); // and it is not armed: there is nothing to protect
        assertThat(log.messages(java.util.logging.Level.SEVERE)).anySatisfy(m -> assertThat(m).contains("boom"));
        keeper.close();
    }

    @Test
    void anExcludedWorldThatHoldsStrataDataGetsStrataAnywayAndStopsTheServer() throws IOException {
        RecordingAdapter.INSTALLED.clear();
        StrataConfig cfg = new StrataConfig(Mode.LAZY, 3, true, 256, 0.25, 262_144, List.of("world"),
                Compatibility.FINGERPRINT, CorruptChunkPolicy.QUARANTINE);
        StrataBackend backend = new StrataBackend(cfg, log.logger(), shutdown, () -> NOW);
        Files.createDirectories(tmp.resolve("arena/region"));
        Files.write(tmp.resolve("arena/region/r.0.0.strata"), new byte[8]);
        GuardKeeper keeper = keeper();

        listener(cfg, backend, keeper).handle(world("arena"));

        // its chunks are read through Strata (not regenerated) until the server has stopped
        assertThat(RecordingAdapter.INSTALLED).containsExactly("arena");
        assertThat(shutdown.reasons).singleElement().satisfies(r -> assertThat(r).contains("arena")
                .contains("'worlds'").contains("Strata data"));
        assertThat(halt.reasons).isEmpty(); // Strata serves its chunks: no need to halt even during the startup
        assertThat(keeper.roots()).containsExactly(tmp.resolve("arena"));
        keeper.close();
    }

    @Test
    void strataDataIsFoundInAnyWorldOfTheContainer() throws IOException {
        Path container = Files.createDirectories(tmp.resolve("server"));
        Files.createDirectories(container.resolve("plugins/Strata"));
        Files.writeString(container.resolve("plugins/Strata/r.0.0.strata"), "not a world");
        Path world = Files.createDirectories(container.resolve("world"));
        Files.writeString(world.resolve("level.dat"), "x");
        Files.createDirectories(world.resolve("region"));
        Files.writeString(world.resolve("region/r.0.0.mca"), "");

        assertThat(StrataPlugin.worldsHoldStrataData(container, null, guardLog)).isFalse();

        Path nether = Files.createDirectories(world.resolve("dimensions/minecraft/the_nether/entities"));
        Files.writeString(nether.resolve("r.-1.2.strata"), "");
        assertThat(StrataPlugin.worldsHoldStrataData(container, null, guardLog)).isTrue();
    }

    @Test
    void strataDataIsFoundInALegacyWorldFolder() throws IOException {
        Path container = Files.createDirectories(tmp.resolve("server"));
        Path world = Files.createDirectories(container.resolve("world_nether"));
        Files.writeString(world.resolve("level.dat"), "x");
        Files.createDirectories(world.resolve("DIM-1/poi"));
        Files.writeString(world.resolve("DIM-1/poi/r.0.0.strata"), "");

        assertThat(StrataPlugin.worldsHoldStrataData(container, null, guardLog)).isTrue();
        assertThat(StrataPlugin.worldsHoldStrataData(tmp.resolve("missing"), null, guardLog)).isFalse();
    }

    @Test
    void aWorldThatCannotBeScannedCountsAsHoldingStrataData() throws IOException {
        Path container = Files.createDirectories(tmp.resolve("server"));
        Path world = Files.createDirectories(container.resolve("world"));
        Files.writeString(world.resolve("level.dat"), "x");
        Path locked = Files.createDirectories(world.resolve("dimensions"));
        try {
            org.junit.jupiter.api.Assumptions.assumeTrue(lockOut(locked), "permissions do not apply here");

            assertThat(StrataPlugin.worldsWithStrataData(container, null, guardLog))
                    .containsExactly(world.toAbsolutePath().normalize());
            assertThat(guardLog.warnings()).anySatisfy(m -> assertThat(m).contains(world.toString()));
        } finally {
            unlock(locked);
        }
    }

    @Test
    void aWorldContainerThatCannotBeListedMayHoldStrataData() throws IOException {
        Path container = Files.createDirectories(tmp.resolve("server"));
        try {
            org.junit.jupiter.api.Assumptions.assumeTrue(lockOut(container), "permissions do not apply here");

            // which world the server opens is not known, and the worlds cannot be seen: never "no data" (T9/T12)
            assertThat(StrataPlugin.worldsWithStrataData(container, null, guardLog))
                    .containsExactly(container.toAbsolutePath().normalize());
            assertThat(guardLog.warnings()).anySatisfy(m -> assertThat(m).contains(container.toString())
                    .contains("assumes"));
        } finally {
            unlock(container);
        }
    }

    @Test
    void aWorldWithOnlyTheOldLevelDatIsOpenedByTheServerToo() throws IOException {
        Path world = worldWithStrataData("world");
        Files.move(world.resolve("level.dat"), world.resolve("level.dat_old")); // Paper falls back to it

        assertThat(StrataPlugin.worldsWithStrataData(tmp, world, guardLog)).containsExactly(world);
        assertThat(StrataPlugin.worldsWithStrataData(tmp, null, guardLog)).containsExactly(world);
    }

    /** The server would make a new level.dat, and new chunks where Strata's are. */
    @Test
    void theMainWorldCountsEvenWithoutALevelDat() throws IOException {
        Path world = worldWithStrataData("world");
        Files.delete(world.resolve("level.dat"));

        assertThat(StrataPlugin.worldsWithStrataData(tmp, world, guardLog)).containsExactly(world);
        assertThat(StrataPlugin.worldsWithStrataData(tmp, tmp.resolve("new"), guardLog)).isEmpty();
    }

    // ---- ruling R27: only the worlds the server opens, only the paths Strata writes ---------------------------------

    @Test
    void aBackupNextToAnExportedWorldIsNotAWorldTheServerOpens() throws IOException {
        Path container = Files.createDirectories(tmp.resolve("server"));
        Path world = Files.createDirectories(container.resolve("world"));
        StrataBootstrapTest.writeLevelDat(world);
        Files.createDirectories(world.resolve("dimensions/minecraft/overworld/region"));
        Path backup = Files.createDirectories(container.resolve("world-backup"));
        StrataBootstrapTest.writeLevelDat(backup);
        Files.createDirectories(backup.resolve("dimensions/minecraft/overworld/region"));
        Files.write(backup.resolve("dimensions/minecraft/overworld/region/r.0.0.strata"), new byte[8]);

        assertThat(StrataPlugin.worldsWithStrataData(container, world, guardLog)).isEmpty(); // mode OFF: no halt

        Files.write(world.resolve("dimensions/minecraft/overworld/region/r.0.0.strata"), new byte[8]);
        assertThat(StrataPlugin.worldsWithStrataData(container, world, guardLog))
                .containsExactly(world.toAbsolutePath().normalize()); // real data still halts
        // without knowing which world the server opens, every world of the container counts (as before)
        assertThat(StrataPlugin.worldsWithStrataData(container, null, guardLog)).hasSize(2);
    }

    @Test
    void unreadableFoldersThatStrataNeverWritesAreNoStrataData() throws IOException {
        Path container = Files.createDirectories(tmp.resolve("server"));
        Path world = Files.createDirectories(container.resolve("world"));
        StrataBootstrapTest.writeLevelDat(world);
        List<Path> locked = new ArrayList<>();
        for (String name : List.of("lost+found", ".snapshots")) {
            locked.add(Files.createDirectories(world.resolve(name)));
        }
        try {
            for (Path folder : locked) {
                org.junit.jupiter.api.Assumptions.assumeTrue(lockOut(folder), "permissions do not apply here");
            }

            assertThat(StrataPlugin.worldsWithStrataData(container, world, guardLog)).isEmpty();
            assertThat(GuardKeeper.holdsStrataData(world, guardLog)).isFalse();
            assertThat(guardLog.warnings()).isEmpty();
        } finally {
            for (Path folder : locked) {
                unlock(folder);
            }
        }
    }

    @Test
    void theReasonForAStopNamesTheWorlds() {
        Path a = tmp.resolve("world");
        Path b = tmp.resolve("other");

        assertThat(StrataPlugin.describeWorlds(List.of(a))).contains("'world'").contains(a.toString());
        assertThat(StrataPlugin.describeWorlds(List.of(a, b))).contains("'world'").contains("'other'");
    }

    // ---- P-I3: world names without case ---------------------------------------------------------------------------

    @Test
    void aWorldListedInAnotherCaseIsSelected() throws IOException {
        RecordingAdapter.INSTALLED.clear();
        StrataConfig cfg = new StrataConfig(Mode.LAZY, 3, true, 256, 0.25, 262_144, List.of("World"),
                Compatibility.FINGERPRINT, CorruptChunkPolicy.QUARANTINE);
        StrataBackend backend = new StrataBackend(cfg, log.logger(), shutdown, () -> NOW);
        worldWithStrataData("world");
        GuardKeeper keeper = keeper();

        listener(cfg, backend, keeper).handle(world("world"));

        assertThat(RecordingAdapter.INSTALLED).containsExactly("world");
        assertThat(shutdown.reasons).isEmpty(); // no "not listed" stop: the bootstrapper agreed too
        assertThat(halt.reasons).isEmpty();
        keeper.close();
    }

    @Test
    void aWorldIsSelectedByEveryNameTheBootstrapperKnowsItBy() throws IOException {
        // the bootstrapper sees only folders; both must agree on "is it listed", or the server stops for nothing
        RecordingAdapter.INSTALLED.clear();
        StrataConfig cfg = new StrataConfig(Mode.LAZY, 3, true, 256, 0.25, 262_144,
                List.of("My World", "baz", "main_nether"), Compatibility.FINGERPRINT, CorruptChunkPolicy.QUARANTINE);
        StrataBackend backend = new StrataBackend(cfg, log.logger(), shutdown, () -> NOW);
        GuardKeeper keeper = keeper();
        WorldInitListener listener = listener(cfg, backend, keeper);
        StrataBootstrapTest.writeLevelDat(Files.createDirectories(tmp.resolve("main")));
        for (String[] w : new String[][] {{"my world", "minecraft/my_world"}, {"custom", "foo/bar/baz"},
                {"worlds/main_nether", "minecraft/the_nether"}, {"other", "minecraft/other"}}) {
            Path folder = tmp.resolve("main/dimensions").resolve(w[1]);
            listener.handle(world(w[0], folder));
        }

        assertThat(RecordingAdapter.INSTALLED).containsExactly("my world", "custom", "worlds/main_nether");
        keeper.close();
    }

    // ---- a config.yml that is not valid YAML ------------------------------------------------------------------------

    @Test
    void aConfigFileWithASyntaxErrorIsRefusedNotReplacedByDefaults() throws Exception {
        Path file = Files.writeString(tmp.resolve("config.yml"), "mode: [lazy\n");

        assertThatThrownBy(() -> StrataPlugin.loadConfig(file, "plugins/Strata/config.yml"))
                .isInstanceOf(StrataPlugin.ConfigProblem.class)
                .hasMessageStartingWith("plugins/Strata/config.yml: ");

        Files.writeString(file, "mode: strata-only\n");
        assertThat(StrataPlugin.loadConfig(file, "config.yml").mode()).isEqualTo(Mode.STRATA_ONLY);
    }

    @Test
    void preloadedClassesSurviveTheClosedClassLoader() throws Exception {
        Path jar = tmp.resolve("plugin.jar");
        try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(jar))) {
            for (String name : List.of("org/alex_melan/strata/plugin/Kept", "org/alex_melan/strata/plugin/Kept$Inner",
                    "other/Skipped")) {
                out.putNextEntry(new ZipEntry(name + ".class"));
                out.write(ClassFile.of().build(ClassDesc.ofInternalName(name),
                        cb -> cb.withFlags(ClassFile.ACC_PUBLIC)));
                out.closeEntry();
            }
            out.putNextEntry(new ZipEntry("META-INF/versions/22/org/alex_melan/strata/plugin/Kept.class"));
            out.write(new byte[] {1, 2, 3});
            out.closeEntry();
        }
        URLClassLoader loader = new URLClassLoader(new URL[] {jar.toUri().toURL()}, null);

        int loaded = ClassPreloader.preload(jar, loader, List.of("org/alex_melan/strata/plugin/"));
        loader.close(); // what Paper does when it disables the plugin

        assertThat(loaded).isEqualTo(2);
        assertThat(Class.forName("org.alex_melan.strata.plugin.Kept$Inner", false, loader)).isNotNull();
        assertThatThrownBy(() -> Class.forName("other.Skipped", false, loader))
                .isInstanceOf(ClassNotFoundException.class);
    }

    @Test
    void statusShowsTheCountersOfEveryWorld() throws IOException {
        StrataBackend strata = new StrataBackend(config(Mode.LAZY), log.logger(), shutdown, () -> NOW);
        assertThat(StrataCommand.statusLines(strata.worlds())).containsExactly("Strata is not active in any world");

        WorldBackend world = strata.world(Files.createDirectories(tmp.resolve("survival")));
        RegionBridge bridge = world.acquire(StorageType.CHUNK, tmp.resolve("survival/region"), 0, 0, false);
        byte[] raw = payload(1, 4096);
        bridge.writeEnvelope(0, 0, TestSupport.envelope(world.encoder(StorageType.CHUNK).encode(raw, 0, raw.length)));
        bridge.writeEnvelope(1, 0, rawEnvelope(payload(2, 1024)));
        world.metrics().recordGenerated();

        List<String> lines = StrataCommand.statusLines(strata.worlds());

        assertThat(String.join("\n", lines))
                .contains("World survival: mode LAZY, 1 open region files")
                .contains("0 read, 2 written, 1 generated")
                .contains("5.0 KiB NBT")
                .contains("encode p50/p99")
                .contains("errors: 0, quarantined: 0");
        world.release(bridge);
    }
}
