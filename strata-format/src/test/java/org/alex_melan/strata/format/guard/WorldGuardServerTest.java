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
}
