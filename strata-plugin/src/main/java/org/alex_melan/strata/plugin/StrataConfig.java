package org.alex_melan.strata.plugin;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.alex_melan.strata.format.codec.ChunkCodec;
import org.alex_melan.strata.format.container.ContainerOptions;
import org.bukkit.configuration.ConfigurationSection;
import org.jspecify.annotations.Nullable;

/**
 * The validated contents of {@code plugins/Strata/config.yml}. A missing key takes its default; a key with a value of
 * the wrong type or out of range is an error that names the key (Bukkit's own getters would silently turn it into 0 or
 * false).
 *
 * @param mode {@code mode}: off, lazy or strata-only (case-insensitive; {@code -} and {@code _} are the same)
 * @param zstdLevel {@code zstd-level}: 1..22
 * @param verifyWrites {@code verify-writes}: decode every chunk right after encoding it and compare (spec 6.4)
 * @param checkpointEvery {@code checkpoint-every}: records between automatic checkpoints of a region file, at least 1
 * @param compactionGarbageRatio {@code compaction.garbage-ratio}: share of dead bytes (0..1) that triggers compaction
 * @param compactionMinGarbageBytes {@code compaction.min-garbage-bytes}: dead bytes needed before compaction, at least 0
 * @param worlds {@code worlds}: names of the worlds Strata is installed into, without case; {@code "*"} means all
 * @param paperCompatibility {@code paper-compatibility}: strict, fingerprint or allow-untested
 * @param onCorruptChunk {@code on-corrupt-chunk}: quarantine or shutdown
 * @param recompression the {@code recompression} section
 */
