package org.alex_melan.strata.plugin;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import org.alex_melan.strata.format.guard.WorldGuard;
import org.alex_melan.strata.format.nbt.CompoundTag;
import org.alex_melan.strata.format.nbt.NbtIo;
import org.alex_melan.strata.format.nbt.StringTag;
import org.alex_melan.strata.format.testutil.TestFiles;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The bootstrapper's decision table: when the main world's guard is lifted for this run, and when it stays. */
class StrataBootstrapTest {

    @TempDir
    Path server;

    private Path world;
    private Path config;
    private final RecordingLog log = new RecordingLog();
    private final List<Thread> hooks = new ArrayList<>();
    private ExitGuard exit;
    /** Mode B; null: mode A. */
    private LevelDatHooks agent;

    private static final Function<Compatibility, PaperVersionGate.Decision> TESTED_BUILD =
            mode -> new PaperVersionGate.Decision(true, "org.alex_melan.strata.paper.v26_3.Adapter",
                    "Tested Paper build: Paper 26.3 build 277");
    private static final Function<Compatibility, PaperVersionGate.Decision> UNTESTED_BUILD =
            mode -> mode == Compatibility.ALLOW_UNTESTED
                    ? new PaperVersionGate.Decision(true, "x", "UNTESTED Paper build")
                    : new PaperVersionGate.Decision(false, null, "Paper 26.3 build 999 is not a tested build");

    @BeforeEach
    void protectedWorldWithStrataData() throws IOException {
        world = Files.createDirectories(server.resolve("world"));
        writeLevelDat(world);
        Files.createDirectories(world.resolve("dimensions/minecraft/overworld/region"));
        Files.write(world.resolve("dimensions/minecraft/overworld/region/r.0.0.strata"), new byte[16]);
        WorldGuard.arm(world);
        config = Files.createDirectories(server.resolve("plugins/Strata")).resolve("config.yml");
        exit = new ExitGuard(log, () -> false, Duration.ofSeconds(1), hooks::add);
    }

    private StrataBootstrap.Handover bootstrap(Function<Compatibility, PaperVersionGate.Decision> gate,
            String... args) {
        return StrataBootstrap.guardMainWorld(() -> ServerLaunch.resolve(List.of(args), server), config, gate, log,
                exit, agent);
    }

    @Test
    void liftsTheGuardForThisRunWhenStrataCanOpenTheWorld() throws IOException {
        StrataBootstrap.Handover handover = bootstrap(TESTED_BUILD, "nogui");

        assertThat(WorldGuard.isArmed(world)).isFalse(); // Paper reads level.dat right after the bootstrappers
        assertThat(handover.openedRoot()).isEqualTo(world.toAbsolutePath().normalize());
        assertThat(handover.launch()).isNotNull();
        assertThat(exit.roots()).containsExactly(world.toAbsolutePath().normalize()); // armed again at exit at least
        assertThat(hooks).hasSize(1);
        assertThat(log.text()).contains("world").contains("protect");
    }

    @Test
    void theGuardStaysWhenStrataIsOff() throws IOException {
        Files.writeString(config, "mode: OFF\n");

        assertStaysArmed(bootstrap(TESTED_BUILD), "'mode' is OFF");
    }

    @Test
    void theGuardStaysOnAPaperBuildStrataRefuses() throws IOException {
        assertStaysArmed(bootstrap(UNTESTED_BUILD), "not a tested build");

        Files.writeString(config, "paper-compatibility: allow-untested\n");
        bootstrap(UNTESTED_BUILD);
        assertThat(WorldGuard.isArmed(world)).isFalse(); // the configuration is read by the bootstrapper itself
    }

    @Test
    void theGuardStaysWhenTheServerUpgradesWorlds() throws IOException {
        for (String option : List.of("--forceUpgrade", "--eraseCache", "--recreateRegionFiles")) {
            StrataBootstrap.Handover handover = bootstrap(TESTED_BUILD, "nogui", option);
            assertThat(log.text()).contains("does not know Strata");
            assertStaysArmed(handover, option.substring(2));
        }
    }

