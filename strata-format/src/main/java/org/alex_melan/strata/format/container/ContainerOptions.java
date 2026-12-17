package org.alex_melan.strata.format.container;

/**
 * Tuning of a {@link RegionContainer}.
 *
 * @param sync whether every appended record is forced to disk ({@code FileChannel.force(false)}) before
 *     {@code write}/{@code delete} returns; without it, data reaches the disk on {@code flush()}, on {@code close()}
 *     or whenever the OS writes it back
 * @param checkpointEvery number of appended records between automatic checkpoints, at least 1 (not used yet: this
 *     version writes no checkpoints)
 * @param compactGarbageRatio share of the file, in 0..1, that superseded records must reach before compaction is due
 *     (not used yet: this version does not compact)
 * @param compactMinGarbageBytes minimum superseded bytes before compaction is due, never negative (not used yet)
 */
public record ContainerOptions(
        boolean sync, int checkpointEvery, double compactGarbageRatio, long compactMinGarbageBytes) {

    public static final ContainerOptions DEFAULT = new ContainerOptions(true, 256, 0.25, 262_144);

    public ContainerOptions {
        if (checkpointEvery < 1) {
            throw new IllegalArgumentException("checkpointEvery must be at least 1: " + checkpointEvery);
        }
        if (!(compactGarbageRatio >= 0 && compactGarbageRatio <= 1)) {
            throw new IllegalArgumentException("compactGarbageRatio must be in 0..1: " + compactGarbageRatio);
        }
        if (compactMinGarbageBytes < 0) {
            throw new IllegalArgumentException("compactMinGarbageBytes must not be negative: " + compactMinGarbageBytes);
        }
    }
}
