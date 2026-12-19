package org.alex_melan.strata.plugin;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class WorldMetricsTest {

    @Test
    void countersAddUp() {
        WorldMetrics m = new WorldMetrics();
        m.recordRead();
        m.recordRead();
        m.recordWrite(1000, 300);
        m.recordWrite(500, 100);
        m.recordGenerated();
        m.recordError();
        m.recordQuarantined();

        WorldMetrics.Snapshot s = m.snapshot();
        assertThat(s.read()).isEqualTo(2);
        assertThat(s.written()).isEqualTo(2);
        assertThat(s.bytesRaw()).isEqualTo(1500);
        assertThat(s.bytesEncoded()).isEqualTo(400);
        assertThat(s.generated()).isEqualTo(1);
        assertThat(s.errors()).isEqualTo(1);
        assertThat(s.quarantined()).isEqualTo(1);
        assertThat(s.encodes()).isZero();
        assertThat(s.encodeP50Nanos()).isZero();
    }

    @Test
    void percentilesAreWithinABucketOfTheTruth() {
        WorldMetrics m = new WorldMetrics();
        for (int i = 1; i <= 1000; i++) {
            m.recordEncode(TimeUnit.MICROSECONDS.toNanos(i)); // 1 us .. 1000 us, uniform
            m.recordDecode(TimeUnit.MICROSECONDS.toNanos(100));
        }

        WorldMetrics.Snapshot s = m.snapshot();
        assertThat(s.encodes()).isEqualTo(1000);
        // Buckets are a quarter of a power of two wide, so a percentile is reported at most 25 % above the truth.
        assertThat(s.encodeP50Nanos()).isBetween(500_000L, 625_000L);
        assertThat(s.encodeP99Nanos()).isBetween(990_000L, 1_237_500L);
        assertThat(s.decodeP50Nanos()).isBetween(100_000L, 125_000L);
        assertThat(s.decodeP99Nanos()).isBetween(100_000L, 125_000L);
    }

    @Test
    void histogramBucketsCoverEveryValue() {
        for (long v : List.of(0L, 1L, 3L, 4L, 5L, 7L, 8L, 1000L, 123_456_789L, Long.MAX_VALUE)) {
            int bucket = WorldMetrics.Histogram.bucket(v);
            assertThat(WorldMetrics.Histogram.upperBound(bucket)).as("value " + v).isGreaterThanOrEqualTo(v);
            if (bucket > 0) {
                assertThat(WorldMetrics.Histogram.upperBound(bucket - 1)).as("value " + v).isLessThanOrEqualTo(v);
            }
        }
    }
}
