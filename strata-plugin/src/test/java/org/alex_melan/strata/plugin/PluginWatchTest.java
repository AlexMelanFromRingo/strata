package org.alex_melan.strata.plugin;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import org.alex_melan.strata.format.guard.WorldGuard;
import org.alex_melan.strata.plugin.StrataBootstrapTest.RecordingLog;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The server must not use a world with Strata data when Paper could not create the plugin. */
class PluginWatchTest {

    @TempDir
    Path world;

    private final RecordingLog log = new RecordingLog();
    private final List<String> halts = new CopyOnWriteArrayList<>();
    private final AtomicBoolean worldsLoaded = new AtomicBoolean();
    private final ExitGuard exit = new ExitGuard(log, () -> true, Duration.ofSeconds(1), hook -> {});
    private Thread watch;

    @BeforeEach
    void startWatching() throws IOException {
        StrataBootstrapTest.writeLevelDat(world);
        PluginWatch w = new PluginWatch(exit, world, worldsLoaded::get, log, halts::add);
        watch = new Thread(w::run);
        watch.setDaemon(true);
        watch.start();
    }

    @Test
    void aServerThatLoadsTheWorldWithoutThePluginIsHalted() throws Exception {
        Thread.sleep(100);
        assertThat(halts).as("the server is still starting").isEmpty();

        worldsLoaded.set(true);

        assertThat(watch.join(Duration.ofSeconds(10))).isTrue();
        assertThat(halts).singleElement().asString().contains(world.toString()).contains("plugin did not start");
        assertThat(WorldGuard.isArmed(world)).as("a halt runs no exit hook").isTrue();
    }

    @Test
    void theWatchEndsWhenThePluginRuns() throws Exception {
        new GuardKeeper(log, exit, Runnable::run, java.util.Optional::empty, null);
        worldsLoaded.set(true);

        assertThat(watch.join(Duration.ofSeconds(10))).isTrue();
        assertThat(halts).isEmpty();
        assertThat(Files.exists(world.resolve("strata"))).isFalse();
    }
}
