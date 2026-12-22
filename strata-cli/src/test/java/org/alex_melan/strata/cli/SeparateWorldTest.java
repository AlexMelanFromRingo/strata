package org.alex_melan.strata.cli;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.alex_melan.strata.format.guard.WorldGuard;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The folders of a server from before 26 that Paper 26.x imports into its main world at the first start. */
class SeparateWorldTest {

    @TempDir
    Path server;

    private Path main;

    @BeforeEach
    void mainWorld() throws IOException {
        main = oldWorld("world");
    }

    private Path oldWorld(String name) throws IOException {
        Path world = server.resolve(name);
        TestWorlds.writeLevelDat(world);
        TestWorlds.writeMca(world.resolve("region"), 0, 0, 3, 1, false);
        return world;
    }

    private void assertRefused(Path world) throws IOException {
        CliRun convert = CliRun.of("convert", world);
        assertThat(convert.exit()).isEqualTo(1);
        assertThat(convert.err()).contains("(world is)").contains("Start the server with Paper 26.x once")
                .contains("Nothing was converted");
        assertThat(WorldGuard.isArmed(world)).isFalse();
        assertThat(world.resolve("region/r.0.0.mca")).exists();
        assertThat(world.resolve("region/r.0.0.strata")).doesNotExist();
    }

    private static void assertConverted(Path world) throws IOException {
        CliRun convert = CliRun.of("convert", world);
        assertThat(convert.exit()).as(convert.all()).isZero();
        assertThat(WorldGuard.isArmed(world)).isTrue();
    }

    @Test
    void theNetherAndTheEndOfAnOldServerAreNotConverted() throws IOException {
        assertRefused(oldWorld("world_nether"));
        assertRefused(oldWorld("world_the_end"));
        assertConverted(main);
    }

    @Test
    void aWorldOfAPluginIsRecognisedByTheServersSettings() throws IOException {
        Path arena = oldWorld("arena");
        Files.writeString(server.resolve("server.properties"), "level-name=world\nmotd=\\u00a7lHi\n");

        assertRefused(arena);
        assertConverted(main);
    }

    @Test
    void aWorldOfItsOwnIsConverted() throws IOException {
        assertConverted(oldWorld("arena")); // nothing says which server it belongs to
        assertConverted(oldWorld("my_nether")); // there is no world "my"

        Path copy = oldWorld("backup"); // upgraded by Paper 26.x: it was a main world
        Files.createDirectories(copy.resolve("dimensions/minecraft/overworld"));
        Files.writeString(server.resolve("server.properties"), "level-name=world\n");
        assertConverted(copy);
    }
}
