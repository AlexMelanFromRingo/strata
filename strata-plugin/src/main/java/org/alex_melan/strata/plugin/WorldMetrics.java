package org.alex_melan.strata.plugin;

import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.LongAdder;

/**
 * Counters of one world for {@code /strata status} (spec 6.10). Thread-safe: updated from Paper's I/O threads, its
 * compression pool and the main thread.
 */
public final class WorldMetrics {

    private final LongAdder read = new LongAdder();
    private final LongAdder written = new LongAdder();
    private final LongAdder generated = new LongAdder();
    private final LongAdder bytesRaw = new LongAdder();
    private final LongAdder bytesEncoded = new LongAdder();
    private final LongAdder errors = new LongAdder();
    private final LongAdder quarantined = new LongAdder();
    private final LongAdder recompressed = new LongAdder();
    private final LongAdder recompressedFrom = new LongAdder();
    private final LongAdder recompressedTo = new LongAdder();
    private final LongAdder imported = new LongAdder();
    private final Histogram encode = new Histogram();
    private final Histogram decode = new Histogram();

    /** A chunk's data was handed to Paper (decoded from Strata, or read from an {@code .mca} in lazy mode). */
    public void recordRead() {
        read.increment();
    }

    /** A chunk was stored: its NBT size and its encoded size. */
    public void recordWrite(long rawBytes, long encodedBytes) {
        written.increment();
        bytesRaw.add(rawBytes);
        bytesEncoded.add(encodedBytes);
    }

    /** Paper generated a new chunk ({@code ChunkLoadEvent#isNewChunk}). */
    public void recordGenerated() {
        generated.increment();
    }

    /** A read, write or encode failed. */
    public void recordError() {
        errors.increment();
    }

    /** Undecodable data was preserved before it was overwritten or deleted. */
    public void recordQuarantined() {
        quarantined.increment();
    }

    /** A chunk was stored anew with the dense codec: its encoded size before and after. */
    public void recordRecompressed(long before, long after) {
        recompressed.increment();
        recompressedFrom.add(before);
        recompressedTo.add(after);
    }

    /** A chunk was copied from an {@code .mca} file in the background. */
    public void recordImported() {
        imported.increment();
    }

    public void recordEncode(long nanos) {
        encode.record(nanos);
    }

    public void recordDecode(long nanos) {
        decode.record(nanos);
    }

    public Snapshot snapshot() {
        return new Snapshot(read.sum(), written.sum(), generated.sum(), bytesRaw.sum(), bytesEncoded.sum(),
                errors.sum(), quarantined.sum(), recompressed.sum(), recompressedFrom.sum(), recompressedTo.sum(),
                imported.sum(), encode.count(), encode.percentile(0.50), encode.percentile(0.99),
                decode.count(), decode.percentile(0.50), decode.percentile(0.99));
    }

    /**
     * The counters at one moment. Percentiles are upper bounds of a histogram bucket (at most 25 % above the true
     * value); 0 when nothing was measured.
     */
    public record Snapshot(
            long read,
            long written,
            long generated,
            long bytesRaw,
            long bytesEncoded,
            long errors,
            long quarantined,
            long recompressed,
            long recompressedFrom,
            long recompressedTo,
            long imported,
            long encodes,
            long encodeP50Nanos,
            long encodeP99Nanos,
            long decodes,
            long decodeP50Nanos,
            long decodeP99Nanos) {}

    /**
     * A fixed log-linear histogram of non-negative longs: values below 4 have a bucket each; above, every power of two
     * is split into four equal buckets, so a bucket's upper bound is at most 25 % above any value in it.
     */
    static final class Histogram {
        private static final int BUCKETS = 63 * 4;
        private final AtomicLongArray counts = new AtomicLongArray(BUCKETS);

        void record(long value) {
            counts.incrementAndGet(bucket(value));
        }

        long count() {
            long n = 0;
            for (int i = 0; i < BUCKETS; i++) {
                n += counts.get(i);
            }
            return n;
        }

        /** The upper bound of the bucket holding the value at rank {@code ceil(p * count)}; 0 if empty. */
        long percentile(double p) {
            long[] snapshot = new long[BUCKETS];
            long total = 0;
            for (int i = 0; i < BUCKETS; i++) {
                snapshot[i] = counts.get(i);
                total += snapshot[i];
            }
            if (total == 0) {
                return 0;
            }
            long rank = Math.max(1, (long) Math.ceil(p * total));
            long seen = 0;
            for (int i = 0; i < BUCKETS; i++) {
                seen += snapshot[i];
                if (seen >= rank) {
                    return upperBound(i);
                }
            }
            return upperBound(BUCKETS - 1);
        }

        /** Values {@code 0..3} map to themselves; larger values to {@code 4 * log2(v) + next two bits}. */
        static int bucket(long value) {
            if (value < 4) {
                return (int) Math.max(0, value);
            }
            int log = 63 - Long.numberOfLeadingZeros(value);
            int sub = (int) ((value >>> (log - 2)) & 3);
            return log * 4 + sub;
        }

        /** The exclusive upper bound of a bucket's values (saturating at {@link Long#MAX_VALUE}). */
        static long upperBound(int bucket) {
            if (bucket < 8) {
                return Math.min(bucket + 1, 4); // buckets 4..7 are never used
            }
            int log = bucket / 4;
            long base = 1L << (log - 2);
            long factor = 5 + bucket % 4;
            return factor > Long.MAX_VALUE / base ? Long.MAX_VALUE : factor * base;
        }
    }
}