    @Test
    void theGuardStaysWhileAWorldWithStrataDataIsNotListed() throws IOException {
        Files.writeString(config, "worlds: [world_nether]\n");
        StrataBootstrap.Handover handover = bootstrap(TESTED_BUILD);
        assertThat(log.severe()).anySatisfy(m -> assertThat(m).contains("'world' hold Strata data"));
        assertStaysArmed(handover, "'worlds'");

        // only the nether holds Strata data, and it is listed: the overworld may open without Strata
        Files.delete(world.resolve("dimensions/minecraft/overworld/region/r.0.0.strata"));
        Files.createDirectories(world.resolve("dimensions/minecraft/the_nether/poi"));
        Files.write(world.resolve("dimensions/minecraft/the_nether/poi/r.0.0.strata"), new byte[16]);
        bootstrap(TESTED_BUILD);
        assertThat(WorldGuard.isArmed(world)).isFalse();
    }

    @Test
    void worldsOfPluginsAndDataPacksAreMatchedByName() throws IOException {
        Files.delete(world.resolve("dimensions/minecraft/overworld/region/r.0.0.strata"));
        Files.createDirectories(world.resolve("dimensions/minecraft/skyblock/region"));
        Files.write(world.resolve("dimensions/minecraft/skyblock/region/r.0.0.strata"), new byte[16]);

        Files.writeString(config, "worlds: [world]\n");
        assertStaysArmed(bootstrap(TESTED_BUILD), "skyblock");

        Files.writeString(config, "worlds: [world, SkyBlock]\n"); // the folder name is the lower-case key
        bootstrap(TESTED_BUILD);
        assertThat(WorldGuard.isArmed(world)).isFalse();
    }

    @Test
    void theGuardStaysWhenTheConfigurationCannotBeUsed() throws IOException {
        Files.writeString(config, "mode: [lazy\n");
        assertStaysArmed(bootstrap(TESTED_BUILD), "config.yml");

        Files.writeString(config, "zstd-level: 99\n");
        assertStaysArmed(bootstrap(TESTED_BUILD), "zstd-level");
    }

    @Test
    void theGuardStaysWhenTheServerCommandLineIsUnknown() throws IOException {
        StrataBootstrap.Handover handover = StrataBootstrap.guardMainWorld(() -> {
            throw new ServerLaunch.UnknownLaunchException("the command line of this Java process cannot be read");
        }, config, TESTED_BUILD, log, exit, null);

        assertThat(WorldGuard.isArmed(world)).isTrue();
        assertThat(handover.openedRoot()).isNull();
        assertThat(log.severe()).anySatisfy(m -> assertThat(m).contains("cannot be read"));
    }

    @Test
    void aGuardWithoutStrataDataIsRemovedWhateverTheSettings() throws IOException {
        Files.delete(world.resolve("dimensions/minecraft/overworld/region/r.0.0.strata"));
        Files.writeString(config, "mode: OFF\n");

        StrataBootstrap.Handover handover = bootstrap(UNTESTED_BUILD, "--forceUpgrade");

        assertThat(WorldGuard.isArmed(world)).isFalse();
        assertThat(handover.openedRoot()).isNull(); // nothing to protect again: the world holds no Strata data
        assertThat(exit.roots()).isEmpty();
        assertThat(log.text()).contains("no Strata data");
    }

    @Test
    void aWorldThatIsNotProtectedIsLeftAlone() throws IOException {
        WorldGuard.disarm(world);
        Files.delete(world.resolve("dimensions/minecraft/overworld/region/r.0.0.strata"));
        byte[] before = Files.readAllBytes(world.resolve("level.dat"));

        StrataBootstrap.Handover handover = bootstrap(UNTESTED_BUILD);

        assertThat(world.resolve("level.dat")).hasBinaryContent(before);
        assertThat(handover.openedRoot()).isNull();
        assertThat(handover.launch()).isNotNull();
        assertThat(hooks).isEmpty();
    }

    @Test
    void anUnprotectedWorldWithStrataDataCountsAsOpenedWhateverTheSettings() throws IOException {
        WorldGuard.disarm(world); // killed in one of mode A's windows: Paper will open it, so the plugin must run
        byte[] before = Files.readAllBytes(world.resolve("level.dat"));

        for (var gate : List.of(TESTED_BUILD, UNTESTED_BUILD)) {
            assertThat(bootstrap(gate).openedRoot()).isEqualTo(world.toAbsolutePath().normalize());
            assertThat(world.resolve("level.dat")).hasBinaryContent(before);
        }

        assertThat(exit.roots()).containsExactly(world.toAbsolutePath().normalize());
        assertThat(log.severe()).as("the plugin reports the reason when it halts the server").isEmpty();
    }

