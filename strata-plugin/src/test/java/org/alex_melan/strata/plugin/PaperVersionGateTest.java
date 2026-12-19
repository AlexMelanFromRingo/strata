package org.alex_melan.strata.plugin;

import static org.alex_melan.strata.plugin.Compatibility.ALLOW_UNTESTED;
import static org.alex_melan.strata.plugin.Compatibility.FINGERPRINT;
import static org.alex_melan.strata.plugin.Compatibility.STRICT;
import static org.alex_melan.strata.plugin.PaperVersionGate.decide;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.alex_melan.strata.plugin.PaperVersionGate.Decision;
import org.junit.jupiter.api.Test;

class PaperVersionGateTest {

    private static final String AA = "aa".repeat(32);
    private static final String BB = "bb".repeat(32);
    private static final Map<String, String> TESTED = Map.of("26.1.2", AA, "26.3", BB);

    private static Supplier<Optional<String>> fp(String value) {
        return () -> Optional.of(value);
    }

    @Test
    void testedBuildsPickTheirAdapter() {
        Decision d126 = decide("26.1.2", OptionalInt.of(74), FINGERPRINT, false, fp("zz"), TESTED);
        Decision d263 = decide("26.3", OptionalInt.of(277), FINGERPRINT, false, fp("zz"), TESTED);

        assertThat(d126.allowed()).isTrue();
        assertThat(d126.adapterClass()).isEqualTo("org.alex_melan.strata.paper.v26_1_2.Adapter");
        assertThat(d126.warning()).isFalse();
        assertThat(d263.adapterClass()).isEqualTo("org.alex_melan.strata.paper.v26_3.Adapter");
    }

    @Test
    void strictAllowsTestedBuilds() {
        assertThat(decide("26.3", OptionalInt.of(277), STRICT, false, fp("zz"), TESTED).allowed()).isTrue();
    }

    @Test
    void fingerprintMatchAllowsAnotherBuildOfTheSameVersion() {
        Decision d = decide("26.3", OptionalInt.of(278), FINGERPRINT, false, fp(BB), TESTED);

        assertThat(d.allowed()).isTrue();
        assertThat(d.adapterClass()).isEqualTo("org.alex_melan.strata.paper.v26_3.Adapter");
        assertThat(d.reason()).contains("fingerprint match");
        assertThat(d.warning()).isTrue();
    }

    @Test
    void fingerprintMismatchIsRefusedWithHowToOverride() {
        Decision d = decide("26.3", OptionalInt.of(278), FINGERPRINT, false, fp("cc"), TESTED);

        assertThat(d.allowed()).isFalse();
        assertThat(d.adapterClass()).isNull();
        assertThat(d.reason()).contains("278").contains("paper-compatibility: allow-untested")
                .contains("-Dstrata.allowUntestedPaper=true");
    }

    @Test
    void fingerprintIsCaseInsensitiveHex() {
        assertThat(decide("26.3", OptionalInt.of(278), FINGERPRINT, false, fp(BB.toUpperCase()), TESTED).allowed())
                .isTrue();
    }

    @Test
    void strictIgnoresTheFingerprint() {
        Decision d = decide("26.3", OptionalInt.of(278), STRICT, false, fp(BB), TESTED);

        assertThat(d.allowed()).isFalse();
        assertThat(d.reason()).contains("278").contains("strict");
    }

    @Test
    void allowUntestedOverrides() {
        Decision d = decide("26.3", OptionalInt.of(278), ALLOW_UNTESTED, false, fp("cc"), TESTED);

        assertThat(d.allowed()).isTrue();
        assertThat(d.adapterClass()).isEqualTo("org.alex_melan.strata.paper.v26_3.Adapter");
        assertThat(d.warning()).isTrue();
        assertThat(d.reason()).contains("UNTESTED").contains("278");
    }

    @Test
    void jvmFlagOverrides() {
        Decision d = decide("26.3", OptionalInt.of(278), FINGERPRINT, true, fp("cc"), TESTED);

        assertThat(d.allowed()).isTrue();
        assertThat(d.reason()).contains("-Dstrata.allowUntestedPaper=true");
        assertThat(decide("26.3", OptionalInt.of(278), STRICT, true, fp("cc"), TESTED).allowed()).isTrue();
    }

    @Test
    void noAdapterMeansNoEvenWithOverrides() {
        Decision d = decide("26.4.1", OptionalInt.of(72), ALLOW_UNTESTED, true, fp("x"), TESTED);

        assertThat(d.allowed()).isFalse();
        assertThat(d.adapterClass()).isNull();
        assertThat(d.reason()).contains("26.4.1").contains("26.1.2").contains("26.3");
    }

    @Test
    void developmentBuildWithoutNumberNeedsAFingerprintMatch() {
        assertThat(decide("26.1.2", OptionalInt.empty(), FINGERPRINT, false, fp(AA), TESTED).allowed()).isTrue();
        assertThat(decide("26.1.2", OptionalInt.empty(), FINGERPRINT, false, fp(BB), TESTED).allowed()).isFalse();
        assertThat(decide("26.1.2", OptionalInt.empty(), STRICT, false, fp(AA), TESTED).allowed()).isFalse();
    }

    @Test
    void unlocatableServerJarIsRefused() {
        Decision d = decide("26.3", OptionalInt.of(278), FINGERPRINT, false, Optional::empty, TESTED);

        assertThat(d.allowed()).isFalse();
        assertThat(d.reason()).contains("278").contains("fingerprint").contains("allow-untested");
    }

    @Test
    void failingFingerprintIsRefusedNotThrown() {
        Decision d = decide("26.3", OptionalInt.of(278), FINGERPRINT, false, () -> {
            throw new IllegalStateException("jar unreadable");
        }, TESTED);

        assertThat(d.allowed()).isFalse();
        assertThat(d.reason()).contains("jar unreadable");
    }

    @Test
    void missingTestedFingerprintIsRefused() {
        assertThat(decide("26.3", OptionalInt.of(278), FINGERPRINT, false, fp(BB), Map.of()).allowed()).isFalse();
    }

    @Test
    void fingerprintIsOnlyComputedWhenNeeded() {
        AtomicInteger calls = new AtomicInteger();
        Supplier<Optional<String>> counting = () -> {
            calls.incrementAndGet();
            return Optional.of(BB);
        };

        decide("26.3", OptionalInt.of(277), FINGERPRINT, false, counting, TESTED); // tested build
        decide("26.3", OptionalInt.of(278), STRICT, false, counting, TESTED); // strict never looks
        decide("26.3", OptionalInt.of(278), ALLOW_UNTESTED, false, counting, TESTED); // overridden anyway
        decide("26.3", OptionalInt.of(278), FINGERPRINT, true, counting, TESTED);
        decide("26.4.1", OptionalInt.of(1), FINGERPRINT, false, counting, TESTED); // no adapter
        assertThat(calls).hasValue(0);

        decide("26.3", OptionalInt.of(278), FINGERPRINT, false, counting, TESTED);
        assertThat(calls).hasValue(1);
    }
}
