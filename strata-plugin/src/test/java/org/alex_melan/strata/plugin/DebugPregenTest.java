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
