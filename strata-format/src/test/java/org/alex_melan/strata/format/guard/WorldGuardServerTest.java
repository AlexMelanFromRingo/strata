package org.alex_melan.strata.format.guard;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import org.alex_melan.strata.format.StrataFormatException;
import org.alex_melan.strata.format.nbt.CompoundTag;
import org.alex_melan.strata.format.nbt.NbtIo;
import org.alex_melan.strata.format.nbt.StringTag;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** What only the plugin of a running server needs from the guard. */
class WorldGuardServerTest {

    @TempDir
    Path world;

    @BeforeEach
    void armedWorld() throws IOException {
        for (String file : new String[] {"level.dat", "level.dat_old"}) {
            NbtIo.writeGzipAtomic(world.resolve(file), new CompoundTag().put("Data",
                    new CompoundTag().put("Version", new CompoundTag().put("Series", new StringTag("main")))));
        }
        WorldGuard.arm(world);
    }

    private String series(String file) throws IOException {
        return NbtIo.readGzip(world.resolve(file)).getCompound("Data").orElseThrow().getCompound("Version")
                .orElseThrow().getString("Series").orElseThrow();
    }

    @Test
    void bothFilesAreDisarmed() throws IOException {
        Optional<IOException> old = WorldGuard.disarmForServer(world);

        assertThat(old).isEmpty();
        assertThat(series("level.dat")).isEqualTo("main");
        assertThat(series("level.dat_old")).isEqualTo("main");
    }

    @Test
    void aDamagedOldFileIsReportedButDoesNotKeepTheServerOut() throws IOException {
        Files.write(world.resolve("level.dat_old"), new byte[] {1, 2, 3});

        Optional<IOException> old = WorldGuard.disarmForServer(world);

        assertThat(old).get().satisfies(e -> assertThat(e).hasMessageContaining("level.dat_old"));
        assertThat(series("level.dat")).isEqualTo("main");
    }

    @Test
    void aProblemWithTheFileTheServerReadsChangesNothing() throws IOException {
        Files.delete(world.resolve("strata/guard.properties"));

        assertThatThrownBy(() -> WorldGuard.disarmForServer(world)).isInstanceOf(StrataFormatException.class)
                .hasMessageContaining("guard.properties");
        assertThat(series("level.dat")).isEqualTo("strata");
        assertThat(series("level.dat_old")).isEqualTo("strata");
    }

    @Test
    void theServerIsToldTheRecordedSeries() throws IOException {
        assertThat(WorldGuard.originalSeries(world)).isEqualTo("main");

        Files.writeString(world.resolve("strata/guard.properties"), "series-absent=true\n");
        assertThat(WorldGuard.originalSeries(world)).as("a level.dat without the value is read as main")
                .isEqualTo("main");

        Files.delete(world.resolve("strata/guard.properties"));
        assertThatThrownBy(() -> WorldGuard.originalSeries(world)).isInstanceOf(StrataFormatException.class)
                .hasMessageContaining("guard.properties");
    }

    @Test
    void theSeriesTheServerWouldWriteIsRecorded() throws IOException {
        Path record = world.resolve("strata/guard.properties");
        Object before = Files.getLastModifiedTime(record);

        WorldGuard.recordOriginal(world, "main");
        assertThat(Files.getLastModifiedTime(record)).as("already recorded: not written again").isEqualTo(before);

        WorldGuard.recordOriginal(world, "april_fools");
        assertThat(WorldGuard.originalSeries(world)).isEqualTo("april_fools");

        Files.delete(record);
        WorldGuard.recordOriginal(world, "main");
        assertThat(WorldGuard.originalSeries(world)).isEqualTo("main");

        Files.writeString(record, "nonsense=1\n");
        WorldGuard.recordOriginal(world, "main");
        assertThat(WorldGuard.originalSeries(world)).as("a damaged record is replaced").isEqualTo("main");

        assertThatThrownBy(() -> WorldGuard.recordOriginal(world, "strata"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void theLevelDatOfAnUpgradedCopyIsArmedWithTheRecordOfTheWorld() throws IOException {
        Path copy = Files.createDirectories(world.resolve("filefix/new_world"));
        NbtIo.writeGzipAtomic(copy.resolve("level.dat"), new CompoundTag().put("Data",
                new CompoundTag().put("Version", new CompoundTag().put("Series", new StringTag("main")))));

        WorldGuard.armReplacement(world, copy.resolve("level.dat"));

        assertThat(series("filefix/new_world/level.dat")).isEqualTo("strata");
        assertThat(copy.resolve("strata")).as("the server moves the world's own record into the copy")
                .doesNotExist();
        assertThat(WorldGuard.originalSeries(world)).isEqualTo("main");
    }
}
