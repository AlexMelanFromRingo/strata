package org.alex_melan.strata.plugin;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;
import org.bukkit.Chunk;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

class DebugPregenTest {

    private static Chunk chunk() {
        return (Chunk) Proxy.newProxyInstance(Chunk.class.getClassLoader(), new Class<?>[] {Chunk.class},
                (proxy, method, args) -> {
                    throw new UnsupportedOperationException(method.getName());
                });
    }

    @Test
    void loadsEverySquareChunkOnceWithABoundedWindowAndReportsTheEnd() {
        Map<String, CompletableFuture<Chunk>> pending = new LinkedHashMap<>();
        List<String> lines = new ArrayList<>();
        List<Chunk> rewritten = new ArrayList<>();
        AtomicLong clock = new AtomicLong();
        DebugPregen pregen = new DebugPregen("world", 10, (x, z) -> {
            CompletableFuture<Chunk> f = new CompletableFuture<>();
            assertThat(pending.put(x + "," + z, f)).as("chunk %d,%d loaded twice", x, z).isNull();
            return f;
        }, rewritten::add, lines::add, clock::get);

        assertThat(pregen.total()).isEqualTo(21 * 21);
        assertThat(pregen.tick()).isFalse();
        assertThat(pending).hasSize(DebugPregen.IN_FLIGHT);
        assertThat(pending).containsKey("-10,-10");
        int completed = 0;
        while (!pregen.tick()) {
            assertThat(pending.values().stream().filter(f -> !f.isDone()).count())
                    .isLessThanOrEqualTo(DebugPregen.IN_FLIGHT);
            for (CompletableFuture<Chunk> f : pending.values()) {
                if (!f.isDone()) {
                    if (completed++ % 7 == 3) {
                        f.completeExceptionally(new IllegalStateException("boom"));
                    } else {
                        f.complete(chunk());
                    }
                }
            }
            clock.addAndGet(11_000_000_000L);
        }
        assertThat(pending).hasSize(21 * 21).containsKeys("10,10", "-10,10", "10,-10", "0,0");
        assertThat(pregen.failed()).isEqualTo(21 * 21 / 7);
        assertThat(rewritten).hasSize(21 * 21 - (int) pregen.failed());
        assertThat(lines).anyMatch(l -> l.matches("debug pregen world: \\d+/441 chunks"));
        assertThat(pregen.summary(3)).startsWith("debug pregen world done: 441 chunks (radius 10) in ")
                .contains(", " + pregen.failed() + " failed, 3 unloaded; first failure: chunk (")
                .contains("boom");
        assertThat(pregen.bounds()).containsExactly(-10, -10, 10, 10);
    }

    @Test
    void aRateLimitsTheLoadsStartedPerTickAndStillLoadsEveryChunkOnce() {
        Map<String, CompletableFuture<Chunk>> pending = new LinkedHashMap<>();
        DebugPregen pregen = new DebugPregen("world", 4, 3, (x, z) -> {
            CompletableFuture<Chunk> f = new CompletableFuture<>();
            assertThat(pending.put(x + "," + z, f)).as("chunk %d,%d loaded twice", x, z).isNull();
            return f;
        }, null, line -> {}, System::nanoTime);

        int ticks = 0;
        boolean done = false;
        while (!done) {
            int before = pending.size();
            done = pregen.tick();
            ticks++;
            assertThat(pending.size() - before).as("loads started in tick %d", ticks).isLessThanOrEqualTo(3);
            pending.values().forEach(f -> f.complete(chunk())); // the server keeps up: every load completes at once
        }
        assertThat(pending).hasSize(9 * 9);
        assertThat(pregen.failed()).isZero();
        // 81 chunks at 3 per tick: 27 ticks that start loads, and one more that sees the last completions
        assertThat(ticks).isEqualTo(28);
    }

    @Test
    void theInFlightWindowStillBoundsARatedRun() {
        List<CompletableFuture<Chunk>> pending = new ArrayList<>();
        DebugPregen pregen = new DebugPregen("world", 20, 1000, (x, z) -> {
            CompletableFuture<Chunk> f = new CompletableFuture<>();
            pending.add(f);
            return f;
        }, null, line -> {}, System::nanoTime);

        assertThat(pregen.tick()).isFalse();
        assertThat(pending).hasSize(DebugPregen.IN_FLIGHT);
    }

    @Test
    void pregenOptionsAreRewriteAndARateInAnyOrder() {
        assertThat(StrataCommand.PregenOptions.parse(List.of())).isEqualTo(new StrataCommand.PregenOptions(false, 0));
        assertThat(StrataCommand.PregenOptions.parse(List.of("rewrite")))
                .isEqualTo(new StrataCommand.PregenOptions(true, 0));
        assertThat(StrataCommand.PregenOptions.parse(List.of("rate", "4")))
                .isEqualTo(new StrataCommand.PregenOptions(false, 4));
        assertThat(StrataCommand.PregenOptions.parse(List.of("RATE", "2", "Rewrite")))
                .isEqualTo(new StrataCommand.PregenOptions(true, 2));
        for (List<String> bad : List.of(List.of("rate"), List.of("rate", "0"), List.of("rate", "1001"),
                List.of("rate", "x"), List.of("rewrite", "rewrite"), List.of("rate", "2", "rate", "3"),
                List.of("fast"))) {
            assertThat(StrataCommand.PregenOptions.parse(bad)).as(bad.toString()).isNull();
        }
    }

    @Test
    void theWindowLineSpansFromTheStartToNowOnTheGivenClock() {
        AtomicLong clock = new AtomicLong(1_000);
        DebugPregen pregen = new DebugPregen("world", 1, (x, z) -> CompletableFuture.completedFuture(chunk()), null,
                line -> {}, clock::get);
        while (!pregen.tick()) {
            clock.addAndGet(50_000_000L);
        }
        clock.set(7_500_000_123L);

        assertThat(pregen.windowLine()).isEqualTo("debug pregen world window: 1000 7500000123");
    }

    @Test
    void aLoaderThatThrowsCountsAsAFailedChunk() {
        DebugPregen pregen = new DebugPregen("w", 0, (x, z) -> {
            throw new IllegalStateException("no");
        }, null, line -> {}, System::nanoTime);
        assertThat(pregen.tick()).isTrue();
        assertThat(pregen.failed()).isEqualTo(1);
        assertThat(pregen.summary(0)).contains("1 chunks (radius 0)").contains("first failure: chunk (0, 0): ");
    }

    @Test
    void onlyALiteralTrueSwitchesTheDebugCommandsOn() throws Exception {
        assertThat(StrataCommand.debugEnabled(yaml("debug: true"))).isTrue();
        assertThat(StrataCommand.debugEnabled(yaml("debug: 'true'"))).isFalse();
        assertThat(StrataCommand.debugEnabled(yaml("debug: false"))).isFalse();
        assertThat(StrataCommand.debugEnabled(yaml("mode: LAZY"))).isFalse();
    }

    private static YamlConfiguration yaml(String text) throws Exception {
        YamlConfiguration yaml = new YamlConfiguration();
        yaml.loadFromString(text);
        return yaml;
    }
}