    @Test
    void aNewWorldIsNothingToDo() throws IOException {
        StrataBootstrap.Handover handover = bootstrap(TESTED_BUILD, "--world", "fresh");

        assertThat(handover.openedRoot()).isNull();
        assertThat(server.resolve("fresh")).doesNotExist();
        assertThat(log.severe()).isEmpty();
    }

    @Test
    void aDamagedLevelDatIsLeftToPaper() throws IOException {
        Files.write(world.resolve("level.dat"), new byte[] {1, 2, 3});

        StrataBootstrap.Handover handover = bootstrap(TESTED_BUILD);

        assertThat(world.resolve("level.dat")).hasBinaryContent(new byte[] {1, 2, 3});
        assertThat(handover.openedRoot()).isNull();
        assertThat(log.severe()).singleElement().asString().contains("level.dat").doesNotContain("once more");

        log.clear();
        writeLevelDat(world);
        Files.move(world.resolve("level.dat"), world.resolve("level.dat_old"));
        Files.write(world.resolve("level.dat"), new byte[] {1, 2, 3});
        bootstrap(TESTED_BUILD);
        assertThat(log.severe()).singleElement().asString().contains("start it once more");
    }

    /** Without hard links Minecraft moves the files of a world one by one to upgrade it; here it was killed. */
    @Test
    void aHalfUpgradedWorldIsOpenedWithTheRecordThatHasMovedAlready() throws IOException {
        Path newWorld = Files.createDirectories(world.resolve("filefix/new_world"));
        Files.move(world.resolve("strata"), newWorld.resolve("strata"));

        StrataBootstrap.Handover handover = bootstrap(TESTED_BUILD);

        assertThat(handover.openedRoot()).isEqualTo(world.toAbsolutePath().normalize());
        assertThat(WorldGuard.isArmed(world)).isFalse();
        assertThat(world.resolve("strata")).doesNotExist(); // or the upgrade could not move it any more
        assertThat(log.severe()).isEmpty();
    }

    @Test
    void theJarOfTheAgentIsMissedBeforeTheNextStart() {
        Path plugin = server.resolve("plugins/strata-0.2.0.jar");
        AgentMode.warnIfGone(world.resolve("level.dat"), plugin, log);
        assertThat(log.severe()).isEmpty();

        AgentMode.warnIfGone(server.resolve("plugins/strata.jar"), plugin, log);

        assertThat(log.severe()).singleElement().asString().contains("THE NEXT START OF THIS SERVER WILL FAIL")
                .contains("-javaagent:" + plugin);
    }

    @Test
    void aFolderThatCannotBeScannedCountsAsStrataData() throws IOException {
        // the only .strata file is gone, but one dimension cannot be read: that is not "no Strata data" (row 4)
        Files.delete(world.resolve("dimensions/minecraft/overworld/region/r.0.0.strata"));
        Path locked = Files.createDirectories(world.resolve("dimensions/minecraft/the_end"));
        Files.writeString(config, "mode: OFF\n");
        try {
            org.junit.jupiter.api.Assumptions.assumeTrue(TestFiles.lockOut(locked), "permissions do not apply");

            StrataBootstrap.Handover handover = bootstrap(TESTED_BUILD);

            assertThat(log.warnings()).anySatisfy(m -> assertThat(m).contains(world.toString())
                    .contains("assumes it does"));
            assertStaysArmed(handover, "'mode' is OFF");
        } finally {
            TestFiles.unlock(locked);
        }
    }

    @Test
    void anUnreadableFolderThatStrataNeverWritesDoesNotKeepAStaleGuard() throws IOException {
        // R27: the world is its own mount (lost+found) and has no Strata data any more: the stale guard goes
        Files.delete(world.resolve("dimensions/minecraft/overworld/region/r.0.0.strata"));
        Path lostAndFound = Files.createDirectories(world.resolve("lost+found"));
        try {
            org.junit.jupiter.api.Assumptions.assumeTrue(TestFiles.lockOut(lostAndFound), "permissions");

            bootstrap(TESTED_BUILD);

            assertThat(WorldGuard.isArmed(world)).isFalse();
            assertThat(log.warnings()).isEmpty();
        } finally {
            TestFiles.unlock(lostAndFound);
        }
    }

    @Test
    void strataDataInANestedDimensionFolderIsNotAStaleGuard() throws IOException {
        // R34: dimensions/foo/bar/baz/region is a storage folder like any other
        Files.delete(world.resolve("dimensions/minecraft/overworld/region/r.0.0.strata"));
        Files.createDirectories(world.resolve("dimensions/foo/bar/baz/region"));
        Files.write(world.resolve("dimensions/foo/bar/baz/region/r.0.0.strata"), new byte[16]);
        Files.writeString(config, "mode: OFF\n");

        assertStaysArmed(bootstrap(TESTED_BUILD), "'mode' is OFF"); // not "holds no Strata data": removed for good
    }

