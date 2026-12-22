package org.alex_melan.strata.plugin;

import static java.nio.file.StandardWatchEventKinds.ENTRY_CREATE;
import static java.nio.file.StandardWatchEventKinds.ENTRY_MODIFY;
import static java.nio.file.StandardWatchEventKinds.OVERFLOW;

import java.io.IOException;
import java.nio.file.ClosedWatchServiceException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.WatchEvent;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import org.alex_melan.strata.format.Links;
import org.alex_melan.strata.format.guard.WorldGuard;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.server.ServerLoadEvent;
import org.bukkit.event.world.WorldSaveEvent;
import org.jspecify.annotations.Nullable;

/**
 * Keeps the worlds Strata runs in armed ({@link WorldGuard}, spec 6.6) while the server runs and when it stops.
 *
 * <p><b>With the Strata agent</b> (mode B, {@link LevelDatHooks}) Paper itself writes the {@code level.dat} of a
 * protected world armed; the keeper arms a world as soon as it is protected, and its checks normally find nothing to
 * do.
 *
 * <p><b>Without it</b> (mode A) the bootstrapper lifts the guard of the main world on disk so that Paper opens it;
 * Paper itself then writes {@code level.dat} with its own series (unarmed) every time it saves:
 * {@code MinecraftServer.saveGlobalData}, on the server thread, through {@code level<random>.dat} and two renames
 * ({@code level.dat} becomes {@code level.dat_old}, the new file becomes {@code level.dat}; Paper 26.1.2 and 26.3).
 * The keeper arms each protected world again after every such write, so that a server without Strata that is started
 * after a crash still refuses it:
 *
 * <ul>
 *   <li>at the end of the startup ({@code ServerLoadEvent}), not before: Paper migrates the dimensions of the main
 *       world after the STARTUP plugins are enabled, and that migration reads {@code level.dat} with the same
 *       version check ({@code WorldMigrationSupport.readFixedLevelData}), so an armed file would stop the server;
 *   <li>on {@code WorldSaveEvent}, which Paper fires right after {@code saveGlobalData} in every save (autosave,
 *       {@code /save-all});
 *   <li>when a watcher ({@link WatchService} on the world folder) sees {@code level.dat} or {@code level.dat_old}
 *       created or modified, which also catches saves without {@code WorldSaveEvent} ({@code /save-off});
 *   <li>every 5 seconds (the plugin's timer calls {@link #checkAll});
 *   <li>when the plugin is disabled ({@link #disable}).
 * </ul>
 *
 * <p>While the plugin is enabled, every check runs on the server thread, the thread that writes {@code level.dat}:
 * the watcher only asks for a check there, so re-arming never interleaves with a save and never overwrites a newer
 * file with an older one. After {@link #disable} there is no server thread to ask, and Paper writes {@code level.dat}
 * exactly once more (the final save comes after the plugins are disabled); the watcher then arms on its own thread
 * as soon as that write is complete, and the {@link ExitGuard} arms once more when the JVM exits.
 *
 * <p><b>Known limits of mode A (accepted, ruling T12-a).</b> {@code level.dat} is unarmed on disk (a server without
 * Strata would open the world) in three windows: the whole startup, from the bootstrapper until {@code ServerLoadEvent}
 * (seconds to tens of seconds; arming earlier would make Paper's own dimension migration fail); the milliseconds
 * between each save and the check after it; the milliseconds between the final save and the watcher's re-arm. A
 * {@code kill -9} or a power loss in one of them leaves the world unarmed until Strata runs again. Mode B has none of
 * them, because there Paper writes the armed series itself.
 *
 * <p>If the bootstrapper has lifted the guard but the plugin then never comes to life, so that neither this keeper nor
 * {@link StrataStop} runs, {@link PluginWatch} halts the server before it uses the worlds.
 */
final class GuardKeeper implements Listener {