public record StrataConfig(
        Mode mode,
        int zstdLevel,
        boolean verifyWrites,
        int checkpointEvery,
        double compactionGarbageRatio,
        long compactionMinGarbageBytes,
        List<String> worlds,
        Compatibility paperCompatibility,
        CorruptChunkPolicy onCorruptChunk,
        Recompression recompression) {

    /** The values used for missing keys; the shipped {@code config.yml} spells out the same values. */
    public static final StrataConfig DEFAULTS = new StrataConfig(Mode.LAZY, ChunkCodec.DEFAULT_LEVEL, true, 256,
            0.25, 262_144, List.of("*"), Compatibility.FINGERPRINT, CorruptChunkPolicy.QUARANTINE);

    /** A value in {@code config.yml} that Strata cannot use; the message names the key. */
    public static final class InvalidConfigException extends Exception {
        private static final long serialVersionUID = 1L;

        InvalidConfigException(String message) {
            super(message);
        }
    }

    public StrataConfig {
        Objects.requireNonNull(mode, "mode");
        Objects.requireNonNull(paperCompatibility, "paperCompatibility");
        Objects.requireNonNull(onCorruptChunk, "onCorruptChunk");
        Objects.requireNonNull(recompression, "recompression");
        worlds = List.copyOf(worlds);
    }

    /** With the default {@code recompression} section. */
    public StrataConfig(Mode mode, int zstdLevel, boolean verifyWrites, int checkpointEvery,
            double compactionGarbageRatio, long compactionMinGarbageBytes, List<String> worlds,
            Compatibility paperCompatibility, CorruptChunkPolicy onCorruptChunk) {
        this(mode, zstdLevel, verifyWrites, checkpointEvery, compactionGarbageRatio, compactionMinGarbageBytes, worlds,
                paperCompatibility, onCorruptChunk, Recompression.DEFAULTS);
    }

    /**
     * Reads the configuration.
     *
     * @throws InvalidConfigException naming the first key whose value cannot be used
     */
    public static StrataConfig from(ConfigurationSection c) throws InvalidConfigException {
        StrataConfig d = DEFAULTS;
        Mode mode = mode(c.get("mode"), d.mode());
        int level = (int) integer(c, "zstd-level", d.zstdLevel(), 1, 22);
        boolean verify = bool(c, "verify-writes", d.verifyWrites());
        int checkpointEvery = (int) integer(c, "checkpoint-every", d.checkpointEvery(), 1, Integer.MAX_VALUE);
        Object compaction = c.get("compaction");
        if (compaction != null && !(compaction instanceof ConfigurationSection)) {
            throw invalid("compaction", compaction, "a section with garbage-ratio and min-garbage-bytes");
        }
        double ratio = decimal(c, "compaction.garbage-ratio", d.compactionGarbageRatio(), 0, 1);
        long minGarbage = integer(c, "compaction.min-garbage-bytes", d.compactionMinGarbageBytes(), 0, Long.MAX_VALUE);
        if (ratio == 0 && minGarbage == 0) {
            throw new InvalidConfigException("'compaction.garbage-ratio' and 'compaction.min-garbage-bytes' are both 0,"
                    + " which would rewrite a region file after every write; set at least one of them above 0");
        }
        List<String> worlds = worlds(c.get("worlds"), d.worlds());
        Compatibility compatibility = named(c.get("paper-compatibility"), "paper-compatibility",
                Compatibility.class, d.paperCompatibility());
        CorruptChunkPolicy onCorrupt = named(c.get("on-corrupt-chunk"), "on-corrupt-chunk",
                CorruptChunkPolicy.class, d.onCorruptChunk());
        return new StrataConfig(mode, level, verify, checkpointEvery, ratio, minGarbage, worlds, compatibility,
                onCorrupt, recompression(c, d.recompression()));
    }

    private static Recompression recompression(ConfigurationSection c, Recompression d) throws InvalidConfigException {
        Object section = c.get("recompression");
        if (section != null && !(section instanceof ConfigurationSection)) {
            throw invalid("recompression", section, "a section with enabled, cold-after, cpu-percent, max-mspt and"
                    + " convert-mca");
        }
        return new Recompression(
                bool(c, "recompression.enabled", d.enabled()),
                duration(c, "recompression.cold-after", d.coldAfter()),
                (int) integer(c, "recompression.cpu-percent", d.cpuPercent(), 1, 100),
                decimal(c, "recompression.max-mspt", d.maxMspt(), 1, 1000),
                bool(c, "recompression.convert-mca", d.convertMca()));
    }

    /**
     * Whether Strata is installed into the world with this name. Names are compared as Bukkit compares them when it
     * turns the name of a world into its key: without case, a space being the same as {@code _}.
     */
    public boolean appliesTo(String worldName) {
        String name = comparable(worldName);
        return worlds.stream().anyMatch(w -> w.equals("*") || comparable(w).equals(name));
    }

    /** Whether Strata is installed into the world that goes by these names ({@link WorldNames}). */
    boolean appliesToAny(List<String> names) {
        return names.stream().anyMatch(this::appliesTo);
    }

    private static String comparable(String worldName) {
        return worldName.toLowerCase(Locale.ROOT).replace(' ', '_');
    }

    /** The keys {@link #from} reads, with those of its sections; {@code debug} is the command's. */
    private static final java.util.Set<String> KNOWN_KEYS = java.util.Set.of("mode", "zstd-level", "verify-writes",
            "checkpoint-every", "compaction", "compaction.garbage-ratio", "compaction.min-garbage-bytes", "worlds",
            "paper-compatibility", "on-corrupt-chunk", "recompression", "recompression.enabled",
            "recompression.cold-after", "recompression.cpu-percent", "recompression.max-mspt",
            "recompression.convert-mca", "debug");

    /**
     * The keys of {@code c} that Strata does not know (a typo would otherwise silently leave a setting at its default),
     * in file order, those of a section as {@code <section>.<key>}.
     */
    public static List<String> unknownKeys(ConfigurationSection c) {
        List<String> unknown = new ArrayList<>();
        for (String key : c.getKeys(true)) {
            if (!KNOWN_KEYS.contains(key)) {
                unknown.add(key);
            }
        }
        return unknown;
    }

    /** Container tuning for a region file; {@code sync} comes from Paper's {@code sync-chunk-writes}. */
    public ContainerOptions containerOptions(boolean sync) {
        return new ContainerOptions(sync, checkpointEvery, compactionGarbageRatio, compactionMinGarbageBytes);
    }

    // --- parsing ---------------------------------------------------------------------------------------------------

    private static Mode mode(@Nullable Object value, Mode fallback) throws InvalidConfigException {
        if (value == null) {
            return fallback;
        }
        if (Boolean.FALSE.equals(value)) {
            return Mode.OFF; // YAML 1.1 reads a bare "off" (any case) as false
        }
        return named(value, "mode", Mode.class, fallback);
    }

    private static <E extends Enum<E>> E named(@Nullable Object value, String key, Class<E> type, E fallback)
            throws InvalidConfigException {
        if (value == null) {
            return fallback;
        }
        List<String> names = new ArrayList<>();
        for (E constant : type.getEnumConstants()) {
            names.add(constant.name().toLowerCase(Locale.ROOT).replace('_', '-'));
        }
        if (value instanceof String text) {
            String normalized = text.trim().toUpperCase(Locale.ROOT).replace('-', '_');
            for (E constant : type.getEnumConstants()) {
                if (constant.name().equals(normalized)) {
                    return constant;
                }
            }
        }
        throw invalid(key, value, "one of " + String.join(", ", names));
    }

    private static boolean bool(ConfigurationSection c, String key, boolean fallback) throws InvalidConfigException {
        Object value = c.get(key);
        if (value == null) {
            return fallback;
        }
        if (value instanceof Boolean b) {
            return b;
        }
        throw invalid(key, value, "true or false");
    }

    private static long integer(ConfigurationSection c, String key, long fallback, long min, long max)
            throws InvalidConfigException {
        Object value = c.get(key);
        if (value == null) {
            return fallback;
        }
        String range = max == Long.MAX_VALUE || max == Integer.MAX_VALUE ? "a whole number of at least " + min
                : "a whole number from " + min + " to " + max;
        if (!(value instanceof Integer || value instanceof Long || value instanceof Short || value instanceof Byte)) {
            throw invalid(key, value, range);
        }
        long n = ((Number) value).longValue();
        if (n < min || n > max) {
            throw invalid(key, value, range);
        }
        return n;
    }

    private static double decimal(ConfigurationSection c, String key, double fallback, double min, double max)
            throws InvalidConfigException {
        Object value = c.get(key);
        if (value == null) {
            return fallback;
        }
        if (!(value instanceof Number number)) {
            throw invalid(key, value, "a number from " + min + " to " + max);
        }
        double n = number.doubleValue();
        if (!(n >= min && n <= max)) {
            throw invalid(key, value, "a number from " + min + " to " + max);
        }
        return n;
    }

    private static final Pattern DURATION = Pattern.compile("(\\d{1,6}) ?([smhd])");

    /** A whole number with a unit: {@code 90s}, {@code 30m}, {@code 12h}, {@code 7d}. */
    private static Duration duration(ConfigurationSection c, String key, Duration fallback)
            throws InvalidConfigException {
        Object value = c.get(key);
        if (value == null) {
            return fallback;
        }
        Matcher m = DURATION.matcher(value.toString().trim().toLowerCase(Locale.ROOT));
        if (!m.matches()) {
            throw invalid(key, value, "a time such as 12h or 7d (s, m, h or d)");
        }
        long n = Long.parseLong(m.group(1));
        return switch (m.group(2)) {
            case "s" -> Duration.ofSeconds(n);
            case "m" -> Duration.ofMinutes(n);
            case "h" -> Duration.ofHours(n);
            default -> Duration.ofDays(n);
        };
    }

    private static List<String> worlds(@Nullable Object value, List<String> fallback) throws InvalidConfigException {
        if (value == null) {
            return fallback;
        }
        if (value instanceof String name) {
            return List.of(name);
        }
        if (value instanceof List<?> list) {
            List<String> names = new ArrayList<>();
            for (Object item : list) {
                if (!(item instanceof String name)) {
                    throw invalid("worlds", value, "a list of world names, or \"*\" for all worlds");
                }
                names.add(name);
            }
            return names;
        }
        throw invalid("worlds", value, "a list of world names, or \"*\" for all worlds");
    }

    private static InvalidConfigException invalid(String key, Object value, String expected) {
        return new InvalidConfigException("'" + key + "' must be " + expected + ", but is " + value);
    }
}
