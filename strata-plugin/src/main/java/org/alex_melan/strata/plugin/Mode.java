package org.alex_melan.strata.plugin;

/** How Strata stores the worlds it is installed into ({@code mode} in {@code config.yml}). */
public enum Mode {
    /** Strata does nothing; worlds are stored as vanilla {@code .mca} files. Refused while worlds hold Strata data. */
    OFF,
    /**
     * Every write goes to Strata; a chunk that Strata has no record of is read from the world's {@code .mca} file, which
     * is deleted once Strata holds every chunk it had (spec 6.8, online lazy conversion).
     */
    LAZY,
    /**
     * Only Strata is written; for worlds converted with strata-cli. A region whose {@code .mca} still exists is served
     * like {@link #LAZY} (with a warning per region, ruling R26): ignoring it would regenerate terrain over its chunks.
     */
    STRATA_ONLY
}