    /** The period of the plugin's timer that calls {@link #checkAll}, in server ticks: 5 s. */
    static final long CHECK_PERIOD_TICKS = 100;

    private final GuardLog log;
    private final ExitGuard exitGuard;
    private final Executor serverThread;
    private final Supplier<Optional<Path>> mainWorld;
    private final @Nullable LevelDatHooks hooks;
    private final Set<Path> roots = ConcurrentHashMap.newKeySet();
    /** The last failure reported per world, so that a lasting problem is logged once, not every 5 seconds. */
    private final Map<Path, String> failures = new ConcurrentHashMap<>();
    private final AtomicBoolean checkRequested = new AtomicBoolean();

    private volatile boolean active;
    private volatile boolean disabled;
    private volatile boolean closed;
    private @Nullable WatchService watcher;

    /**
     * @param serverThread runs a task on the server thread (the Bukkit scheduler)
     * @param mainWorld the world folder of the server's first world, whose {@code level.dat} the server writes
     * @param hooks mode B: Paper itself writes the protected worlds' {@code level.dat} armed; null in mode A
     */
    GuardKeeper(GuardLog log, ExitGuard exitGuard, Executor serverThread, Supplier<Optional<Path>> mainWorld,
            @Nullable LevelDatHooks hooks) {
        this.log = Objects.requireNonNull(log, "log");
        this.exitGuard = Objects.requireNonNull(exitGuard, "exitGuard");
        this.serverThread = Objects.requireNonNull(serverThread, "serverThread");
        this.mainWorld = Objects.requireNonNull(mainWorld, "mainWorld");
        this.hooks = hooks;
        exitGuard.attachKeeper();
    }

    /**
     * Keeps {@code root} (a world folder) armed from now on: at once in mode B or if the server has started, else then.
     */
    void protect(Path root) {
        Path world = root.toAbsolutePath().normalize();
        exitGuard.add(world);
        if (hooks != null) {
            hooks.guard(world);
        }
        if (!roots.add(world)) {
            return;
        }
        synchronized (this) {
            if (watcher != null) {
                register(watcher, world);
            }
        }
        if (mayArm()) {
            arm(world);
        }
    }

    /**
     * Strata runs in this world: in mode B the server may read its armed {@code level.dat} (Paper does so again
     * while it migrates the dimensions).
     */
    void serve(Path root) {
        if (hooks != null) {
            hooks.open(root);
        }
    }

    /**
     * Whether {@code level.dat} may be armed: in mode A not before the server has started, because Paper may still
     * migrate the dimensions, and that reads the file.
     */
    private boolean mayArm() {
        return active || disabled || hooks != null;
    }

