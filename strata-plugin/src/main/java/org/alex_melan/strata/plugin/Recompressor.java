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
import java.util.OptionalLong;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.DoubleSupplier;
import java.util.function.LongSupplier;
import java.util.function.ToLongFunction;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.alex_melan.strata.format.StorageType;
import org.alex_melan.strata.format.StrataFormatException;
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
 * server's ticks take too long. It leaves the server room on the disk: it starts on a region only if twice the region's
 * size and {@value #SPARE_BYTES} bytes are free, and gives up for a while when a write fails. It never throws anything
 * at the server: a chunk it cannot read or encode stays as it is, with a warning in the log.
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

    /** What tells whether anybody has written to a file. */
    private record Stamp(long size, FileTime modified) {}

    /** A region file as it was before it was last looked at, and when its next chunk becomes cold (epoch seconds). */
    private record Settled(Stamp stamp, long nextCold) {}

    /** Why the work on a storage folder does not go on; the other folders may be on another disk. */
    private static final class Trouble {
        String reason = "";
        boolean saidDiskIsFull;
        /** Attempts in a row that ended with a failed write. */
        int failures;
        int passesToSkip;
        /** Where the last write failed. The next attempt begins behind it: maybe only this region is affected. */
        @Nullable RegionCoords failedAt;
    }

    /** The disk refused a write, so there is no point in going on with the next region of the folder. */
    private static final class WriteFailed extends IOException {
        private static final long serialVersionUID = 1L;

        WriteFailed(IOException cause) {
            super(Quarantine.message(cause), cause);
        }
    }

    private static final long START_DELAY_MILLIS = 60_000;
    private static final long PASS_PAUSE_MILLIS = 10 * 60_000;
    /** The pause of a folder doubles with every attempt in a row that ended with a failed write, this often at most. */
    private static final int MAX_DOUBLINGS = 5;
    static final long SPARE_BYTES = 1L << 30;
    private static final long BUSY_PAUSE_MILLIS = 5_000;
    private static final long BUSY_CHECK_NANOS = 1_000_000_000L;
    private static final long STOP_TIMEOUT_MILLIS = 15_000;
    /** Compactions and a slow disk count as work, too, but must not make the thread sleep for minutes. */
    private static final long MAX_REST_MILLIS = 30_000;

    private final Recompression settings;
    private final DoubleSupplier mspt;
    private final LongSupplier clock;
    private final Logger log;
    private final ToLongFunction<Path> freeSpace;
    private final List<Target> targets = new CopyOnWriteArrayList<>();
    /** Only the thread uses it. */
    private final Map<Path, Settled> settled = new HashMap<>();
    /**
     * Chunks (by index: their time and size) that the dense codec makes no smaller, or that could not be read: each is
     * tried once in a run of the server. Only the thread uses it.
     */
    private final Map<Path, Map<Integer, Long>> triedInVain = new HashMap<>();
    /** The storage folders (one of a dimension each) where the work cannot go on. Only the thread uses it. */
    private final Map<Path, Trouble> troubles = new TreeMap<>();

    private final Object monitor = new Object();
    /** Guarded by {@link #monitor}. */
    private @Nullable Thread thread;
    /** The dimension the thread is in. Guarded by {@link #monitor}. */
    private @Nullable Target current;
    private volatile boolean stopping;
    private volatile String state = "starts a minute after the server";
    private long nextBusyCheck = System.nanoTime();

    /**
     * @param mspt the server's average tick time in milliseconds; called from the thread
     * @param clock seconds since the epoch
     */
    Recompressor(Recompression settings, DoubleSupplier mspt, LongSupplier clock, Logger log) {
        this(settings, mspt, clock, log, Recompressor::usableSpace);
    }

    /** @param freeSpace the bytes that are free on the disk of a folder */
    Recompressor(Recompression settings, DoubleSupplier mspt, LongSupplier clock, Logger log,
            ToLongFunction<Path> freeSpace) {
        this.settings = Objects.requireNonNull(settings, "settings");
        this.mspt = Objects.requireNonNull(mspt, "mspt");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.log = Objects.requireNonNull(log, "log");
        this.freeSpace = Objects.requireNonNull(freeSpace, "freeSpace");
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
                    state = stateAfterPass();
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

    private String stateAfterPass() {
        if (troubles.isEmpty()) {
            return "waiting for chunks to become cold";
        }
        Map.Entry<Path, Trouble> first = troubles.entrySet().iterator().next();
        return "paused in " + first.getKey() + ": " + first.getValue().reason
                + (troubles.size() == 1 ? "" : " (and in " + (troubles.size() - 1) + " more folders)");
    }

    /** Looks at every region file once; leaves out the rest of a folder whose disk is full or fails. */
    void pass() {
        settled.keySet().removeIf(this::isOfNoTarget);
        triedInVain.keySet().removeIf(this::isOfNoTarget);
        troubles.keySet().removeIf(this::isOfNoTarget);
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

    private boolean isOfNoTarget(Path file) {
        return targets.stream().noneMatch(target -> file.startsWith(target.dimension));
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
        Trouble trouble = troubles.get(folder);
        if (trouble != null && trouble.passesToSkip > 0) {
            trouble.passesToSkip--;
            return;
        }
        for (RegionCoords region : regions(folder, dense, trouble == null ? null : trouble.failedAt)) {
            if (leaving(target)) {
                return;
            }
            Path file = folder.resolve(RegionFileNames.name(region.x(), region.z(), "strata"));
            Path mca = folder.resolve(RegionFileNames.name(region.x(), region.z(), "mca"));
            boolean convert = settings.convertMca() && Files.exists(mca) && !isSettled(mca);
            if (!convert && (!dense || isSettled(file))) {
                continue;
            }
            // As they are before: if anybody, this thread included, writes to them from here on, the next pass looks again.
            Stamp fileBefore = stamp(file);
            Stamp mcaBefore = stamp(mca);
            if (!hasRoomFor(folder, fileBefore, convert ? mcaBefore : null)) {
                return;
            }
            long nextCold = Long.MAX_VALUE;
            try {
                nextCold = region(target, type, file, region, dense, convert);
            } catch (WriteFailed e) {
                Trouble failed = troubles.computeIfAbsent(folder, f -> new Trouble());
                failed.reason = "a write failed (" + e.getMessage() + ")";
                failed.failures++;
                failed.passesToSkip = (1 << Math.min(failed.failures, MAX_DOUBLINGS)) - 1;
                failed.failedAt = region;
                log.log(Level.WARNING, "Background recompression: writing to " + file + " failed; this folder has to"
                        + " wait. Every chunk is still there: " + e.getMessage(), e);
                return;
            } catch (IOException | RuntimeException e) {
                log.log(Level.WARNING, "Background recompression: " + file + " is left as it is: "
                        + Quarantine.message(e), e);
            }
            if (!leaving(target)) { // else it may not have been looked at in full
                settle(file, fileBefore, nextCold);
                settle(mca, mcaBefore, Long.MAX_VALUE);
            }
        }
        troubles.remove(folder);
    }

    /**
     * Whether there is room to work on a region: it grows by the new form of its chunks, and is then copied. The server
     * must not run out of space for its own chunks because of that.
     */
    private boolean hasRoomFor(Path folder, @Nullable Stamp file, @Nullable Stamp mca) {
        long needed = SPARE_BYTES + 2 * ((file == null ? 0 : file.size()) + (mca == null ? 0 : mca.size()));
        long free = freeSpace.applyAsLong(folder);
        if (free >= needed) {
            return true;
        }
        Trouble trouble = troubles.computeIfAbsent(folder, f -> new Trouble());
        trouble.reason = "only " + (free >> 20) + " MiB are free on the disk";
        if (!trouble.saidDiskIsFull) {
            trouble.saidDiskIsFull = true;
            log.warning("Background recompression: only " + (free >> 20) + " MiB are free on the disk of " + folder
                    + "; it needs " + (needed >> 20) + " MiB to go on without taking space that the server may need");
        }
        return false;
    }

    private static long usableSpace(Path folder) {
        try {
            return Files.getFileStore(folder).getUsableSpace();
        } catch (IOException e) {
            return Long.MAX_VALUE; // unknown: a write that fails will tell
        }
    }

    /**
     * The regions of a folder, sorted, beginning behind {@code last}, which is the last one then. A folder that cannot
     * be listed is empty (the server itself will complain).
     */
    private List<RegionCoords> regions(Path folder, boolean dense, @Nullable RegionCoords last) {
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
        if (last == null) {
            return List.copyOf(regions);
        }
        List<RegionCoords> ordered = new ArrayList<>(regions.tailSet(last, false));
        ordered.addAll(regions.headSet(last, true));
        return ordered;
    }

    /** @return when the next chunk of the region becomes cold, in seconds since the epoch */
    private long region(Target target, StorageType type, Path file, RegionCoords region, boolean dense,
            boolean convert) throws IOException {
        // No fsync per chunk: until the file is flushed or compacted, which forces, the old record or the .mca is there.
        RegionBridge bridge = target.world.acquire(type, file.getParent(), region.x(), region.z(), false);
        List<String> problems = new ArrayList<>();
        long nextCold = Long.MAX_VALUE;
        Throwable failure = null;
        try {
            if (convert) {
                convert(target, type, bridge, problems);
            }
            if (dense) {
                nextCold = recompress(target, file, bridge, problems);
            }
        } catch (Throwable t) {
            failure = t;
            throw t;
        } finally {
            if (leaving(target)) {
                bridge.closeQuickly(); // the main thread waits
            }
            try {
                target.world.release(bridge); // may compact, and delete an .mca file that Strata has taken over
            } catch (IOException e) {
                WriteFailed notClosed = new WriteFailed(e);
                if (failure == null) {
                    throw notClosed;
                }
                failure.addSuppressed(notClosed);
            }
            if (!problems.isEmpty()) {
                log.warning("Background recompression: " + problems.size() + " chunks of " + file
                        + " are left as they are. The first: " + problems.getFirst());
            }
        }
        return nextCold;
    }

    /** @return when the next chunk of the region becomes cold, in seconds since the epoch */
    private long recompress(Target target, Path file, RegionBridge bridge, List<String> problems) throws IOException {
        Map<Integer, Long> inVain = triedInVain.computeIfAbsent(file, f -> new HashMap<>());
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
            long identity = (long) entry.timestamp() << 32 | entry.bodyLength();
            if (Objects.equals(inVain.get(index), identity)) {
                continue;
            }
            long coldAt = Integer.toUnsignedLong(entry.timestamp()) + coldAfter;
            if (coldAt > clock.getAsLong()) {
                nextCold = Math.min(nextCold, coldAt);
                continue;
            }
            if (!mayWork(target)) {
                return nextCold;
            }
            state = "recompressing " + bridge.file().getFileName();
            long start = System.nanoTime();
            RegionBridge.StoredRecord old = null;
            EncodedChunk denser = null;
            try {
                old = bridge.readStored(x, z);
                if (old != null) {
                    denser = ChunkCodec.denser(old.chunk(), target.world.dictionaries(), target.seed).orElse(null);
                    if (denser == null) {
                        inVain.put(index, identity);
                    }
                }
            } catch (IOException | RuntimeException e) {
                inVain.put(index, identity);
                if (old != null && e instanceof StrataFormatException undecodable) {
                    bridge.undecodable(x, z, old, undecodable);
                }
                problems.add("chunk (" + x + ", " + z + "): " + Quarantine.message(e));
            }
            if (old != null && denser != null) {
                try {
                    replaced |= bridge.replace(x, z, old, denser);
                } catch (IOException e) {
                    throw new WriteFailed(e);
                }
            }
            restAfter(start, target);
        }
        if ((replaced || nextCold == Long.MAX_VALUE) && !leaving(target)) {
            long start = System.nanoTime();
            try {
                bridge.compactColdRegion();
            } catch (StrataFormatException e) {
                problems.add("the file cannot be compacted: " + Quarantine.message(e)); // a chunk proved damaged
            } catch (IOException e) {
                throw new WriteFailed(e);
            }
            restAfter(start, target);
        }
        return nextCold;
    }

    /** Copies the chunks that only the {@code .mca} file has; the bridge deletes that file when it is closed. */
    private void convert(Target target, StorageType type, RegionBridge bridge, List<String> problems)
            throws WriteFailed {
        int[] unconverted = bridge.unconvertedIndexes();
        if (unconverted.length == 0) {
            return;
        }
        // That the header is damaged shows only in the data of the chunks. By then, chunks read before may have come
        // from the wrong place, as old versions. So all are read before one is stored.
        for (int index : bridge.mcaIndexes()) {
            if (!mayWork(target)) {
                return;
            }
            state = "checking " + bridge.file().getFileName();
            long start = System.nanoTime();
            if (bridge.mcaHeaderDamaged(index)) {
                return; // it is in the log; strata-cli convert can handle it
            }
            restAfter(start, target);
        }
        for (int index : unconverted) {
            if (!mayWork(target)) {
                return;
            }
            state = "converting " + bridge.file().getFileName();
            long start = System.nanoTime();
            int x = index % 32;
            int z = index / 32;
            RegionBridge.StoredChunk chunk = null;
            EncodedChunk encoded = null;
            try {
                chunk = bridge.readUnconverted(x, z);
                if (chunk != null) {
                    byte[] nbt = chunk.nbt();
                    encoded = target.world.encoder(type).encode(nbt, 0, nbt.length);
                }
            } catch (IOException | RuntimeException e) {
                problems.add("chunk (" + x + ", " + z + ") of the .mca file: " + Quarantine.message(e));
            }
            if (chunk != null && encoded != null) {
                try {
                    bridge.addConverted(x, z, encoded, chunk.timestamp());
                } catch (IOException e) {
                    throw new WriteFailed(e);
                }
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

    /** Whether nobody has written to the file since it was last looked at, and none of its chunks has become cold. */
    private boolean isSettled(Path file) {
        Settled before = settled.get(file);
        return before != null && clock.getAsLong() < before.nextCold && before.stamp.equals(stamp(file));
    }

    private void settle(Path file, @Nullable Stamp stamp, long nextCold) {
        if (stamp == null) {
            settled.remove(file);
        } else {
            settled.put(file, new Settled(stamp, nextCold));
        }
    }

    private static @Nullable Stamp stamp(Path file) {
        try {
            BasicFileAttributes attributes = Files.readAttributes(file, BasicFileAttributes.class);
            return new Stamp(attributes.size(), attributes.lastModifiedTime());
        } catch (IOException e) {
            return null;
        }
    }
}
