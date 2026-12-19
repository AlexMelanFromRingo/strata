package org.alex_melan.strata.plugin;

import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;

/**
 * Decides whether Strata may run on the Paper build that is starting, and with which adapter (spec 6.2,
 * "Совместимость с версией"; controller ruling R5).
 *
 * <p>Order of the rules, first match wins:
 *
 * <ol>
 *   <li>no adapter for the Minecraft version: refused, whatever the settings;
 *   <li>a tested build (version and build number in {@link #TESTED_BUILDS}): allowed;
 *   <li>{@code paper-compatibility: allow-untested} or {@code -Dstrata.allowUntestedPaper=true}: allowed, with a
 *       warning;
 *   <li>{@code paper-compatibility: fingerprint} and the running server's fingerprint equals the tested build's:
 *       allowed, with a warning ("fingerprint match");
 *   <li>otherwise refused; the reason names the build and how to override.
 * </ol>
 *
 * <p>The running server's fingerprint is computed (it reads the whole server jar) only when rule 4 needs it.
 */
public final class PaperVersionGate {

    /** Adapter class per Minecraft version. */
    static final Map<String, String> ADAPTERS = Map.of(
            "26.1.2", "org.alex_melan.strata.paper.v26_1_2.Adapter",
            "26.3", "org.alex_melan.strata.paper.v26_3.Adapter");

    /** Paper builds Strata was tested on, per Minecraft version. */
    static final Map<String, Set<Integer>> TESTED_BUILDS = Map.of(
            "26.1.2", Set.of(74),
            "26.3", Set.of(277));

    private static final String TESTED = "Tested Paper build: ";
    private static final String OVERRIDE_HOW = "set 'paper-compatibility: allow-untested' in plugins/Strata/config.yml"
            + " or start the server with -Dstrata.allowUntestedPaper=true, at your own risk";

    private PaperVersionGate() {}

    /**
     * The outcome.
     *
     * @param allowed whether Strata may run
     * @param adapterClass the adapter to load when allowed; null when refused
     * @param reason one line for the server log, in English
     */
    public record Decision(boolean allowed, @Nullable String adapterClass, String reason) {

        /** Allowed, but not on a tested build: the reason should be logged as a warning. */
        public boolean warning() {
            return allowed && !reason.startsWith(TESTED);
        }
    }

    /**
     * Applies the rules in the class description.
     *
     * @param mcVersion the Minecraft version id, e.g. {@code 26.3}
     * @param build Paper's build number; empty for a development build
     * @param mode {@code paper-compatibility} from {@code config.yml}
     * @param jvmOverride whether {@code -Dstrata.allowUntestedPaper=true} is set
     * @param runningFingerprint the fingerprint of the running server jar ({@link PaperFingerprint#compute}); empty if
     *     it cannot be computed. Called at most once, and only when needed. An exception it throws counts as empty.
     * @param testedFingerprints the fingerprint of the tested build per Minecraft version
     *     ({@link PaperFingerprint#loadTested})
     */
    public static Decision decide(String mcVersion, OptionalInt build, Compatibility mode, boolean jvmOverride,
            Supplier<Optional<String>> runningFingerprint, Map<String, String> testedFingerprints) {
        String adapter = ADAPTERS.get(mcVersion);
        if (adapter == null) {
            return new Decision(false, null, "Minecraft " + mcVersion + " is not supported by this version of Strata"
                    + " (supported: " + String.join(", ", new TreeSet<>(ADAPTERS.keySet())) + "); update Strata");
        }
        Set<Integer> tested = TESTED_BUILDS.getOrDefault(mcVersion, Set.of());
        String paper = "Paper " + mcVersion + " " + describe(build);
        String testedList = "tested: " + mcVersion + " build " + joinBuilds(tested);
        if (build.isPresent() && tested.contains(build.getAsInt())) {
            return new Decision(true, adapter, TESTED + paper);
        }
        if (mode == Compatibility.ALLOW_UNTESTED || jvmOverride) {
            String by = jvmOverride ? "-Dstrata.allowUntestedPaper=true" : "'paper-compatibility: allow-untested'";
            return new Decision(true, adapter, "UNTESTED Paper build: " + paper + " is not a tested build ("
                    + testedList + "); Strata runs anyway because of " + by + ". Its region I/O was not checked;"
                    + " back up your worlds and report problems");
        }
        if (mode == Compatibility.STRICT) {
            return new Decision(false, null, paper + " is not a tested build (" + testedList + ") and"
                    + " 'paper-compatibility' is strict. Update Strata, or " + OVERRIDE_HOW);
        }
        String expected = testedFingerprints.get(mcVersion);
        Optional<String> running;
        String failure = null;
        try {
            running = runningFingerprint.get();
        } catch (RuntimeException e) {
            running = Optional.empty();
            failure = e.getMessage();
        }
        if (running.isEmpty()) {
            return new Decision(false, null, paper + " is not a tested build (" + testedList + ") and the"
                    + " fingerprint of the running server could not be computed"
                    + (failure != null ? " (" + failure + ")" : " (server jar not found)")
                    + ". Update Strata, or " + OVERRIDE_HOW);
        }
        if (expected != null && expected.equalsIgnoreCase(running.get().trim())) {
            return new Decision(true, adapter, paper + " is not a tested build (" + testedList + "), but its"
                    + " region I/O code is identical to the tested build (fingerprint match); Strata runs."
                    + " Report problems with this build");
        }
        return new Decision(false, null, paper + " is not a tested build (" + testedList + ") and its region I/O"
                + " code differs from the tested build (fingerprint " + shortHex(running.get()) + " instead of "
                + (expected == null ? "none known" : shortHex(expected)) + "). Update Strata, or " + OVERRIDE_HOW);
    }

    private static String describe(OptionalInt build) {
        return build.isPresent() ? "build " + build.getAsInt() : "development build (no build number)";
    }

    private static String joinBuilds(Set<Integer> builds) {
        return builds.isEmpty() ? "none" : String.join(", ", new TreeSet<>(builds).stream().map(String::valueOf)
                .toList());
    }

    private static String shortHex(String hex) {
        String h = hex.trim().toLowerCase(Locale.ROOT);
        return h.length() > 16 ? h.substring(0, 16) + "..." : h;
    }
}
