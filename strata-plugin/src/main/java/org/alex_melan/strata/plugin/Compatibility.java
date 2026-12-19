package org.alex_melan.strata.plugin;

/**
 * Which Paper builds Strata agrees to run on ({@code paper-compatibility} in {@code config.yml}); see
 * {@link PaperVersionGate}.
 */
public enum Compatibility {
    /** Only the tested builds. */
    STRICT,
    /** A tested build, or another build of the same Minecraft version whose region I/O fingerprint matches. */
    FINGERPRINT,
    /** Any build of a supported Minecraft version, with a loud warning. */
    ALLOW_UNTESTED
}
