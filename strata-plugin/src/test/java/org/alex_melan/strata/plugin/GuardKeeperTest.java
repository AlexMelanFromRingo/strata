package org.alex_melan.strata.plugin;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import org.alex_melan.strata.format.guard.WorldGuard;
import org.alex_melan.strata.format.nbt.CompoundTag;
import org.alex_melan.strata.format.nbt.NbtIo;
import org.alex_melan.strata.format.nbt.NumericTags.LongTag;
import org.alex_melan.strata.format.nbt.StringTag;
import org.alex_melan.strata.plugin.StrataBootstrapTest.RecordingLog;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/** Keeping worlds armed while a server with Strata runs and when it stops (spec 6.6). */
class GuardKeeperTest {

    @TempDir
    Path server;

    private Path world;
    private final RecordingLog log = new RecordingLog();
    private final Queue<Runnable> serverThread = new ConcurrentLinkedQueue<>();
    private final List<Thread> hooks = new ArrayList<>();
    private final AtomicBoolean serverCreated = new AtomicBoolean(true);
    private ExitGuard exit;
    private GuardKeeper keeper;

    @BeforeEach
    void world() throws IOException {
        world = Files.createDirectories(server.resolve("world")).toAbsolutePath().normalize();
        StrataBootstrapTest.writeLevelDat(world);
        exit = exitGuard(Duration.ofSeconds(30));
        keeper = new GuardKeeper(log, exit, serverThread::add, () -> java.util.Optional.of(world), null);
    }

    private ExitGuard exitGuard(Duration timeout) {
        BooleanSupplier created = serverCreated::get;
        return new ExitGuard(log, created, timeout, hooks::add);
    }

    @AfterEach
    void close() {
        keeper.close();
    }

    // ---- while the server runs -----------------------------------------------------------------------------------

    @Test
    void nothingIsArmedBeforeTheServerHasStarted() throws IOException {
        // Paper migrates the dimensions of the main world after STARTUP plugins are enabled, and that migration reads
        // level.dat with the same version check: armed too early, the server would not start
        keeper.protect(world);
        keeper.checkAll();
        assertThat(WorldGuard.isArmed(world)).isFalse();
        assertThat(exit.roots()).containsExactly(world);

        keeper.activate();

        assertThat(WorldGuard.isArmed(world)).isTrue();
    }

    @Test
    void withTheAgentAWorldIsArmedAtOnceAndPaperKeepsItArmed() throws IOException {
        LevelDatHooks hooks = FakeLevelDat.hooks(log); // Paper reads an armed level.dat: nothing to wait for
        keeper = new GuardKeeper(log, exit, serverThread::add, () -> java.util.Optional.of(world), hooks);

        keeper.serve(world);
        keeper.protect(world);

        assertThat(WorldGuard.isArmed(world)).isTrue();
        assertThat(keeper.serverStarted()).as("still the startup: a problem halts the server (R15)").isFalse();
        assertThat(FakeLevelDat.written(hooks, world, "main")).isEqualTo("strata");
        assertThat(FakeLevelDat.read(hooks, world, "strata")).isEqualTo("main");
    }

    @Test
    void withTheAgentAWorldStrataOnlyProtectsStaysClosed() throws IOException {
        LevelDatHooks hooks = FakeLevelDat.hooks(log);
        keeper = new GuardKeeper(log, exit, serverThread::add, () -> java.util.Optional.of(world), hooks);

        keeper.protect(world); // e.g. mode OFF: the world holds Strata data and Strata does not run

        assertThat(WorldGuard.isArmed(world)).isTrue();
        assertThat(FakeLevelDat.read(hooks, world, "strata")).isEqualTo("strata");
    }

    @Test
    void aWorldProtectedAfterTheStartIsArmedAtOnce() throws IOException {
        keeper.activate();

        keeper.protect(world);

        assertThat(WorldGuard.isArmed(world)).isTrue();
    }

