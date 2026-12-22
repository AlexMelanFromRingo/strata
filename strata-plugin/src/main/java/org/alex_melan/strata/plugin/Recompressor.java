package org.alex_melan.strata.plugin;

import java.io.IOException;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.TreeSet;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.DoubleSupplier;
import java.util.function.LongSupplier;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.alex_melan.strata.format.StorageType;
import org.alex_melan.strata.format.anvil.RegionCoords;
import org.alex_melan.strata.format.anvil.RegionFileNames;
import org.alex_melan.strata.format.codec.ChunkCodec;
import org.alex_melan.strata.format.codec.CodecId;
import org.alex_melan.strata.format.codec.EncodedChunk;
import org.alex_melan.strata.format.container.ChunkEntry;
import org.jspecify.annotations.Nullable;

/**
 * Stores cold chunks anew with the dense codec while the server runs (spec 6.9), and with {@code convert-mca} moves
 * chunks out of {@code .mca} files (spec 6.8).
 *
 * <p>One thread walks through the region files of the worlds, over and over. It works on a region through the
 * {@link RegionBridge} that the server uses, and encodes without holding its lock: a chunk that the server writes or
 * deletes in the meantime stays as the server left it ({@link RegionBridge#replace}). A new form is stored only after
 * it was decoded again and compared; until the region file is compacted, the old one stays in it.
 *
 * <p>After every chunk the thread sleeps long enough to keep to its share of a processor core, and it pauses while the
 * server's ticks take too long. It never throws anything at the server: a chunk it cannot read or encode stays as it
 * is, with a warning in the log.
 */
final class Recompressor {

    /** The storage folders of one dimension. */
    private static final class Target {
        final WorldBackend world;
        final Path dimension;
        final OptionalLong seed;
        /** Set by {@link #remove}; the thread then leaves the dimension after the chunk at hand. */
        volatile boolean removed;

        Target(WorldBackend world, Path dimension, OptionalLong seed) {
            this.world = world;
            this.dimension = dimension;
            this.seed = seed;
        }
    }

    /** A region file as it was when it was last looked at, and when its next chunk becomes cold (epoch seconds). */
    private record Settled(long size, FileTime modified, long nextCold) {}

    private static final long START_DELAY_MILLIS = 60_000;
    private static final long PASS_PAUSE_MILLIS = 10 * 60_000;
    private static final long BUSY_PAUSE_MILLIS = 5_000;
    private static final long BUSY_CHECK_NANOS = 1_000_000_000L;
    private static final long STOP_TIMEOUT_MILLIS = 15_000;
    /** Compactions and a slow disk count as work, too, but must not make the thread sleep for minutes. */
    private static final long MAX_REST_MILLIS = 30_000;

    private final Recompression settings;
    private final DoubleSupplier mspt;
    private final LongSupplier clock;
    private final Logger log;
    private final List<Target> targets = new CopyOnWriteArrayList<>();
    /** Only the thread uses it. */
    private final Map<Path, Settled> settled = new HashMap<>();

    private final Object monitor = new Object();
    /** Guarded by {@link #monitor}. */
    private @Nullable Thread thread;
    /** The dimension the thread is in. Guarded by {@link #monitor}. */
    private @Nullable Target current;
    private volatile boolean stopping;
    private volatile String state = "starts soon";
    private long nextBusyCheck = System.nanoTime();

    /**
     * @param mspt the server's average tick time in milliseconds; called from the thread
     * @param clock seconds since the epoch
     */
    Recompressor(Recompression settings, DoubleSupplier mspt, LongSupplier clock, Logger log) {
        this.settings = Objects.requireNonNull(settings, "settings");
        this.mspt = Objects.requireNonNull(mspt, "mspt");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.log = Objects.requireNonNull(log, "log");
    }

    // --- called by the server ----------------------------------------------------------------------------------------

    /** Starts the thread; nothing happens if the configuration leaves it nothing to do. */
    void start() {
        if (!settings.active()) {
            return;
        }
        synchronized (monitor) {
            if (thread != null || stopping) {
                return;
            }
            Thread t = new Thread(this::run, "Strata recompression");
            t.setDaemon(true);
            t.setPriority(Thread.MIN_PRIORITY);
            thread = t;
            t.start();
        }
    }

    /** Strata serves this dimension from now on. */
    void add(WorldBackend world, Path dimension, OptionalLong seed) {
        targets.add(new Target(world, dimension.toAbsolutePath().normalize(), seed));
    }

    /** The dimension is about to be unloaded: once this returns, none of its files is in use by the thread. */
    void remove(Path dimension) {
        Path folder = dimension.toAbsolutePath().normalize();
        for (Target target : targets) {
            if (target.dimension.equals(folder)) {
                target.removed = true;
                targets.remove(target);
                waitUntil(() -> current != target, "a region of " + folder);
            }
        }
    }

    /** Stops for good; once this returns, the thread uses no region file. */
    void stop() {
        stopping = true;
        waitUntil(() -> thread == null, "a region file");
    }

