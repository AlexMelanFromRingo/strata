package org.alex_melan.strata.plugin;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.alex_melan.strata.format.guard.WorldGuard;
import org.bukkit.Bukkit;
import org.jspecify.annotations.Nullable;

/**
 * Arms worlds one last time when the JVM exits (a shutdown hook), after the server has written {@code level.dat} for
 * the last time (spec 6.6).
 *
 * <p>Paper writes {@code level.dat} (with its own series, unarmed) at the start of its final save, and that save
 * comes after it has disabled the plugins ({@code MinecraftServer.stopServer}: {@code disablePlugins()}, then
 * {@code saveAllChunks}, whose {@code saveGlobalData} writes the file; Paper 26.1.2 and 26.3). Hooks run at two
 * different moments:
 *
 * <ul>
 *   <li>{@code /stop}: the server thread saves, closes the world and then calls {@code System.exit}; the last write is
 *       done when the hook runs;
 *   <li>a signal (SIGTERM, Ctrl+C): the hook runs at once, while Paper's own hook makes the server stop and save.
 * </ul>
 *
 * <p>So the hook waits, at most {@code timeout} in all, until the last write has happened: when the plugin's
 * {@link GuardKeeper} runs, until the plugin was disabled and then until the main world's {@code level.dat} is no
 * longer the file it was at that moment (Paper replaces it by a rename); without a keeper (the bootstrapper lifted the
 * guard, but the plugin never ran), until the file changes from what it was when the hook started. If no server was
 * created at all (Paper stopped before it, e.g. because the world was refused), or the plugin never ran and the server
 * has let go of the world already (it stops so when its port is in use), nothing will be written and the hook arms at
 * once. Whatever happened, the hook then arms every world it may write to (see below; a world that
 * cannot be armed is logged). A {@code kill -9} runs no hook: see {@link GuardKeeper}.
 *
 * <p>Before it arms a world, the hook always probes its {@code session.lock} ({@link SessionLock}, ruling R18): when it
 * runs, this JVM may no longer hold the world (after {@code /stop}, {@code stopServer} closes the world storage, which
 * releases the lock, before {@code DedicatedServer.onServerExit} calls {@code System.exit}) or may never have held it
 * (Paper stopped before it took the lock). A world another process holds by then is left exactly as it is, with a
 * warning that it is unprotected. Probing a lock this JVM still holds (a signal while the server is stopping) is
 * safe: the probe keeps its own channel open, so it never releases the holder's lock.
 */
final class ExitGuard {

    /** How long the hook waits for the server's last save. */
    static final Duration TIMEOUT = Duration.ofSeconds(30);

    private static final long POLL_MILLIS = 50;

    private final GuardLog log;
    private final BooleanSupplier serverCreated;
    private final Duration timeout;
    private final Consumer<Thread> hookRegistrar;
    private final Set<Path> roots = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean registered = new AtomicBoolean();
    private final AtomicBoolean keeperAttached = new AtomicBoolean();

    /** The world the server saves last and its {@code level.dat} when the plugin was disabled; null until then. */
    private volatile @Nullable FinalSave finalSave;

    private record FinalSave(Path root, @Nullable Object levelDat) {}

    /**
     * @param serverCreated whether a server exists that may still write {@code level.dat}
     * @param hookRegistrar registers the hook thread ({@code Runtime::addShutdownHook}); called once, on the first
     *     {@link #add}
     */
    ExitGuard(GuardLog log, BooleanSupplier serverCreated, Duration timeout, Consumer<Thread> hookRegistrar) {
        this.log = Objects.requireNonNull(log, "log");
        this.serverCreated = Objects.requireNonNull(serverCreated, "serverCreated");
        this.timeout = Objects.requireNonNull(timeout, "timeout");
        this.hookRegistrar = Objects.requireNonNull(hookRegistrar, "hookRegistrar");
    }

    /** The guard of this JVM: a real shutdown hook; a server exists once Bukkit has one. */
    static ExitGuard forThisJvm(GuardLog log) {
        return new ExitGuard(log, () -> Bukkit.getServer() != null, TIMEOUT, Runtime.getRuntime()::addShutdownHook);
    }

    /** Arms {@code root} when the JVM exits; registers the hook on the first call. */
    void add(Path root) {
        roots.add(root.toAbsolutePath().normalize());
        if (registered.compareAndSet(false, true)) {
            hookRegistrar.accept(new Thread(this::run, "Strata world guard (exit)"));
        }
    }

