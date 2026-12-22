package org.alex_melan.strata.plugin;

import java.time.Duration;
import java.util.Objects;

/**
 * The {@code recompression} section of {@code config.yml}: what Strata may do in the background.
 *
 * @param enabled {@code enabled}: whether cold chunks get the dense codec in the background
 * @param coldAfter {@code cold-after}: how long ago a chunk must have been written last
 * @param cpuPercent {@code cpu-percent}: the share of one processor core the work may take, 1..100
 * @param maxMspt {@code max-mspt}: the work pauses while the server's average tick takes longer, in milliseconds
 * @param convertMca {@code convert-mca}: whether chunks that are still in {@code .mca} files are moved to Strata, too,
 *     without waiting for the server to write them
 */
public record Recompression(boolean enabled, Duration coldAfter, int cpuPercent, double maxMspt, boolean convertMca) {

    public static final Recompression DEFAULTS = new Recompression(true, Duration.ofDays(7), 25, 40, false);

    public Recompression {
        Objects.requireNonNull(coldAfter, "coldAfter");
    }

    /** Whether there is anything to do in the background. */
    public boolean active() {
        return enabled || convertMca;
    }
}
