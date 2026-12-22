package org.alex_melan.strata.plugin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import org.alex_melan.strata.format.container.ContainerOptions;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.Test;

class StrataConfigTest {

    private static StrataConfig parse(String yaml) throws Exception {
        YamlConfiguration config = new YamlConfiguration();
        config.loadFromString(yaml);
        return StrataConfig.from(config);
    }

    @Test
    void defaults() throws Exception {
        StrataConfig c = parse("");

        assertThat(c).isEqualTo(StrataConfig.DEFAULTS);
        assertThat(c.mode()).isEqualTo(Mode.LAZY);
        assertThat(c.zstdLevel()).isEqualTo(8);
        assertThat(c.verifyWrites()).isTrue();
        assertThat(c.checkpointEvery()).isEqualTo(256);
        assertThat(c.compactionGarbageRatio()).isEqualTo(0.25);
        assertThat(c.compactionMinGarbageBytes()).isEqualTo(262_144);
        assertThat(c.worlds()).containsExactly("*");
        assertThat(c.paperCompatibility()).isEqualTo(Compatibility.FINGERPRINT);
        assertThat(c.onCorruptChunk()).isEqualTo(CorruptChunkPolicy.QUARANTINE);
    }

    @Test
    void shippedConfigFileHoldsTheDefaults() throws IOException, InvalidConfigurationException,
            StrataConfig.InvalidConfigException {
        YamlConfiguration config = new YamlConfiguration();
        try (InputStream in = StrataConfigTest.class.getResourceAsStream("/config.yml")) {
            assertThat(in).isNotNull();
            config.load(new InputStreamReader(in, StandardCharsets.UTF_8));
        }

        assertThat(StrataConfig.from(config)).isEqualTo(StrataConfig.DEFAULTS);
        assertThat(config.getKeys(true)).contains("mode", "zstd-level", "verify-writes", "checkpoint-every",
                "compaction.garbage-ratio", "compaction.min-garbage-bytes", "worlds", "paper-compatibility",
                "on-corrupt-chunk");
    }

    @ParameterizedTest
    @CsvSource({
        "lazy, LAZY",
        "LAZY, LAZY",
        "Lazy, LAZY",
        "strata_only, STRATA_ONLY",
        "Strata-Only, STRATA_ONLY",
        "STRATA_ONLY, STRATA_ONLY",
        "'off', OFF",
        "OFF, OFF", // YAML 1.1 reads a bare OFF as the boolean false
        "off, OFF",
    })
    void modeIsCaseInsensitive(String value, Mode expected) throws Exception {
        assertThat(parse("mode: " + value).mode()).isEqualTo(expected);
    }