    /** The worlds kept armed. */
    Set<Path> roots() {
        return Set.copyOf(roots);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onServerLoad(ServerLoadEvent event) {
        activate();
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onWorldSave(WorldSaveEvent event) {
        checkAll();
    }

    /** Whether the server has finished starting ({@code ServerLoadEvent}); worlds created later come from plugins. */
    boolean serverStarted() {
        return active;
    }

    /**
     * Arms every protected world now, whether the server has started or not: before the JVM is halted during the
     * startup ({@link StrataStop}), when no exit hook will run.
     */
    void armAll() {
        for (Path root : roots) {
            arm(root);
        }
    }

    /** The server has started: arms every world and starts watching them. */
    void activate() {
        if (active || disabled) {
            return;
        }
        active = true;
        startWatcher();
        checkAll();
    }

    /** Arms every protected world that the server has saved and that is not armed (server thread). */
    void checkAll() {
        if (!mayArm()) {
            return;
        }
        for (Path root : roots) {
            arm(root);
        }
    }

    /**
     * The plugin is being disabled (server thread): arms every world, whether the server started or not, and lets the
     * watcher and the exit hook take care of the final save that follows.
     */
    void disable() {
        disabled = true;
        for (Path root : roots) {
            arm(root);
        }
        Optional<Path> main = mainWorld.get();
        main.or(() -> roots.stream().findFirst()).ifPresent(exitGuard::expectFinalSave);
        startWatcher();
    }

    /** Stops the watcher (tests; the JVM ends it otherwise). */
    void close() {
        closed = true;
        WatchService w;
        synchronized (this) {
            w = watcher;
            watcher = null;
        }
        if (w != null) {
            try {
                w.close();
            } catch (IOException e) {
                // nothing to do
            }
        }
    }

    private void arm(Path root) {
        Optional<String> failure = armSaved(root, log, failures.get(root));
        if (failure.isPresent()) {
            failures.put(root, failure.get());
        } else if (failures.remove(root) != null) {
            log.info("World " + root + " is protected again against servers without Strata");
        }
    }

    /**
     * Arms {@code root} if the server has saved it ({@code level.dat} or {@code level.dat_old} exists; a world created
     * in this run has neither until its first save). Never throws.
     *
     * @param alreadyReported the failure reported for this world last time; the same failure is not logged again
     * @return the failure, empty if the world is armed or not saved yet
     */
    static Optional<String> armSaved(Path root, GuardLog log, @Nullable String alreadyReported) {
        if (!saved(root)) {
            return Optional.empty();
        }
        try {
            WorldGuard.arm(root);
            return Optional.empty();
        } catch (IOException | RuntimeException e) {
            String failure = e.getMessage() != null ? e.getMessage() : e.toString();
            if (failure.equals(alreadyReported)) {
                return Optional.of(failure);
            }
            if (levelDatIsArmed(root)) {
                log.warning("World " + root + ": level.dat is protected against servers without Strata, but"
                        + " level.dat_old, the copy a server falls back to, is not: " + failure + ". The server's next"
                        + " save replaces it");
            } else {
                log.severe("World " + root + " is not protected against servers without Strata: " + failure
                        + ". A server without Strata would generate new terrain where its chunks are; do not start one"
                        + " on this world until the problem is fixed");
            }
            return Optional.of(failure);
        }
    }

    static boolean levelDatIsArmed(Path root) {
        try {
            return WorldGuard.isArmed(root);
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    /** Whether a folder holds Strata data. */
    enum StrataData {
        /** It holds none. */
        NONE,
        /** It does. */
        FOUND,
        /** It cannot be told; everything that decides anything takes it as "it does". */
        ASSUMED;

        /** For messages: "holds", or "may hold". */
        String verb() {
            return this == ASSUMED ? "may hold" : "holds";
        }
    }

    /**
     * Whether {@code folder} (a world or one of its dimension folders) holds Strata data ({@link WorldGuard#hasStrataData}:
     * only the storage folders a server with Strata writes count, ruling R27). Only a folder that does not exist holds
     * none; any other failure of the scan of those paths (an unreadable storage folder, a link to a disk that is not
     * mounted...) is logged and taken to mean that it does, so that a world is never opened without Strata because its
     * data could not be seen. Folders of the world folder that Strata never writes ({@code lost+found},
     * {@code .snapshots}, backups) are not looked at; below {@code dimensions/} any unreadable folder counts as "may
     * hold data".
     */
    static StrataData strataData(Path folder, GuardLog log) {
        return scan(folder, log, f -> {
            if (WorldGuard.hasStrataData(f)) {
                return true;
            }
            DimensionFolders.requireNoBrokenLink(f); // the scan takes a link that leads nowhere for a missing folder
            return false;
        });
    }

    /** {@link #strataData} as a decision: found, or not known to be absent. */
    static boolean holdsStrataData(Path folder, GuardLog log) {
        return strataData(folder, log) != StrataData.NONE;
    }

    /** Like {@link #holdsStrataData(Path, GuardLog)} for one storage folder ({@code region}, {@code entities}...). */
    static boolean storageHoldsStrataData(Path storageFolder, GuardLog log) {
        return scan(storageFolder, log, f -> {
            DimensionFolders.requireReachable(f);
            return WorldGuard.storageFolderHoldsStrataData(f);
        }) != StrataData.NONE;
    }

    @FunctionalInterface
    private interface Scan {
        boolean holdsStrataData(Path folder) throws IOException;
    }

    private static StrataData scan(Path folder, GuardLog log, Scan scan) {
        try {
            return scan.holdsStrataData(folder) ? StrataData.FOUND : StrataData.NONE;
        } catch (IOException | RuntimeException e) {
            if (e instanceof java.nio.file.NoSuchFileException && Files.notExists(folder)
                    && !Links.isLink(folder)) {
                return StrataData.NONE; // the folder itself is missing (a world that is being created)
            }
            log.warning(cannotScan(folder, e));
            return StrataData.ASSUMED;
        }
    }

    static String cannotScan(Path folder, Exception e) {
        return "Strata cannot tell whether " + folder + " holds Strata data (" + e + "), so it assumes it does: its"
                + " worlds are not opened without Strata";
    }

    /** Whether the server has saved the world: it has {@code level.dat} or {@code level.dat_old}. */
    static boolean saved(Path root) {
        return Files.exists(root.resolve(WorldGuard.LEVEL_DAT)) || Files.exists(root.resolve(WorldGuard.LEVEL_DAT_OLD));
    }

    /** Arms {@code root} (see {@link #armSaved(Path, GuardLog, String)}), logging every failure. */
    static void armSaved(Path root, GuardLog log) {
        armSaved(root, log, null);
    }

    // ---- the watcher ---------------------------------------------------------------------------------------------

    private void startWatcher() {
        WatchService service;
        synchronized (this) {
            if (watcher != null || closed) {
                return;
            }
            try {
                service = FileSystems.getDefault().newWatchService();
            } catch (IOException | UnsupportedOperationException e) {
                log.warning("Strata cannot watch level.dat (" + e + "); it is protected again every "
                        + CHECK_PERIOD_TICKS / 20 + " s and after every save instead");
                return;
            }
            watcher = service;
            for (Path root : roots) {
                register(service, root);
            }
        }
        Thread thread = new Thread(() -> watch(service), "Strata world guard (watcher)");
        thread.setDaemon(true);
        thread.start();
    }

    private void register(WatchService service, Path root) {
        try {
            root.register(service, ENTRY_CREATE, ENTRY_MODIFY);
        } catch (IOException | UnsupportedOperationException | ClosedWatchServiceException e) {
            // A world folder that does not exist yet, or a file system that cannot be watched: the other checks remain.
        }
    }

    private void watch(WatchService service) {
        try {
            while (true) {
                WatchKey key = service.take();
                boolean levelDat = false;
                for (WatchEvent<?> event : key.pollEvents()) {
                    if (event.kind() == OVERFLOW || event.context() instanceof Path name
                            && (name.toString().equals(WorldGuard.LEVEL_DAT)
                                    || name.toString().equals(WorldGuard.LEVEL_DAT_OLD))) {
                        levelDat = true;
                    }
                }
                Path root = (Path) key.watchable();
                key.reset();
                if (levelDat) {
                    levelDatChanged(root);
                }
            }
        } catch (ClosedWatchServiceException | InterruptedException e) {
            // closed
        } catch (RuntimeException | LinkageError e) {
            log.warning("Strata stopped watching level.dat (" + e + "); the other checks remain");
        }
    }

    private void levelDatChanged(Path root) {
        if (disabled) {
            arm(root); // the server's final save: there is no server thread to ask any more, and nothing follows it
            return;
        }
        if (!checkRequested.compareAndSet(false, true)) {
            return; // a check is already on its way
        }
        try {
            serverThread.execute(() -> {
                checkRequested.set(false);
                checkAll();
            });
        } catch (RuntimeException e) { // the scheduler refuses tasks of a plugin that is being disabled
            checkRequested.set(false);
            if (disabled) {
                arm(root);
            }
        }
    }
}