    @Test
    void everyCheckArmsWhatTheServerSaved() throws IOException {
        keeper.protect(world);
        keeper.activate();
        paperSave(world, 1);
        assertThat(WorldGuard.isArmed(world)).isFalse();

        keeper.checkAll(); // WorldSaveEvent, the 5 s timer

        assertThat(WorldGuard.isArmed(world)).isTrue();
        assertThat(series(world.resolve("level.dat_old"))).isEqualTo(WorldGuard.ARMED_SERIES);
        assertThat(log.severe()).isEmpty();
    }

    @Test
    @EnabledOnOs({OS.LINUX, OS.WINDOWS}) // native file watching; elsewhere the JDK polls every few seconds
    void theWatcherAsksTheServerThreadToArmASave() throws Exception {
        keeper.protect(world);
        keeper.activate();
        for (int quiet = 0; quiet < 10; quiet++) { // the keeper's own write of level.dat is an event as well
            Thread.sleep(50);
            if (!serverThread.isEmpty()) {
                runServerThread();
                quiet = 0;
            }
        }

        paperSave(world, 2);

        await(() -> !serverThread.isEmpty(), "a task for the server thread");
        assertThat(WorldGuard.isArmed(world)).isFalse(); // the watcher itself never races the server's own writes
        runServerThread();
        assertThat(WorldGuard.isArmed(world)).isTrue();
    }

    @Test
    @EnabledOnOs({OS.LINUX, OS.WINDOWS})
    void afterDisableTheWatcherArmsTheFinalSaveItself() throws Exception {
        keeper.protect(world);
        keeper.activate();
        keeper.disable(); // onDisable: Paper's last save of level.dat comes after it
        Thread.sleep(200); // the watcher has seen the keeper's own writes by now
        serverThread.clear();

        paperSave(world, 3);

        await(() -> armed(world), "the final save armed");
        assertThat(serverThread).isEmpty(); // there is no server thread to ask any more
    }

    @Test
    void disableArmsEvenIfTheServerNeverStarted() throws IOException {
        keeper.protect(world);

        keeper.disable();

        assertThat(WorldGuard.isArmed(world)).isTrue();
    }

    @Test
    void aWorldThatWasNeverSavedIsSkippedQuietly() throws IOException {
        Path fresh = Files.createDirectories(server.resolve("fresh"));
        keeper.protect(fresh);
        keeper.activate();
        keeper.checkAll();
        keeper.disable();

        assertThat(fresh.resolve("level.dat")).doesNotExist();
        assertThat(log.severe()).isEmpty();
    }

    @Test
    void aFailureIsReportedOnceAndSoIsTheRecovery() throws IOException {
        keeper.protect(world);
        Files.write(world.resolve("level.dat"), new byte[] {1, 2, 3});

        keeper.activate();
        keeper.checkAll();
        keeper.checkAll();

        assertThat(log.severe()).singleElement().satisfies(m -> assertThat(m).contains(world.toString())
                .contains("not protected"));
        StrataBootstrapTest.writeLevelDat(world);
        keeper.checkAll();
        assertThat(WorldGuard.isArmed(world)).isTrue();
        assertThat(log.infos()).anySatisfy(m -> assertThat(m).contains("protected again"));
    }

    @Test
    void aDamagedOldLevelDatIsNoReasonToSayTheWorldIsUnprotected() throws IOException {
        // the file the server reads is protected; the next save replaces the damaged one
        Files.write(world.resolve("level.dat_old"), new byte[] {1, 2, 3});
        keeper.protect(world);

        keeper.activate();
        keeper.checkAll();

        assertThat(WorldGuard.isArmed(world)).isTrue();
        assertThat(log.severe()).isEmpty();
        assertThat(log.warnings()).singleElement().satisfies(m -> assertThat(m).contains("level.dat_old")
                .contains("level.dat is protected"));
        paperSave(world, 9);
        keeper.checkAll();
        assertThat(series(world.resolve("level.dat_old"))).isEqualTo(WorldGuard.ARMED_SERIES);
        assertThat(log.infos()).anySatisfy(m -> assertThat(m).contains("protected again"));
    }

