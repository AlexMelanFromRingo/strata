package org.alex_melan.strata.cli;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.alex_melan.strata.cli.WorldScanner.RegionFiles;
import org.alex_melan.strata.cli.WorldScanner.StorageDir;
import org.alex_melan.strata.format.StorageType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WorldScannerTest {

    @Test
    void findsStorageDirectoriesOfThe26xLayout(@TempDir Path w) throws IOException {
        TestWorlds.synthetic(w);

        List<StorageDir> dirs = WorldScanner.scan(w);

        assertThat(dirs).containsExactly(
                new StorageDir(w.resolve("dimensions/minecraft/overworld/entities"), StorageType.ENTITIES),
                new StorageDir(w.resolve("dimensions/minecraft/overworld/poi"), StorageType.POI),
                new StorageDir(w.resolve("dimensions/minecraft/overworld/region"), StorageType.CHUNK),
                new StorageDir(w.resolve("dimensions/minecraft/the_nether/region"), StorageType.CHUNK));
    }

    @Test
    void findsStorageDirectoriesOfTheLegacyLayout(@TempDir Path w) throws IOException {
        TestWorlds.writeLevelDat(w);
        for (String dir : List.of("region", "entities", "poi", "DIM-1/region", "DIM1/region", "DIM1/entities")) {
            Files.createDirectories(w.resolve(dir));
        }

        assertThat(WorldScanner.scan(w))
                .extracting(d -> w.relativize(d.dir()).toString() + ":" + d.type())
                .containsExactly("DIM-1/region:CHUNK", "DIM1/entities:ENTITIES", "DIM1/region:CHUNK",
                        "entities:ENTITIES", "poi:POI", "region:CHUNK");
    }

    @Test
    void ignoresFilesNamedLikeStorageDirectoriesDatapacksAndTheStrataFolder(@TempDir Path w) throws IOException {
        TestWorlds.writeLevelDat(w);
        Files.createDirectories(w.resolve("region"));
        Files.createDirectories(w.resolve("dimensions/minecraft/overworld"));
        Files.writeString(w.resolve("dimensions/minecraft/overworld/poi"), "a file, not a folder");
        // data packs have loot_table/entities folders full of json: not region data
        Files.createDirectories(w.resolve("datapacks/pack/data/minecraft/loot_table/entities"));
        Files.createDirectories(w.resolve("strata/region"));

        assertThat(WorldScanner.scan(w)).containsExactly(new StorageDir(w.resolve("region"), StorageType.CHUNK));
    }

    @Test
    void doesNotLookInsideAStorageDirectory(@TempDir Path w) throws IOException {
        TestWorlds.writeLevelDat(w);
        Files.createDirectories(w.resolve("region/poi"));

        assertThat(WorldScanner.scan(w)).containsExactly(new StorageDir(w.resolve("region"), StorageType.CHUNK));
    }

    @Test
    void aWorldWithoutLevelDatIsRejected(@TempDir Path w) throws IOException {
        Files.createDirectories(w.resolve("region"));

        assertThatThrownBy(() -> WorldScanner.scan(w))
                .isInstanceOf(WorldScanner.NotAWorldException.class)
                .hasMessageContaining("not a world folder (no level.dat)");
    }

    @Test
    void aMissingDirectoryIsRejectedAsNotAWorld(@TempDir Path w) {
        assertThatThrownBy(() -> WorldScanner.scan(w.resolve("nope")))
                .isInstanceOf(WorldScanner.NotAWorldException.class)
                .hasMessageContaining("not a world folder");
    }

    @Test
    void regionsListsMcaAndStrataFilesByCoordinates(@TempDir Path w) throws IOException {
        TestWorlds.writeLevelDat(w);
        Path dir = Files.createDirectories(w.resolve("region"));
        Files.createFile(dir.resolve("r.0.0.mca"));
        Files.createFile(dir.resolve("r.-1.2.mca"));
        Files.createFile(dir.resolve("r.-1.2.strata"));
        Files.createFile(dir.resolve("r.3.3.strata"));
        // never regions: temporary files, non-canonical names, external chunk files, foreign files
        Files.createFile(dir.resolve("r.5.5.strata.tmp"));
        Files.createFile(dir.resolve("r.5.5.mca.tmp"));
        Files.createFile(dir.resolve("r.01.0.mca"));
        Files.createFile(dir.resolve("c.1.1.mcc"));
        Files.createFile(dir.resolve("notes.txt"));

        List<RegionFiles> regions = WorldScanner.regions(new StorageDir(dir, StorageType.CHUNK));

        assertThat(regions)
                .extracting(r -> r.x() + "," + r.z() + " mca=" + (r.mca() != null) + " strata=" + (r.strata() != null))
                .containsExactly(
                        "-1,2 mca=true strata=true",
                        "0,0 mca=true strata=false",
                        "3,3 mca=false strata=true");
    }
}
