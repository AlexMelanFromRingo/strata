package org.alex_melan.strata.plugin;

/**
 * What happens when stored chunk data cannot be decoded ({@code on-corrupt-chunk} in {@code config.yml}). Either way
 * the read fails with an {@link java.io.IOException} (never "no chunk"), and the undecodable record is quarantined
 * before anything overwrites or deletes it.
 */
public enum CorruptChunkPolicy {
    /** Log, count and keep running: Paper regenerates the chunk, the original goes to {@code strata/quarantine/}. */
    QUARANTINE,
    /** Like {@link #QUARANTINE}, and the server is stopped on the first undecodable read. */
    SHUTDOWN
}