    @Test
    void aDimensionNamedLikeAStorageFolderMustBeListedToo() throws IOException {
        // R37: ns:poi, whose region files are in dimensions/ns/poi/region
        Path data = Files.createDirectories(world.resolve("dimensions/ns/poi/region")).resolve("r.0.0.strata");
        Files.write(data, new byte[16]);
        Files.writeString(config, "worlds: [world]\n");

        StrataBootstrap.Handover handover = bootstrap(TESTED_BUILD);

        assertThat(log.severe()).anySatisfy(m -> assertThat(m).contains("'poi'"));
        assertStaysArmed(handover, "'worlds'");
    }

    @Test
    void aDimensionBehindABrokenLinkIsNotAReasonToDropTheGuard() throws IOException {
        // the disk with the nether is not mounted: "no Strata data" would be a guess, and the guard would go for good
        Files.delete(world.resolve("dimensions/minecraft/overworld/region/r.0.0.strata"));
        TestFiles.link(world.resolve("dimensions/minecraft/the_nether"), server.resolve("not-mounted"));
        Files.writeString(config, "mode: OFF\n");

        StrataBootstrap.Handover handover = bootstrap(TESTED_BUILD);

        assertThat(log.warnings()).anySatisfy(m -> assertThat(m).contains("the_nether").contains("leads nowhere"));
        assertStaysArmed(handover, "'mode' is OFF");
    }

    @Test
    void aWorldOfAPluginMayBeListedByItsBukkitName() throws IOException {
        // Bukkit.createWorld("My World") has the key minecraft:my_world, so the folder is my_world
        Files.delete(world.resolve("dimensions/minecraft/overworld/region/r.0.0.strata"));
        Files.createDirectories(world.resolve("dimensions/minecraft/my_world/region"));
        Files.write(world.resolve("dimensions/minecraft/my_world/region/r.0.0.strata"), new byte[16]);

        Files.writeString(config, "worlds: [world, My World]\n");
        bootstrap(TESTED_BUILD);

        assertThat(WorldGuard.isArmed(world)).isFalse();
    }

    @Test
    void aNestedDimensionWithStrataDataMustBeListed() throws IOException {
        Files.delete(world.resolve("dimensions/minecraft/overworld/region/r.0.0.strata"));
        Files.createDirectories(world.resolve("dimensions/foo/bar/baz/entities"));
        Files.write(world.resolve("dimensions/foo/bar/baz/entities/r.0.0.strata"), new byte[16]);

        Files.writeString(config, "worlds: [world]\n");
        StrataBootstrap.Handover handover = bootstrap(TESTED_BUILD);
        assertThat(log.severe()).anySatisfy(m -> assertThat(m).contains("bar/baz"));
        assertStaysArmed(handover, "'worlds'");

        Files.writeString(config, "worlds: [world, world_foo_bar/baz]\n");
        bootstrap(TESTED_BUILD);
        assertThat(WorldGuard.isArmed(world)).isFalse();
    }

    // ---- ruling R18: a world another server holds -----------------------------------------------------------------

    @Test
    void aWorldAnotherServerHoldsIsLeftExactlyAsItIs(@TempDir Path scratch) throws Exception {
        Path lockFile = Files.write(world.resolve("session.lock"), new byte[3]);
        byte[] levelDat = Files.readAllBytes(world.resolve("level.dat"));
        byte[] record = Files.readAllBytes(world.resolve("strata/guard.properties"));

        StrataBootstrap.Handover handover;
        try (OtherProcessLock running = OtherProcessLock.hold(lockFile, scratch)) {
            handover = bootstrap(TESTED_BUILD, "nogui");
        }

        // neither disarmed nor rewritten: a stale copy must never replace the running server's level.dat
        assertThat(world.resolve("level.dat")).hasBinaryContent(levelDat);
        assertThat(world.resolve("strata/guard.properties")).hasBinaryContent(record);
        assertThat(handover.openedRoot()).isNull();
        assertThat(hooks).isEmpty();
        assertThat(log.warnings()).anySatisfy(m -> assertThat(m).contains("in use by another process"));
        assertThat(log.severe()).isEmpty(); // Paper refuses on its own lock, and says so
    }

