package org.alex_melan.strata.plugin;

import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import org.bukkit.Chunk;
import org.jspecify.annotations.Nullable;

/**
 * The work of {@code /strata debug pregen <world> <radiusChunks> [rewrite]}, a developer tool (live tests,
 * measurements) that is only available with {@code debug: true} in {@code config.yml}: every chunk of the square of
 * side {@code 2 * radius + 1} around chunk (0, 0) is loaded through Paper's asynchronous chunk API (generated where it
 * does not exist yet), row by row, with at most {@link #IN_FLIGHT} loads outstanding. Loaded chunks only hold Paper's
 * temporary ticket, so the server unloads (and saves) them by itself as the run goes on.
 *
 * <p>With {@code rewrite}, every loaded chunk gets a key in its persistent data container: Paper then counts it as
 * changed and writes it back when it unloads it or saves the world, also when it was only read from disk.
 *
 * <p>With {@code rate <n>}, at most {@code n} loads are started per tick (and still at most {@link #IN_FLIGHT}
 * outstanding). Without it the run goes as fast as the server generates, so a faster storage finishes in fewer ticks
 * and packs more chunks into each; a rate below what the server sustains gives every run the same work per tick, which
 * is what comparing tick times needs (task 14, ruling R19).
 *
 * <p>{@link #tick} runs on the main thread once per tick until it returns true. Paper completes the futures of
 * {@code World.getChunkAtAsync} on the main thread too (its documented contract), which is where {@code rewrite} may
 * touch the chunk; the counters are atomic all the same.
 */
final class DebugPregen {

    /** Loads outstanding at most. */
    static final int IN_FLIGHT = 64;
    private static final long PROGRESS_NANOS = 10_000_000_000L;

    /** Paper's asynchronous load of one chunk ({@code World.getChunkAtAsync(x, z)}). */
    @FunctionalInterface
    interface Loader {
        CompletableFuture<Chunk> load(int chunkX, int chunkZ);
    }

    private final String world;
    private final int radius;
    private final int perTick;
    private final int side;
    private final long total;
    private final Loader loader;
    private final @Nullable Consumer<Chunk> rewrite;
    private final Consumer<String> report;
    private final LongSupplier nanoTime;

    private long next;
    private final AtomicLong inFlight = new AtomicLong();
    private final AtomicLong loaded = new AtomicLong();
    private final AtomicLong failed = new AtomicLong();
    private final AtomicReference<@Nullable String> firstFailure = new AtomicReference<>();
    private final long started;
    private long lastProgress;

    /**
     * Without a rate: as many loads per tick as {@link #IN_FLIGHT} allows.
     *
     * @param rewrite marks a loaded chunk as changed; null to only load
     * @param report receives progress lines
     */
    DebugPregen(String world, int radius, Loader loader, @Nullable Consumer<Chunk> rewrite, Consumer<String> report,
            LongSupplier nanoTime) {
        this(world, radius, 0, loader, rewrite, report, nanoTime);
    }

    /**
     * @param perTick loads started per tick at most; 0 for no limit
     * @param rewrite marks a loaded chunk as changed; null to only load
     * @param report receives progress lines
     */
    DebugPregen(String world, int radius, int perTick, Loader loader, @Nullable Consumer<Chunk> rewrite,
            Consumer<String> report, LongSupplier nanoTime) {
        if (radius < 0 || radius > 1000) {
            throw new IllegalArgumentException("radius must be 0..1000: " + radius);
        }
        if (perTick < 0) {
            throw new IllegalArgumentException("perTick must not be negative: " + perTick);
        }
        this.world = Objects.requireNonNull(world, "world");
        this.radius = radius;
        this.perTick = perTick;
        this.side = 2 * radius + 1;
        this.total = (long) side * side;
        this.loader = Objects.requireNonNull(loader, "loader");
        this.rewrite = rewrite;
        this.report = Objects.requireNonNull(report, "report");
        this.nanoTime = Objects.requireNonNull(nanoTime, "nanoTime");
        this.started = nanoTime.getAsLong();
        this.lastProgress = started;
    }

    /** Chunks in the square. */
    long total() {
        return total;
    }

    /** Chunks whose load failed so far. */
    long failed() {
        return failed.get();
    }

    /**
     * Starts loads until {@link #IN_FLIGHT} are outstanding (and, with a rate, until this tick's share is started);
     * true once every chunk has completed.
     */
    boolean tick() {
        int thisTick = 0;
        while (inFlight.get() < IN_FLIGHT && next < total && (perTick == 0 || thisTick < perTick)) {
            thisTick++;
            int x = (int) (next % side) - radius;
            int z = (int) (next / side) - radius;
            next++;
            inFlight.incrementAndGet();
            CompletableFuture<Chunk> future;
            try {
                future = loader.load(x, z);
            } catch (RuntimeException e) {
                future = CompletableFuture.failedFuture(e);
            }
            future.whenComplete((chunk, error) -> completed(x, z, chunk, error));
        }
        long now = nanoTime.getAsLong();
        long done = loaded.get() + failed.get();
        if (done < total && now - lastProgress >= PROGRESS_NANOS) {
            lastProgress = now;
            report.accept("debug pregen " + world + ": " + done + "/" + total + " chunks");
        }
        return done == total;
    }

    private void completed(int x, int z, @Nullable Chunk chunk, @Nullable Throwable error) {
        try {
            if (error != null || chunk == null) {
                failed.incrementAndGet();
                firstFailure.compareAndSet(null, "chunk (" + x + ", " + z + "): "
                        + (error != null ? Quarantine.message(error) : "not loaded"));
            } else {
                if (rewrite != null) {
                    rewrite.accept(chunk);
                }
                loaded.incrementAndGet();
            }
        } catch (RuntimeException e) {
            failed.incrementAndGet();
            firstFailure.compareAndSet(null, "chunk (" + x + ", " + z + "): " + Quarantine.message(e));
        } finally {
            inFlight.decrementAndGet();
        }
    }

    /**
     * The line printed in the tick that completes the last load, before the square is unloaded:
     * {@code debug pregen <world> window: <start> <now>}, both {@code System.nanoTime()} (the clock given to the
     * constructor), from when the run was created to now. A tick that ended strictly between the two belongs to the
     * run; the tick that prints this line ends after it, so the unload that follows (one long tick) is never counted
     * (task 14, fix round 1).
     */
    String windowLine() {
        return "debug pregen " + world + " window: " + started + " " + nanoTime.getAsLong();
    }

    /** The line that ends the run; the live tests wait for it ({@code debug pregen <world> done: ...}). */
    String summary(long unloaded) {
        double seconds = (nanoTime.getAsLong() - started) / 1e9;
        String failure = firstFailure.get();
        return String.format(Locale.ROOT, "debug pregen %s done: %d chunks (radius %d) in %.1f s, %d failed, %d"
                + " unloaded%s", world, total, radius, seconds, failed.get(), unloaded,
                failure == null ? "" : "; first failure: " + failure);
    }

    /** The chunk coordinates of the square, for unloading: {@code {minX, minZ, maxX, maxZ}}. */
    int[] bounds() {
        return new int[] {-radius, -radius, radius, radius};
    }
}
