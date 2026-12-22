package org.alex_melan.strata.plugin;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class ContainerRegistryTest {

    @Test
    void theOpenCountDoesNotWaitForTheRegistryLock() throws Exception {
        // /strata status runs on the server thread; a close, retirement or compaction may hold the lock for long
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
            assertThat(CompletableFuture.supplyAsync(registry::openCount).get(5, TimeUnit.SECONDS)).isZero();
        } finally {
            done.countDown();
            holder.join();
        }
    }
}
