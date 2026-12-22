package org.alex_melan.strata.plugin;

import static org.alex_melan.strata.format.testutil.TestFiles.OWN_THREAD;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.alex_melan.strata.format.StorageType;
import org.alex_melan.strata.format.codec.CodecId;
import org.alex_melan.strata.format.codec.EncodedChunk;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ContainerRegistryTest {

    @TempDir
    Path world;

    private WorldBackend backend() throws IOException {
        return new WorldBackend(world, TestSupport.config(Mode.LAZY), new TestSupport.CapturedLog().logger(),
                new TestSupport.FakeShutdown(), () -> TestSupport.NOW);
    }

    @Test
    void openingOneRegionDoesNotWaitForAnother() throws Exception {
        CountDownLatch opening = new CountDownLatch(1);
        CountDownLatch goOn = new CountDownLatch(1);
        WorldBackend backend = backend();
        ContainerRegistry registry = new ContainerRegistry((type, dir, x, z, sync) -> {
            if (x == 0) { // a region on a slow disk, or one that is being compacted
                opening.countDown();
                await(goOn);
            }
            return RegionBridge.open(backend.context(), type, backend.encoder(type), dir, x, z, sync);
        });
        CompletableFuture<RegionBridge> slow = CompletableFuture.supplyAsync(() -> acquire(registry, 0), OWN_THREAD);
        opening.await();
        try {
            RegionBridge other = CompletableFuture.supplyAsync(() -> acquire(registry, 1), OWN_THREAD)
                    .get(5, TimeUnit.SECONDS);
            assertThat(registry.openCount()).isEqualTo(1);
            registry.release(other);
        } finally {
            goOn.countDown();
        }
        registry.release(slow.get());
        assertThat(registry.openCount()).isZero();
    }

    @Test
    void aFailedOpenLeavesNothingBehind() throws IOException {
        WorldBackend backend = backend();
        boolean[] fail = {true};
        ContainerRegistry registry = new ContainerRegistry((type, dir, x, z, sync) -> {
            if (fail[0]) {
                throw new IOException("Input/output error");
            }
            return RegionBridge.open(backend.context(), type, backend.encoder(type), dir, x, z, sync);
        });
        assertThatThrownBy(() -> registry.acquire(StorageType.CHUNK, world.resolve("region"), 0, 0, false))
                .hasMessageContaining("Input/output error");
        assertThat(registry.openCount()).isZero();

        fail[0] = false;
        RegionBridge bridge = registry.acquire(StorageType.CHUNK, world.resolve("region"), 0, 0, false);
        assertThatThrownBy(() -> registry.acquire(StorageType.POI, world.resolve("region"), 0, 0, false))
                .isInstanceOf(IllegalArgumentException.class);
        registry.release(bridge);
        assertThat(registry.openCount()).isZero();
        assertThat(registry.acquireIfOpen(world.resolve("region/r.0.0.strata"))).isNull();
    }

    /**
     * Evictions, reloads and commands on a few regions at once: at any moment at most one bridge per file is open, every
     * caller gets an open one, and nothing written is lost.
     */
    @Test
    void concurrentUsersOfAFewRegionsNeverMeetAClosedOrASecondBridge() throws Exception {
        WorldBackend backend = backend();
        Map<Integer, AtomicInteger> openNow = new ConcurrentHashMap<>();
        Set<RegionBridge> all = ConcurrentHashMap.newKeySet();
        ContainerRegistry registry = new ContainerRegistry((type, dir, x, z, sync) -> {
            assertThat(all).filteredOn(b -> b.regionX() == x).allMatch(RegionBridge::isClosed);
            RegionBridge bridge = RegionBridge.open(backend.context(), type, backend.encoder(type), dir, x, z, sync);
            all.add(bridge);
            openNow.computeIfAbsent(x, k -> new AtomicInteger()).incrementAndGet();
            return bridge;
        });
        List<Callable<Void>> work = new ArrayList<>();
        for (int t = 0; t < 8; t++) {
            int slot = t;
            work.add(() -> {
                for (int i = 1; i <= 120; i++) {
                    RegionBridge bridge = acquire(registry, i % 3);
                    try {
                        assertThat(bridge.isClosed()).isFalse();
                        bridge.write(slot, 0, new EncodedChunk(CodecId.RAW, 0, 4, new byte[] {1, 2, 3, (byte) i}));
                        RegionBridge again = registry.acquireIfOpen(bridge.file());
                        assertThat(again).isSameAs(bridge);
                        registry.release(again);
                    } finally {
                        registry.release(bridge);
                    }
                }
                return null;
            });
        }
        try (var pool = Executors.newFixedThreadPool(work.size())) {
            for (var done : pool.invokeAll(work)) {
                done.get();
            }
        }

        assertThat(registry.openCount()).isZero();
        assertThat(openNow.values()).allSatisfy(n -> assertThat(n.get()).isPositive());
        for (int x = 0; x < 3; x++) {
            RegionBridge bridge = acquire(registry, x);
            for (int slot = 0; slot < 8; slot++) {
                assertThat(bridge.read(slot, 0).nbt()).startsWith(1, 2, 3);
            }
            registry.release(bridge);
        }
    }

    private RegionBridge acquire(ContainerRegistry registry, int regionX) {
        try {
            return registry.acquire(StorageType.CHUNK, world.resolve("region"), regionX, 0, false);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }

    @Test
    void theOpenCountDoesNotWaitForTheRegistryLock() throws Exception {
        // /strata status runs on the server thread
        ContainerRegistry registry = new ContainerRegistry((type, dir, x, z, sync) -> {
            throw new IOException("not used");
        });
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(1);
        Thread holder = new Thread(() -> {
            synchronized (registry) {
                held.countDown();
                try {
                    done.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        });
        holder.start();
        held.await();
        try {
            assertThat(CompletableFuture.supplyAsync(registry::openCount, OWN_THREAD).get(5, TimeUnit.SECONDS)).isZero();
        } finally {
            done.countDown();
            holder.join();
        }
    }
}