    /** The worlds armed at exit. */
    Set<Path> roots() {
        return Set.copyOf(roots);
    }

    /** A {@link GuardKeeper} runs: the hook waits for it to be disabled. */
    void attachKeeper() {
        keeperAttached.set(true);
    }

    /** Whether the plugin's {@link GuardKeeper} runs, that is, whether the plugin was enabled for the worlds. */
    boolean keeperAttached() {
        return keeperAttached.get();
    }

    /** The plugin was disabled: the next write of {@code root}'s {@code level.dat} is the server's last. */
    void expectFinalSave(Path root) {
        Path main = root.toAbsolutePath().normalize();
        finalSave = new FinalSave(main, identity(main));
    }

    /** The hook: waits for the server's last save (bounded), then arms the worlds. */
    void run() {
        try {
            if (serverCreated.getAsBoolean()) {
                awaitFinalSave();
            }
        } catch (RuntimeException | LinkageError e) {
            log.warning("Strata could not wait for the server's final save (" + e + "); protecting the worlds now");
        }
        for (Path root : roots) {
            armUnlessHeldElsewhere(root);
        }
    }

    /**
     * Arms {@code root} unless another process holds it (ruling R18). By the time the hook runs, this JVM may no
     * longer hold the world (after {@code /stop}, Paper closed it, releasing {@code session.lock}, before
     * {@code System.exit}) or may never have held it (Paper stopped before it took the lock), and another server may
     * have opened it since: its {@code level.dat} is left exactly as it is. Free, absent or still held by this JVM (a
     * signal while the server still has the world open), it is armed while the probe holds or leaves that lock.
     */
    private void armUnlessHeldElsewhere(Path root) {
        try (SessionLock lock = SessionLock.probe(root)) {
            if (lock.state() == SessionLock.State.HELD_ELSEWHERE || lock.state() == SessionLock.State.UNKNOWN) {
                if (GuardKeeper.levelDatIsArmed(root)) {
                    return; // mode B, or that process has armed it: nothing is left to do
                }
                log.warning("World " + root + " " + lock.describeUse() + ", so Strata"
                        + " leaves its level.dat as it is. Strata lifted this world's protection against servers"
                        + " without Strata for this run, so the world is now unprotected: once that process has let it"
                        + " go, protect it again (start the server with Strata and stop it, or run 'strata-cli"
                        + " convert' on it)");
                return;
            }
            GuardKeeper.armSaved(root, log);
        }
    }

    private void awaitFinalSave() {
        long deadline = System.nanoTime() + timeout.toNanos();
        FinalSave expected = finalSave;
        if (keeperAttached.get()) {
            while (expected == null && System.nanoTime() < deadline && sleep()) {
                expected = finalSave;
            }
        } else if (expected == null && !roots.isEmpty()) {
            Path root = roots.iterator().next(); // the bootstrapper's: the main world
            try (SessionLock lock = SessionLock.probe(root)) {
                if (!lock.inUse()) {
                    return; // the server took the lock before anything else, and releases it after its last save
                }
            }
            expected = new FinalSave(root, identity(root));
        }
        if (expected == null) {
            log.warning("Strata did not see the server stop within " + timeout.toSeconds() + " s; protecting the"
                    + " worlds now, without waiting for the server's final save");
            return;
        }
        // A missing level.dat is the moment between the two renames of Paper's save: the new file is still to come.
        for (Object now = identity(expected.root()); now == null || now.equals(expected.levelDat());
                now = identity(expected.root())) {
            if (System.nanoTime() >= deadline || !sleep()) {
                log.warning("Strata waited " + timeout.toSeconds() + " s for the server's final save of "
                        + expected.root().resolve(WorldGuard.LEVEL_DAT) + "; protecting the worlds now");
                return;
            }
        }
    }

    private static boolean sleep() {
        try {
            Thread.sleep(POLL_MILLIS);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /**
     * What tells one {@code level.dat} from the next: its file key (inode) where the file system has one, its time
     * and its size; null if there is none. Paper replaces the file by a rename, so a save gives a new identity.
     */
    static @Nullable Object identity(Path root) {
        try {
            BasicFileAttributes a = Files.readAttributes(root.resolve(WorldGuard.LEVEL_DAT), BasicFileAttributes.class);
            return java.util.List.of(String.valueOf(a.fileKey()), a.lastModifiedTime(), a.creationTime(), a.size());
        } catch (NoSuchFileException e) {
            return null;
        } catch (IOException e) {
            return e.toString();
        }
    }
}
