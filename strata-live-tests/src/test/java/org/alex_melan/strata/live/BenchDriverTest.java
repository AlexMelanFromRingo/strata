package org.alex_melan.strata.live;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The MSPT window of {@link BenchDriver} (task 14, fix round 1): which ticks count is decided by the plugin's window
 * line, never by when the driver happens to read the console. Starts no server.
 */
class BenchDriverTest {

    @Test
    void theWindowComesFromThePluginsLineForTheWorld() {
        List<String> lines = List.of(
                "[10:00:00 INFO]: [Strata] debug pregen world: 25 chunks (radius 2)",
                "[10:00:01 INFO]: [Strata] debug pregen world_nether window: 1 2",
                "[10:00:05 INFO]: [Strata] debug pregen world window: 1000 -7",
                "[10:00:05 INFO]: [Strata] debug pregen world done: 25 chunks (radius 2) in 5.0 s, 0 failed, 3 unloaded");

        assertThat(BenchDriver.pregenWindow(lines, "world")).containsExactly(1000, -7);
        assertThatThrownBy(() -> BenchDriver.pregenWindow(lines.subList(0, 1), "world"))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void onlyTicksThatEndedStrictlyInsideTheWindowCount(@TempDir Path dir) throws Exception {
        Path ticks = dir.resolve("ticks.tsv");
        // <epoch ms> <duration ms> <nanoTime>; the last one is the unload tick, which ends after the window
        Files.writeString(ticks, """
                1\t9.0\t100
                2\t1.0\t150
                3\t2.0\t200
                4\t3.0\t300
                5\t450.0\t350
                """);

        assertThat(BenchDriver.ticksBetween(ticks, 100, 300)).containsExactly(1.0, 2.0);
        assertThat(BenchDriver.ticksBetween(ticks, 99, 301)).containsExactly(9.0, 1.0, 2.0, 3.0);
        assertThatThrownBy(() -> BenchDriver.ticksBetween(ticks, 400, 500)).isInstanceOf(IllegalStateException.class);
    }
}