    /** For {@code /strata status}. */
    String describe() {
        if (!settings.active()) {
            return "off";
        }
        return state;
    }

    @FunctionalInterface
    private interface Condition {
        boolean holds();
    }

    private void waitUntil(Condition condition, String what) {
        long deadline = System.nanoTime() + STOP_TIMEOUT_MILLIS * 1_000_000;
        boolean interrupted = false;
        synchronized (monitor) {
            monitor.notifyAll(); // it may be asleep
            while (!condition.holds()) {
                long left = (deadline - System.nanoTime()) / 1_000_000;
                if (left <= 0) {
                    log.warning("The background recompression is still busy with " + what + " after "
                            + STOP_TIMEOUT_MILLIS / 1000 + " s (a slow disk?); going on without waiting for it");
                    break;
                }
                try {
                    monitor.wait(left);
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    // --- the thread --------------------------------------------------------------------------------------------------

    private void run() {
        try {
            rest(START_DELAY_MILLIS, null);
            while (!stopping) {
                pass();
                if (!stopping) {
                    state = "waiting for chunks to become cold";
                    rest(PASS_PAUSE_MILLIS, null);
                }
            }
        } catch (Throwable t) {
            state = "stopped after an error (see the log)";
            log.log(Level.SEVERE, "The background recompression has stopped; the server and its chunks are not affected",
                    t);
        } finally {
            synchronized (monitor) {
                thread = null;
                current = null;
                monitor.notifyAll();
            }
        }
    }

    /** Looks at every region file once. */
    void pass() {
        for (Target target : targets) {
            synchronized (monitor) {
                if (stopping || target.removed) {
                    continue;
                }
                current = target;
            }
            try {
                for (StorageType type : StorageType.values()) {
                    storage(target, type);
                }
            } finally {
                synchronized (monitor) {
                    current = null;
                    monitor.notifyAll();
                }
            }
        }
    }

    private boolean leaving(Target target) {
        return stopping || target.removed;
    }

    private void storage(Target target, StorageType type) {
        boolean dense = settings.enabled() && type == StorageType.CHUNK;
        if (!dense && !settings.convertMca()) {
            return;
        }
        Path folder = target.dimension.resolve(type.dirName());
        for (RegionCoords region : regions(folder, dense)) {
            if (leaving(target)) {
                return;
            }
            Path file = folder.resolve(RegionFileNames.name(region.x(), region.z(), "strata"));
            Path mca = folder.resolve(RegionFileNames.name(region.x(), region.z(), "mca"));
            boolean convert = settings.convertMca() && Files.exists(mca) && !isSettled(mca);
            if (!convert && (!dense || isSettled(file))) {
                continue;
            }
            long nextCold = Long.MAX_VALUE;
            try {
                nextCold = region(target, type, file, region, dense, convert);
            } catch (IOException | RuntimeException e) {
                log.log(Level.WARNING, "Background recompression: " + file + " is left as it is: "
                        + Quarantine.message(e), e);
            }
            if (!leaving(target)) { // else it may not have been looked at in full
                settle(file, nextCold);
                settle(mca, Long.MAX_VALUE);
            }
        }
    }

    /** The regions of a folder, sorted; a folder that cannot be listed is empty (the server itself will complain). */
    private Iterable<RegionCoords> regions(Path folder, boolean dense) {
        TreeSet<RegionCoords> regions = new TreeSet<>(
                Comparator.comparingInt(RegionCoords::x).thenComparingInt(RegionCoords::z));
        try (DirectoryStream<Path> files = Files.newDirectoryStream(folder)) {
            for (Path file : files) {
                String name = file.getFileName().toString();
                if (dense) {
                    RegionFileNames.parse(name, "strata").ifPresent(regions::add);
                }
                if (settings.convertMca()) {
                    RegionFileNames.parse(name, "mca").ifPresent(regions::add);
                }
            }
        } catch (NoSuchFileException e) {
            // nothing saved there yet
        } catch (IOException | DirectoryIteratorException e) {
            log.log(Level.FINE, "Background recompression: cannot list " + folder, e);
        }
        return regions;
    }

    /** @return when the next chunk of the region becomes cold, in seconds since the epoch */
    private long region(Target target, StorageType type, Path file, RegionCoords region, boolean dense,
            boolean convert) throws IOException {
        // Sync: if the server opens this region while we hold it, it gets this instance and its setting.
        RegionBridge bridge = target.world.acquire(type, file.getParent(), region.x(), region.z(), true);
        List<String> problems = new ArrayList<>();
        long nextCold = Long.MAX_VALUE;
        try {
            if (convert) {
                convert(target, type, bridge, problems);
            }
            if (dense) {
                nextCold = recompress(target, bridge, problems);
            }
        } finally {
            target.world.release(bridge); // may compact, and delete an .mca file that Strata has taken over
        }
        if (!problems.isEmpty()) {
            log.warning("Background recompression: " + problems.size() + " chunks of " + file
                    + " are left as they are. The first: " + problems.getFirst());
        }
        return nextCold;
    }

    /** @return when the next chunk of the region becomes cold, in seconds since the epoch */
    private long recompress(Target target, RegionBridge bridge, List<String> problems) throws IOException {
        long coldAfter = settings.coldAfter().toSeconds();
        long nextCold = Long.MAX_VALUE;
        boolean replaced = false;
        for (int index : bridge.strataIndexes()) {
            int x = index % 32;
            int z = index / 32;
            ChunkEntry entry = bridge.entry(x, z).orElse(null);
            if (entry == null || entry.tombstone() || entry.corrupted() || entry.codec() == CodecId.DENSE) {
                continue;
            }
            long coldAt = Integer.toUnsignedLong(entry.timestamp()) + coldAfter;
            if (coldAt > clock.getAsLong()) {
                nextCold = Math.min(nextCold, coldAt);
                continue;
            }
            if (!mayWork(target)) {
                break;
            }
            state = "recompressing " + bridge.file().getFileName();
            long start = System.nanoTime();
            try {
                RegionBridge.StoredRecord old = bridge.readStored(x, z);
                if (old != null) {
                    Optional<EncodedChunk> chunk =
                            ChunkCodec.denser(old.chunk(), target.world.dictionaries(), target.seed);
                    replaced |= chunk.isPresent() && bridge.replace(x, z, old, chunk.get());
                }
            } catch (IOException | RuntimeException e) {
                problems.add("chunk (" + x + ", " + z + "): " + Quarantine.message(e));
            }
            restAfter(start, target);
        }
        if (replaced) {
            long start = System.nanoTime();
            bridge.compactAfterReplacing();
            restAfter(start, target);
        }
        return nextCold;
    }

    /** Copies the chunks that only the {@code .mca} file has; the bridge deletes that file when it is closed. */
    private void convert(Target target, StorageType type, RegionBridge bridge, List<String> problems) {
        for (int index : bridge.unconvertedIndexes()) {
            if (!mayWork(target)) {
                return;
            }
            state = "converting " + bridge.file().getFileName();
            long start = System.nanoTime();
            int x = index % 32;
            int z = index / 32;
            try {
                RegionBridge.StoredChunk chunk = bridge.readUnconverted(x, z);
                if (chunk != null) {
                    byte[] nbt = chunk.nbt();
                    bridge.addConverted(x, z, target.world.encoder(type).encode(nbt, 0, nbt.length), chunk.timestamp());
                }
            } catch (IOException | RuntimeException e) {
                problems.add("chunk (" + x + ", " + z + ") of the .mca file: " + Quarantine.message(e));
            }
            restAfter(start, target);
        }
    }

    // --- pace --------------------------------------------------------------------------------------------------------

    /** Waits while the server is busy; false if the thread is to stop or to leave {@code target}. */
    private boolean mayWork(Target target) {
        if (System.nanoTime() - nextBusyCheck < 0) {
            return !leaving(target);
        }
        double tick = mspt.getAsDouble();
        while (tick > settings.maxMspt() && !leaving(target)) {
            state = String.format(Locale.ROOT, "paused: the server is busy (%.1f ms per tick)", tick);
            rest(BUSY_PAUSE_MILLIS, target);
            tick = mspt.getAsDouble();
        }
        nextBusyCheck = System.nanoTime() + BUSY_CHECK_NANOS;
        return !leaving(target);
    }

    /** Sleeps so that the work since {@code start} was only the configured share of the time. */
    private void restAfter(long start, Target target) {
        long worked = System.nanoTime() - start;
        long rest = worked / settings.cpuPercent() * (100 - settings.cpuPercent()) / 1_000_000;
        rest(Math.min(rest, MAX_REST_MILLIS), target);
    }

    /** Sleeps, but not when the thread is to stop or to leave {@code target}. */
    private void rest(long millis, @Nullable Target target) {
        long deadline = System.nanoTime() + millis * 1_000_000;
        synchronized (monitor) {
            while (!stopping && (target == null || !target.removed)) {
                long left = (deadline - System.nanoTime()) / 1_000_000;
                if (left <= 0) {
                    return;
                }
                try {
                    monitor.wait(left);
                } catch (InterruptedException e) {
                    return; // nobody interrupts this thread; an interrupt would close the region files it uses
                }
            }
        }
    }

    // --- which regions need no look ----------------------------------------------------------------------------------

    /** Whether the file is as it was when it was last looked at, and none of its chunks has become cold since. */
    private boolean isSettled(Path file) {
        Settled before = settled.get(file);
        return before != null && clock.getAsLong() < before.nextCold && before.equals(look(file, before.nextCold));
    }

    private void settle(Path file, long nextCold) {
        Settled now = look(file, nextCold);
        if (now == null) {
            settled.remove(file);
        } else {
            settled.put(file, now);
        }
    }

    private static @Nullable Settled look(Path file, long nextCold) {
        try {
            BasicFileAttributes attributes = Files.readAttributes(file, BasicFileAttributes.class);
            return new Settled(attributes.size(), attributes.lastModifiedTime(), nextCold);
        } catch (IOException e) {
            return null;
        }
    }
}
