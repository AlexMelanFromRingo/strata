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
    /** Only Strata is read and written; {@code .mca} files are ignored (with a warning). */
    STRATA_ONLY
}
