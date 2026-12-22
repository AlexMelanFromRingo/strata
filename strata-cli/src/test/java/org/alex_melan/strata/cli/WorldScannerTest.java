package org.alex_melan.strata.cli;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Set;
import org.alex_melan.strata.cli.WorldScanner.RegionFiles;
import org.alex_melan.strata.cli.WorldScanner.StorageDir;
import org.alex_melan.strata.format.StorageType;
import org.alex_melan.strata.format.guard.WorldGuard;
import org.alex_melan.strata.format.testutil.TestFiles;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WorldScannerTest {

    private static String slashes(Path path) {
        return path.toString().replace('\\', '/');
    }

    @Test
    void findsStorageDirectoriesOfThe26xLayout(@TempDir Path w) throws IOException {
        TestWorlds.synthetic(w);

        List<StorageDir> dirs = WorldScanner.scan(w).storageDirs();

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

        assertThat(WorldScanner.scan(w).storageDirs())
                .extracting(d -> slashes(w.relativize(d.dir())) + ":" + d.type())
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

        assertThat(WorldScanner.scan(w).storageDirs())
                .containsExactly(new StorageDir(w.resolve("region"), StorageType.CHUNK));
    }

    @Test
    void doesNotLookInsideAStorageDirectory(@TempDir Path w) throws IOException {
        TestWorlds.writeLevelDat(w);
        Files.createDirectories(w.resolve("region/poi"));

        assertThat(WorldScanner.scan(w).storageDirs())
                .containsExactly(new StorageDir(w.resolve("region"), StorageType.CHUNK));
    }

    @Test
    void dimensionsNamedLikeAStorageFolderAreFound(@TempDir Path w) throws IOException {
        TestWorlds.writeLevelDat(w);
        Files.createDirectories(w.resolve("dimensions/ns/poi/region")); // the dimension ns:poi
        Files.createDirectories(w.resolve("dimensions/ns/region/x/entities")); // the dimension ns:region/x

        assertThat(WorldScanner.scan(w).storageDirs())
                .extracting(d -> slashes(w.relativize(d.dir())) + ":" + d.type())
                .contains("dimensions/ns/poi/region:CHUNK", "dimensions/ns/region/x/entities:ENTITIES");
    }

    @Test
    void aFolderThatSeveralLinksLeadToIsFoundOnce(@TempDir Path w) throws IOException {
        TestWorlds.writeLevelDat(w);
        Files.createDirectories(w.resolve("dimensions/minecraft/overworld/region"));
        TestFiles.link(w.resolve("dimensions/minecraft/same"), w.resolve("dimensions/minecraft/overworld"));
        TestFiles.link(w.resolve("dimensions/minecraft/overworld/up"), w);

        assertThat(WorldScanner.scan(w).storageDirs())
                .containsExactly(new StorageDir(w.resolve("dimensions/minecraft/overworld/region"), StorageType.CHUNK));
    }

    /** A folder that was already searched under another name was not taken for a storage folder there. */
    @Test
    void aStorageFolderMayBeALinkToAnyOtherFolder(@TempDir Path dir) throws IOException {
        for (String target : List.of("0", "A", "a_region", "big", "nvme", "old_region", "region.ssd", "z")) {
            for (String storage : List.of("region", "entities", "poi")) {
                Path w = dir.resolve(target + "-" + storage);
                TestWorlds.writeLevelDat(w);
                Path overworld = Files.createDirectories(w.resolve(TestWorlds.OVERWORLD));
                Files.createDirectories(overworld.resolve(target));
                TestFiles.link(overworld.resolve(storage), overworld.resolve(target));
                Files.createDirectories(w.resolve(target)); // the same at the top of the world
                TestFiles.link(w.resolve(storage), w.resolve(target));

                assertThat(WorldScanner.scan(w).storageDirs()).extracting(StorageDir::dir)
                        .containsExactly(overworld.resolve(storage), w.resolve(storage));
            }
        }
    }

    /** Whatever else at the top of the world leads there, a dimension is found as one. */
    @Test
    void linksAtTheTopOfTheWorldDoNotHideDimensions(@TempDir Path dir) throws IOException {
        TestFiles.assumePosix(dir);
        for (String name : List.of("0", "DIM-1", "a", "backup", "zz")) {
            for (String target : List.of("dimensions", "dimensions/ns", "dimensions/ns/poi")) {
                Path w = dir.resolve(name + "-" + target.replace('/', '-'));
                TestWorlds.writeLevelDat(w);
                Path region = Files.createDirectories(w.resolve("dimensions/ns/poi/region")); // of the dimension ns:poi
                Path closed = Files.createDirectories(w.resolve("dimensions/ns/poi/b/region")); // of ns:poi/b
                TestFiles.link(w.resolve(name), w.resolve(target));
                Files.setPosixFilePermissions(closed, Set.of());
                try {
                    assumeFalse(Files.isReadable(closed), "running as a user that may read everything");

                    WorldScanner.Scan scan = WorldScanner.scan(w);

                    assertThat(scan.storageDirs()).as(w.toString()).extracting(StorageDir::dir)
                            .containsExactly(w.resolve("dimensions/ns/poi"), region);
                    assertThat(scan.unreadable()).as(w.toString()).singleElement().satisfies(u -> {
                        assertThat(u.dir()).isEqualTo(closed);
                        assertThat(u.mayHoldRegions()).isTrue();
                    });
                } finally {
                    Files.setPosixFilePermissions(closed, PosixFilePermissions.fromString("rwxr-xr-x"));
                }
            }
        }
    }

    @Test
    void aClosedFolderIsAnErrorWhereADimensionMayBeWhateverElseLeadsToIt(@TempDir Path dir) throws IOException {
        TestFiles.assumePosix(dir);
        for (String target : List.of("a", "z")) {
            Path w = dir.resolve(target);
            TestWorlds.writeLevelDat(w);
            Path closed = Files.createDirectories(w.resolve("dimensions/ns").resolve(target));
            Path region = Files.createDirectories(w.resolve("dimensions/ns/m/region"));
            TestFiles.link(region.resolve("elsewhere"), closed);
            Files.setPosixFilePermissions(closed, Set.of());
            try {
                assumeFalse(Files.isReadable(closed), "running as a user that may read everything");

                assertThat(WorldScanner.scan(w).unreadable()).as(target)
                        .anySatisfy(u -> assertThat(u.mayHoldRegions()).isTrue());
            } finally {
                Files.setPosixFilePermissions(closed, PosixFilePermissions.fromString("rwxr-xr-x"));
            }
        }
    }

    /** What went wrong: "Nothing to export", and the world lost its protection with all its data in .strata files. */
    @Test
    void aWorldWhoseRegionFolderIsALinkToItsNeighbourIsConvertedAndExported(@TempDir Path w) throws IOException {
        TestWorlds.synthetic(w);
        Path region = w.resolve(TestWorlds.OVERWORLD).resolve("region");
        Files.move(region, region.resolveSibling("nvme"));
        var recorded = TestWorlds.allRawChunks(w);
        TestFiles.link(region, region.resolveSibling("nvme"));

        CliRun convert = CliRun.of("convert", w);
        assertThat(convert.exit()).as(convert.all()).isZero();
        assertThat(TestWorlds.files(w, ".mca")).isEmpty();
        assertThat(WorldGuard.isArmed(w)).isTrue();
        CliRun export = CliRun.of("export", w);

        assertThat(export.exit()).as(export.all()).isZero();
        assertThat(TestWorlds.files(w, ".strata")).isEmpty();
        assertThat(WorldGuard.isArmed(w)).isFalse();
        Files.delete(region); // the link: a junction would be read as a second folder here
        assertThat(TestWorlds.allRawChunks(w)).isEqualTo(recorded);
    }

    @Test
    void aFolderThatCannotBeReadDoesNotHideTheRestOfTheWorld(@TempDir Path w) throws IOException {
        TestFiles.assumePosix(w);
        TestWorlds.synthetic(w);
        List<Path> closed = List.of(w.resolve("lost+found"),
                w.resolve(TestWorlds.OVERWORLD).resolve("region/lost+found"), w.resolve(TestWorlds.NETHER));
        Files.createDirectories(closed.get(0));
        Files.createDirectories(closed.get(1));
        for (Path folder : closed) {
            Files.setPosixFilePermissions(folder, Set.of());
        }
        try {
            assumeFalse(Files.isReadable(closed.get(0)), "running as a user that may read everything");

            WorldScanner.Scan scan = WorldScanner.scan(w);
            assertThat(scan.storageDirs()).hasSize(3);
            assertThat(scan.unreadable()).extracting(u -> slashes(w.relativize(u.dir())) + ":" + u.mayHoldRegions())
                    .containsExactlyInAnyOrder("lost+found:false", TestWorlds.OVERWORLD + "/region/lost+found:false",
                            TestWorlds.NETHER + ":true");

            CliRun convert = CliRun.of("convert", w);
            assertThat(convert.exit()).as(convert.all()).isEqualTo(1);
            assertThat(convert.err()).contains("error: " + TestWorlds.NETHER + ": cannot be read")
                    .contains("warning: lost+found: cannot be read");
            assertThat(convert.out()).contains("Converted 7 regions");
        } finally {
            for (Path folder : closed) {
                Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString("rwxr-xr-x"));
            }
        }
        // what was out of reach is converted by the next run
        assertThat(CliRun.of("convert", w).exit()).isZero();
        assertThat(TestWorlds.files(w, ".mca")).isEmpty();
    }

    /** A folder with r but without x shows names, but not what they are: that must not look like an empty folder. */
    @Test
    void aStorageFolderThatMayBeListedButNotEnteredIsAnError(@TempDir Path w) throws IOException {
        TestFiles.assumePosix(w);
        TestWorlds.synthetic(w);
        Path folder = w.resolve(TestWorlds.NETHER).resolve("region");
        Path parent = w.resolve(TestWorlds.OVERWORLD);
        Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString("r--r--r--"));
        Files.setPosixFilePermissions(parent, PosixFilePermissions.fromString("r--r--r--"));
        try {
            assumeFalse(Files.isRegularFile(folder.resolve("r.0.0.mca")), "running as a user that may read everything");

            CliRun stats = CliRun.of("stats", w);

            assertThat(stats.exit()).as(stats.all()).isEqualTo(1);
            assertThat(stats.err()).contains("error: " + TestWorlds.NETHER + "/region: cannot list the folder")
                    .contains("error: " + TestWorlds.OVERWORLD + ": cannot be read");
        } finally {
            Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString("rwxr-xr-x"));
            Files.setPosixFilePermissions(parent, PosixFilePermissions.fromString("rwxr-xr-x"));
        }
    }

    /** With many .mcc files a listing takes longer than the region it is made for. */
    @Test
    void eachFolderIsListedOnceForItsExternalFiles(@TempDir Path w) throws IOException {
        TestWorlds.synthetic(w);
        int folders = WorldScanner.scan(w).storageDirs().size();
        WorldContext[] used = new WorldContext[1];
        for (String command : List.of("convert", "verify", "export", "convert", "convert", "stats")) {
            CliRun run = CliRun.with(cli -> CliRun.command(cli, command, WorldCommand.class).opened =
                    ctx -> used[0] = ctx, command, w);
            assertThat(run.exit()).as(run.all()).isZero();
            assertThat(used[0].externalFileListings()).as(command).isLessThanOrEqualTo(folders);
        }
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