    // ---- when the JVM exits ----------------------------------------------------------------------------------------

    @Test
    void atExitWithoutAServerTheWorldIsArmedAtOnce() throws IOException {
        serverCreated.set(false); // Paper refused to start (an incompatible world, no EULA...): nothing more is saved
        ExitGuard bootstrapOnly = exitGuard(Duration.ofSeconds(30));
        bootstrapOnly.add(world);
        assertThat(hooks).hasSize(1);

        long start = System.nanoTime();
        bootstrapOnly.run();

        assertThat(WorldGuard.isArmed(world)).isTrue();
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(20));
    }

    @Test
    void atExitWithoutAServerAWorldAnotherServerHoldsIsLeftAlone(@TempDir Path scratch) throws Exception {
        // R18: this JVM never held the world (Paper stopped before taking session.lock), and meanwhile another
        // server opened it: arming now would replace that server's level.dat with a stale copy
        serverCreated.set(false);
        ExitGuard bootstrapOnly = exitGuard(Duration.ofSeconds(30));
        bootstrapOnly.add(world);
        Path lockFile = Files.write(world.resolve("session.lock"), new byte[3]);
        byte[] levelDat = Files.readAllBytes(world.resolve("level.dat"));

        try (OtherProcessLock running = OtherProcessLock.hold(lockFile, scratch)) {
            bootstrapOnly.run();
        }

        assertThat(world.resolve("level.dat")).hasBinaryContent(levelDat);
        assertThat(log.warnings()).anySatisfy(m -> assertThat(m).contains("in use by another process"));
    }

    @Test
    void atExitWithoutAServerAWorldWithAFreeLockIsArmedAndTheLockReleased() throws IOException {
        serverCreated.set(false);
        ExitGuard bootstrapOnly = exitGuard(Duration.ofSeconds(30));
        bootstrapOnly.add(world);
        Path lockFile = Files.write(world.resolve("session.lock"), new byte[3]);

        bootstrapOnly.run();

        assertThat(WorldGuard.isArmed(world)).isTrue();
        try (java.nio.channels.FileChannel next = java.nio.channels.FileChannel.open(lockFile,
                java.nio.file.StandardOpenOption.WRITE);
                java.nio.channels.FileLock taken = next.tryLock()) {
            assertThat(taken).isNotNull();
        }
    }

    @Test
    void atExitWithoutAServerAWorldThisJvmHoldsIsArmedAndKeepsItsLock(@TempDir Path scratch) throws Exception {
        // Paper took session.lock in Main, then returned before creating the server (e.g. datapacks failed)
        serverCreated.set(false);
        ExitGuard bootstrapOnly = exitGuard(Duration.ofSeconds(30));
        bootstrapOnly.add(world);
        Path lockFile = Files.write(world.resolve("session.lock"), new byte[3]);
        try (java.nio.channels.FileChannel paper = java.nio.channels.FileChannel.open(lockFile,
                java.nio.file.StandardOpenOption.WRITE);
                java.nio.channels.FileLock held = paper.lock()) {

            bootstrapOnly.run();

            assertThat(WorldGuard.isArmed(world)).isTrue();
            assertThat(held.isValid()).isTrue();
            assertThat(OtherProcessLock.heldForOthers(lockFile, scratch)).isTrue();
        }
    }

    // ---- R18 on the path where the server was created: /stop releases session.lock before the exit hook runs -------

    /** The /stop case: the plugin was disabled, then Paper's final save wrote level.dat (unarmed). */
    private void serverStoppedAfterItsFinalSave(long time) throws IOException {
        keeper.protect(world);
        keeper.activate();
        keeper.disable();
        keeper.close(); // no watcher: only the exit hook is left
        paperSave(world, time);
    }

    @Test
    void atExitAWorldAnotherServerHoldsByNowIsLeftAsItIs(@TempDir Path scratch) throws Exception {
        serverStoppedAfterItsFinalSave(7);
        Path lockFile = Files.write(world.resolve("session.lock"), new byte[3]);
        byte[] levelDat = Files.readAllBytes(world.resolve("level.dat"));

        // Paper closed the world (storageSource.close released session.lock) before System.exit ran the hook, and
        // another server opened it in between
        try (OtherProcessLock other = OtherProcessLock.hold(lockFile, scratch)) {
            exit.run();
        }

        assertThat(world.resolve("level.dat")).hasBinaryContent(levelDat);
        assertThat(log.warnings()).anySatisfy(m -> assertThat(m).contains("in use by another process")
                .contains("unprotected"));
    }

    @Test
    void atExitAWorldThisJvmStillHoldsIsArmedAndKeepsItsLock(@TempDir Path scratch) throws Exception {
        serverStoppedAfterItsFinalSave(8);
        Path lockFile = Files.write(world.resolve("session.lock"), new byte[3]);
        // a SIGTERM: Paper's world is still open while the hook runs
        try (java.nio.channels.FileChannel paper = java.nio.channels.FileChannel.open(lockFile,
                java.nio.file.StandardOpenOption.WRITE);
                java.nio.channels.FileLock held = paper.lock()) {

            exit.run();

            assertThat(WorldGuard.isArmed(world)).isTrue();
            assertThat(held.isValid()).isTrue();
            assertThat(OtherProcessLock.heldForOthers(lockFile, scratch)).as("no other server gets in").isTrue();
        }
    }

    @Test
    void atExitTheGuardWaitsForTheServersFinalSave() throws Exception {
        keeper.protect(world);
        keeper.activate();
        Thread paper = new Thread(() -> {
            try {
                Thread.sleep(300);
                keeper.disable(); // what Paper's stop does: disable the plugins...
                Thread.sleep(300);
                paperSave(world, 4); // ...then save level.dat one last time
            } catch (InterruptedException | IOException e) {
                throw new RuntimeException(e);
            }
        });

        long start = System.nanoTime();
        paper.start(); // a SIGTERM: the exit hook runs while the server is still stopping
        exit.run();
        paper.join();

        assertThat(Duration.ofNanos(System.nanoTime() - start)).isGreaterThanOrEqualTo(Duration.ofMillis(550));
        assertThat(WorldGuard.isArmed(world)).isTrue();
        assertThat(timeOf(world)).isEqualTo(4);
    }

    @Test
    void atExitAFinalSaveThatAlreadyHappenedIsNotWaitedFor() throws IOException {
        keeper.protect(world);
        keeper.activate();
        keeper.disable();
        keeper.close(); // no watcher: only the exit hook is left to arm it
        paperSave(world, 5); // /stop: the server saved, then called System.exit

        long start = System.nanoTime();
        exit.run();

        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(20));
        assertThat(WorldGuard.isArmed(world)).isTrue();
    }

    @Test
    void atExitTheWaitEndsAfterTheTimeout() throws IOException {
        exit = exitGuard(Duration.ofMillis(300));
        keeper.close();
        keeper = new GuardKeeper(log, exit, serverThread::add, () -> java.util.Optional.of(world), null);
        keeper.protect(world);
        keeper.activate();
        paperSave(world, 6); // and the plugin is never disabled

        exit.run();

        assertThat(WorldGuard.isArmed(world)).isTrue();
        assertThat(log.warnings()).anySatisfy(m -> assertThat(m).contains("final save"));
    }

    /** The port was in use: the server saved, closed the world and called System.exit without loading a plugin. */
    @Test
    void atExitNothingIsWaitedForOnceAServerWithoutThePluginHasClosedTheWorld() throws IOException {
        ExitGuard bootstrapOnly = exitGuard(Duration.ofSeconds(30));
        bootstrapOnly.add(world);
        serverCreated.set(true);
        Files.write(world.resolve("session.lock"), new byte[] {1});
        paperSave(world, 7);

        long start = System.nanoTime();
        bootstrapOnly.run();

        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(20));
        assertThat(WorldGuard.isArmed(world)).isTrue();
        assertThat(log.warnings()).isEmpty();
    }

    /** A signal: the server, which could not load the plugin, still has the world open and saves it. */
    @Test
    void atExitTheLastSaveOfAServerWithoutThePluginIsWaitedFor() throws Exception {
        ExitGuard bootstrapOnly = exitGuard(Duration.ofSeconds(30));
        bootstrapOnly.add(world);
        serverCreated.set(true);
        paperSave(world, 7);
        Path file = Files.write(world.resolve("session.lock"), new byte[] {1});
        try (FileChannel paper = FileChannel.open(file, StandardOpenOption.WRITE)) {
            assertThat(paper.tryLock()).isNotNull();
            Thread hook = new Thread(bootstrapOnly::run);
            hook.start();
            Thread.sleep(400);
            assertThat(WorldGuard.isArmed(world)).isFalse();
            paperSave(world, 8);
            hook.join(20_000);
            assertThat(hook.isAlive()).isFalse();
        }
        assertThat(WorldGuard.isArmed(world)).isTrue();
        assertThat(timeOf(world)).isEqualTo(8);
    }

    @Test
    void atExitAWorldWhoseLockCannotBeCheckedIsNotSaidToBeInUse() throws IOException {
        serverCreated.set(false);
        exit.add(world);
        Path lockFile = Files.createDirectories(world.resolve("session.lock")); // cannot be opened for writing
        byte[] levelDat = Files.readAllBytes(world.resolve("level.dat"));

        exit.run();

        assertThat(world.resolve("level.dat")).hasBinaryContent(levelDat);
        assertThat(log.warnings()).anySatisfy(m -> assertThat(m).contains(lockFile + " cannot be checked")
                .contains("may be in use").contains("unprotected").doesNotContain("is in use by another process"));
    }

    // ---- helpers -------------------------------------------------------------------------------------------------

    /**
     * What Paper's {@code LevelStorageAccess.saveLevelData} does: write {@code level<random>.dat}, then
     * {@code Util.safeReplaceFile}: delete level.dat_old, rename level.dat to level.dat_old, rename the new file to
     * level.dat. The server always writes its own series, "main".
     */
    static void paperSave(Path world, long time) throws IOException {
        Path tmp = Files.createTempFile(world, "level", ".dat");
        CompoundTag version = new CompoundTag().put("Name", new StringTag("26.3")).put("Series", new StringTag("main"));
        NbtIo.writeGzipAtomic(tmp, new CompoundTag().put("Data", new CompoundTag().put("Version", version)
                .put("Time", new LongTag(time))));
        Files.deleteIfExists(world.resolve("level.dat_old"));
        if (Files.exists(world.resolve("level.dat"))) {
            Files.move(world.resolve("level.dat"), world.resolve("level.dat_old"));
        }
        Files.move(tmp, world.resolve("level.dat"));
    }

    private void runServerThread() {
        Runnable task;
        while ((task = serverThread.poll()) != null) {
            task.run();
        }
    }

    private static boolean armed(Path world) {
        try {
            return WorldGuard.isArmed(world);
        } catch (IOException e) {
            return false; // between the two renames of a save
        }
    }

    private static void await(BooleanSupplier condition, String what) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("timed out waiting for " + what);
            }
            Thread.sleep(20);
        }
    }

    private static String series(Path file) throws IOException {
        return NbtIo.readGzip(file).getCompound("Data").orElseThrow().getCompound("Version").orElseThrow()
                .getString("Series").orElseThrow();
    }

    private static long timeOf(Path world) throws IOException {
        return ((LongTag) NbtIo.readGzip(world.resolve("level.dat")).getCompound("Data").orElseThrow().get("Time"))
                .value();
    }
}