    @ParameterizedTest
    @ValueSource(strings = {"mode: fast", "mode: 3", "mode: on", "mode: [lazy]"})
    void badModeNamesTheKey(String yaml) {
        assertThatThrownBy(() -> parse(yaml))
                .isInstanceOf(StrataConfig.InvalidConfigException.class)
                .hasMessageContaining("mode");
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1, 23, 100})
    void zstdLevelOutside1To22IsAnErrorNamingTheKey(int level) {
        assertThatThrownBy(() -> parse("zstd-level: " + level))
                .isInstanceOf(StrataConfig.InvalidConfigException.class)
                .hasMessageContaining("zstd-level")
                .hasMessageContaining(String.valueOf(level));
    }

    @Test
    void zstdLevelBounds() throws Exception {
        assertThat(parse("zstd-level: 1").zstdLevel()).isEqualTo(1);
        assertThat(parse("zstd-level: 22").zstdLevel()).isEqualTo(22);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "zstd-level: abc",
        "zstd-level: 3.5",
        "verify-writes: maybe",
        "checkpoint-every: 0",
        "compaction:\n  garbage-ratio: 1.5",
        "compaction:\n  garbage-ratio: -0.1",
        "compaction:\n  min-garbage-bytes: -1",
        "compaction: 5",
        "worlds: 5",
        "paper-compatibility: whatever",
        "on-corrupt-chunk: ignore",
        "recompression: true",
        "recompression:\n  enabled: 1",
        "recompression:\n  cold-after: 7",
        "recompression:\n  cold-after: -1d",
        "recompression:\n  cold-after: a week",
        "recompression:\n  cpu-percent: 0",
        "recompression:\n  cpu-percent: 101",
        "recompression:\n  max-mspt: 0",
        "recompression:\n  convert-mca: maybe",
    })
    void invalidValuesNameTheirKey(String yaml) {
        String key = yaml.contains("\n")
                ? yaml.substring(0, yaml.indexOf(':')) + "." + yaml.substring(yaml.indexOf('\n') + 1).trim().split(":")[0]
                : yaml.split(":")[0];
        assertThatThrownBy(() -> parse(yaml))
                .isInstanceOf(StrataConfig.InvalidConfigException.class)
                .hasMessageContaining(key);
    }

    @Test
    void otherValues() throws Exception {
        StrataConfig c = parse("""
                mode: strata-only
                zstd-level: 9
                verify-writes: false
                checkpoint-every: 64
                compaction:
                  garbage-ratio: 0.5
                  min-garbage-bytes: 1048576
                worlds: [world, world_nether]
                paper-compatibility: Allow-Untested
                on-corrupt-chunk: SHUTDOWN
                """);

        assertThat(c).isEqualTo(new StrataConfig(Mode.STRATA_ONLY, 9, false, 64, 0.5, 1_048_576,
                List.of("world", "world_nether"), Compatibility.ALLOW_UNTESTED, CorruptChunkPolicy.SHUTDOWN));
        assertThat(parse("paper-compatibility: strict").paperCompatibility()).isEqualTo(Compatibility.STRICT);
        assertThat(parse("paper-compatibility: allow_untested").paperCompatibility())
                .isEqualTo(Compatibility.ALLOW_UNTESTED);
    }

    @Test
    void recompressionIsOnUnlessSwitchedOff() throws Exception {
        assertThat(parse("mode: LAZY").recompression())
                .isEqualTo(new Recompression(true, Duration.ofDays(7), 25, 40, false));
        assertThat(parse("""
                recompression:
                  enabled: false
                  cold-after: 12h
                  cpu-percent: 80
                  max-mspt: 45.5
                  convert-mca: true
                """).recompression()).isEqualTo(new Recompression(false, Duration.ofHours(12), 80, 45.5, true));
        assertThat(parse("recompression:\n  cold-after: 90 S").recompression().coldAfter())
                .isEqualTo(Duration.ofSeconds(90));
        assertThat(parse("recompression:\n  cold-after: 0s").recompression().coldAfter()).isZero();
        assertThat(parse("recompression:\n  enabled: false").recompression().active()).isFalse();
    }

    @Test
    void worldsSelectWorldsByName() throws Exception {
        assertThat(parse("worlds: '*'").appliesTo("anything")).isTrue();
        assertThat(parse("worlds: world").appliesTo("world")).isTrue();
        StrataConfig some = parse("worlds: [world, world_nether]");
        assertThat(some.appliesTo("world_nether")).isTrue();
        assertThat(some.appliesTo("world_the_end")).isFalse();
        assertThat(parse("worlds: []").appliesTo("world")).isFalse();
    }

    @Test
    void containerOptionsFollowTheConfig() throws Exception {
        StrataConfig c = parse("checkpoint-every: 32\ncompaction:\n  garbage-ratio: 0.4\n  min-garbage-bytes: 1000");

        assertThat(c.containerOptions(true)).isEqualTo(new ContainerOptions(true, 32, 0.4, 1000));
        assertThat(c.containerOptions(false).sync()).isFalse();
    }

    // --- P-I3: world names are compared without case, as the bootstrapper does --------------------------------------

    @Test
    void worldNamesAreComparedWithoutCase() throws Exception {
        StrataConfig upper = parse("worlds: [World, Arena_Nether]");
        assertThat(upper.appliesTo("world")).isTrue();
        assertThat(upper.appliesTo("WORLD")).isTrue();
        assertThat(upper.appliesTo("arena_nether")).isTrue();
        assertThat(upper.appliesTo("world_nether")).isFalse();
    }

    // --- validation beyond single values -----------------------------------------------------------------------------

    @Test
    void unknownKeysAreNamed() throws Exception {
        YamlConfiguration yaml = new YamlConfiguration();
        yaml.loadFromString("mode: lazy\nzstd-levle: 5\ncompaction:\n  garbage-ratio: 0.5\n  min-garbge-bytes: 1\n"
                + "debug: true\nworlds: ['*']\n");

        assertThat(StrataConfig.unknownKeys(yaml)).containsExactly("zstd-levle", "compaction.min-garbge-bytes");
        assertThat(StrataConfig.unknownKeys(new YamlConfiguration())).isEmpty();
    }

    @Test
    void theShippedConfigHasNoUnknownKeys() throws Exception {
        YamlConfiguration yaml = new YamlConfiguration();
        try (java.io.Reader in = new java.io.InputStreamReader(java.util.Objects.requireNonNull(
                StrataConfig.class.getClassLoader().getResourceAsStream("config.yml")),
                java.nio.charset.StandardCharsets.UTF_8)) {
            yaml.load(in);
        }
        assertThat(StrataConfig.unknownKeys(yaml)).isEmpty();
    }

    @Test
    void compactionAfterEveryWriteIsAnError() {
        assertThatThrownBy(() -> parse("compaction:\n  garbage-ratio: 0\n  min-garbage-bytes: 0\n"))
                .isInstanceOf(StrataConfig.InvalidConfigException.class)
                .hasMessageContaining("garbage-ratio")
                .hasMessageContaining("min-garbage-bytes");
    }
}