    @Test
    void aLockHeldInThisJvmCountsAsInUseToo() throws IOException {
        Path lockFile = Files.write(world.resolve("session.lock"), new byte[3]);
        byte[] levelDat = Files.readAllBytes(world.resolve("level.dat"));
        try (java.nio.channels.FileChannel holder = java.nio.channels.FileChannel.open(lockFile,
                java.nio.file.StandardOpenOption.WRITE);
                java.nio.channels.FileLock held = holder.lock()) {

            StrataBootstrap.Handover handover = bootstrap(TESTED_BUILD, "nogui");

            assertThat(handover.openedRoot()).isNull();
            assertThat(held.isValid()).isTrue();
        }
        assertThat(world.resolve("level.dat")).hasBinaryContent(levelDat);
        assertThat(log.warnings()).anySatisfy(m -> assertThat(m).contains("already open in this Java process")
                .doesNotContain("another process"));
    }

    @Test
    void aFreeSessionLockIsReleasedBeforePaperTakesIt() throws IOException {
        Path lockFile = Files.write(world.resolve("session.lock"), new byte[3]); // left by the last run

        StrataBootstrap.Handover handover = bootstrap(TESTED_BUILD, "nogui");

        assertThat(handover.openedRoot()).isNotNull();
        assertThat(WorldGuard.isArmed(world)).isFalse();
        try (java.nio.channels.FileChannel paper = java.nio.channels.FileChannel.open(lockFile,
                java.nio.file.StandardOpenOption.WRITE);
                java.nio.channels.FileLock taken = paper.tryLock()) {
            assertThat(taken).as("Paper's DirectoryLock.create gets the lock").isNotNull();
        }
    }

    @Test
    void theWorldIsLockedAgainstOtherServersWhileTheGuardIsLifted() throws IOException {
        Path lockFile = Files.write(world.resolve("session.lock"), new byte[3]);
        List<Boolean> lockedWhileDeciding = new ArrayList<>();

        bootstrap(mode -> {
            // the gate is asked between the decision to look at the world and the write of level.dat
            try (SessionLock probe = SessionLock.probe(world)) {
                lockedWhileDeciding.add(probe.state() == SessionLock.State.HELD_IN_THIS_JVM);
            }
            return TESTED_BUILD.apply(mode);
        });

        assertThat(lockedWhileDeciding).containsExactly(true);
        assertThat(WorldGuard.isArmed(world)).isFalse();
    }

    @Test
    void aDamagedOldLevelDatDoesNotStopTheServer() throws IOException {
        // Paper reads level.dat, which is fine, and its next save replaces level.dat_old
        Files.write(world.resolve("level.dat_old"), new byte[] {1, 2, 3});

        StrataBootstrap.Handover handover = bootstrap(TESTED_BUILD);

        assertThat(WorldGuard.isArmed(world)).isFalse();
        assertThat(handover.openedRoot()).isEqualTo(world.toAbsolutePath().normalize());
        assertThat(world.resolve("level.dat_old")).hasBinaryContent(new byte[] {1, 2, 3});
        assertThat(log.severe()).isEmpty();
        assertThat(log.warnings()).anySatisfy(m -> assertThat(m).contains("level.dat_old"));
    }

    @Test
    void aMissingRecordOfTheOriginalKeepsTheGuard() throws IOException {
        Files.delete(world.resolve("strata/guard.properties"));

        assertStaysArmed(bootstrap(TESTED_BUILD), "guard.properties");
    }

    private void assertStaysArmed(StrataBootstrap.Handover handover, String reason) throws IOException {
        assertThat(WorldGuard.isArmed(world)).as(reason).isTrue();
        assertThat(handover.openedRoot()).isNull();
        assertThat(hooks).isEmpty();
        assertThat(log.severe()).as(reason).anySatisfy(m -> assertThat(m).contains(reason)
                .contains("incompatible version"));
        log.clear();
    }

    // ---- mode B: the level.dat on disk stays armed ---------------------------------------------------------------

    @Test
    void withTheAgentTheWorldIsOpenedWithoutLiftingTheGuardOnDisk() throws IOException {
        agent = FakeLevelDat.hooks(log);
        byte[] before = Files.readAllBytes(world.resolve("level.dat"));

        StrataBootstrap.Handover handover = bootstrap(TESTED_BUILD, "nogui");

        assertThat(world.resolve("level.dat")).hasBinaryContent(before);
        assertThat(WorldGuard.isArmed(world)).isTrue();
        assertThat(FakeLevelDat.read(agent, world, "strata")).as("what Paper reads").isEqualTo("main");
        assertThat(FakeLevelDat.written(agent, world, "main")).as("what Paper writes").isEqualTo("strata");
        assertThat(handover.openedRoot()).isEqualTo(world.toAbsolutePath().normalize());
        assertThat(handover.hooks()).isSameAs(agent);
        assertThat(exit.roots()).containsExactly(world.toAbsolutePath().normalize());
        assertThat(log.text()).contains("stays protected against servers without Strata all the time");
    }

    @Test
    void withTheAgentAnUnarmedWorldWithStrataDataIsArmedBeforePaperReadsIt() throws IOException {
        WorldGuard.disarm(world); // mode A was killed during its startup
        agent = FakeLevelDat.hooks(log);

        StrataBootstrap.Handover handover = bootstrap(TESTED_BUILD, "nogui");

        assertThat(WorldGuard.isArmed(world)).isTrue();
        assertThat(FakeLevelDat.read(agent, world, "strata")).isEqualTo("main");
        assertThat(handover.openedRoot()).isNotNull();
    }

    @Test
    void withTheAgentARefusedWorldStaysClosedForThisServerToo() throws IOException {
        agent = FakeLevelDat.hooks(log);
        Files.writeString(config, "mode: OFF\n");

        assertStaysArmed(bootstrap(TESTED_BUILD), "'mode' is OFF");

        assertThat(FakeLevelDat.read(agent, world, "strata")).isEqualTo("strata");
    }

    @Test
    void withTheAgentAWorldWhoseOriginalSeriesIsUnknownStaysClosed() throws IOException {
        agent = FakeLevelDat.hooks(log);
        Files.delete(world.resolve(WorldGuard.RECORD));

        assertStaysArmed(bootstrap(TESTED_BUILD), "guard.properties");

        assertThat(FakeLevelDat.read(agent, world, "strata")).isEqualTo("strata");
    }

    @Test
    void withTheAgentADamagedLevelDatOldKeepsNobodyOut() throws IOException {
        agent = FakeLevelDat.hooks(log);
        Files.write(world.resolve("level.dat_old"), new byte[] {1, 2, 3});

        assertThat(bootstrap(TESTED_BUILD).openedRoot()).isNotNull();

        assertThat(log.warnings()).singleElement().asString().contains("level.dat_old");
        assertThat(log.severe()).isEmpty();
    }

    @Test
    void withTheAgentAWorldWithoutStrataDataIsNotTouched() throws IOException {
        agent = FakeLevelDat.hooks(log);
        Files.delete(world.resolve("dimensions/minecraft/overworld/region/r.0.0.strata"));

        assertThat(bootstrap(TESTED_BUILD).openedRoot()).isNull();
        assertThat(WorldGuard.isArmed(world)).as("a stale guard is removed, as in mode A").isFalse();

        assertThat(bootstrap(TESTED_BUILD).openedRoot()).isNull();
        assertThat(WorldGuard.isArmed(world)).isFalse();
        assertThat(FakeLevelDat.written(agent, world, "main")).isEqualTo("main");
    }

    static void writeLevelDat(Path world) throws IOException {
        CompoundTag version = new CompoundTag().put("Name", new StringTag("26.3")).put("Series", new StringTag("main"));
        NbtIo.writeGzipAtomic(world.resolve("level.dat"),
                new CompoundTag().put("Data", new CompoundTag().put("Version", version)
                        .put("LevelName", new StringTag(world.getFileName().toString()))));
    }

    /** Keeps what the guard logs, per level. */
    static final class RecordingLog implements GuardLog {
        private final List<String> info = new ArrayList<>();
        private final List<String> warning = new ArrayList<>();
        private final List<String> severe = new ArrayList<>();

        @Override
        public synchronized void info(String message) {
            info.add(message);
        }

        @Override
        public synchronized void warning(String message) {
            warning.add(message);
        }

        @Override
        public synchronized void severe(String message) {
            severe.add(message);
        }

        synchronized List<String> severe() {
            return List.copyOf(severe);
        }

        synchronized List<String> warnings() {
            return List.copyOf(warning);
        }

        synchronized List<String> infos() {
            return List.copyOf(info);
        }

        synchronized String text() {
            return String.join("\n", info) + "\n" + String.join("\n", warning) + "\n" + String.join("\n", severe);
        }

        synchronized void clear() {
            info.clear();
            warning.clear();
            severe.clear();
        }
    }
}
