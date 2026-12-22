package org.alex_melan.strata.format.guard;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.stream.Stream;
import java.util.zip.GZIPOutputStream;
import org.alex_melan.strata.format.StrataFormatException;
import org.alex_melan.strata.format.nbt.ArrayTags.IntArrayTag;
import org.alex_melan.strata.format.nbt.ArrayTags.LongArrayTag;
import org.alex_melan.strata.format.nbt.CompoundTag;
import org.alex_melan.strata.format.nbt.ListTag;
import org.alex_melan.strata.format.nbt.NbtEquality;
import org.alex_melan.strata.format.nbt.NbtIo;
import org.alex_melan.strata.format.nbt.NumericTags.ByteTag;
import org.alex_melan.strata.format.nbt.NumericTags.FloatTag;
import org.alex_melan.strata.format.nbt.NumericTags.IntTag;
import org.alex_melan.strata.format.nbt.NumericTags.LongTag;
import org.alex_melan.strata.format.nbt.StringTag;
import org.alex_melan.strata.format.nbt.Tag;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WorldGuardTest {

    // ---- the cases the task brief names --------------------------------------------------------------------------

    @Test
    void armDisarmRoundTrip(@TempDir Path w) throws IOException {
        CompoundTag original = levelDat("main");
        NbtIo.writeGzipAtomic(w.resolve("level.dat"), original);

        WorldGuard.arm(w);

        assertThat(WorldGuard.isArmed(w)).isTrue();
        assertThat(series(w.resolve("level.dat"))).isEqualTo("strata");
        assertThat(record(w)).containsExactly(Map.entry("series", "main"));
        CompoundTag armed = NbtIo.readGzip(w.resolve("level.dat"));
        assertThat(NbtEquality.semanticEquals(armed, original)).isFalse();

        WorldGuard.disarm(w);

        assertThat(WorldGuard.isArmed(w)).isFalse();
        assertThat(series(w.resolve("level.dat"))).isEqualTo("main");
        assertThat(NbtEquality.semanticEquals(NbtIo.readGzip(w.resolve("level.dat")), original)).isTrue();
        assertThat(temporaryFiles(w)).isEmpty();
    }

    @Test
    void armIsIdempotent(@TempDir Path w) throws IOException {
        NbtIo.writeGzipAtomic(w.resolve("level.dat"), levelDat("main"));
        WorldGuard.arm(w);
        byte[] armedOnce = Files.readAllBytes(w.resolve("level.dat"));

        WorldGuard.arm(w);

        assertThat(record(w)).containsExactly(Map.entry("series", "main")); // never "strata"
        assertThat(w.resolve("level.dat")).hasBinaryContent(armedOnce); // not even rewritten
        WorldGuard.disarm(w);
        assertThat(series(w.resolve("level.dat"))).isEqualTo("main");
    }

    @Test
    void armAlsoProtectsLevelDatOld(@TempDir Path w) throws IOException {
        NbtIo.writeGzipAtomic(w.resolve("level.dat"), levelDat("main"));
        CompoundTag old = levelDat("main");
        old.getCompound("Data").orElseThrow().put("Time", new LongTag(5));
        NbtIo.writeGzipAtomic(w.resolve("level.dat_old"), old);

        WorldGuard.arm(w);

        // Paper falls back to level.dat_old when level.dat cannot be read: both must refuse
        assertThat(series(w.resolve("level.dat"))).isEqualTo("strata");
        assertThat(series(w.resolve("level.dat_old"))).isEqualTo("strata");

        WorldGuard.disarm(w);

        assertThat(series(w.resolve("level.dat_old"))).isEqualTo("main");
        assertThat(NbtEquality.semanticEquals(NbtIo.readGzip(w.resolve("level.dat_old")), old)).isTrue();
    }

    @Test
    void disarmWithoutRecordIsAnError(@TempDir Path w) throws IOException {
        NbtIo.writeGzipAtomic(w.resolve("level.dat"), levelDat("strata"));
        byte[] before = Files.readAllBytes(w.resolve("level.dat"));

        assertThatThrownBy(() -> WorldGuard.disarm(w))
                .isInstanceOf(StrataFormatException.class)
                .hasMessageContaining("guard.properties")
                .hasMessageContaining("level.dat");

        assertThat(w.resolve("level.dat")).hasBinaryContent(before);
    }

    @Test
    void hasStrataDataScansAllDimensions(@TempDir Path w) throws IOException {
        NbtIo.writeGzipAtomic(w.resolve("level.dat"), levelDat("main"));
        Files.createDirectories(w.resolve("dimensions/minecraft/overworld/region"));
        Files.write(w.resolve("dimensions/minecraft/overworld/region/r.0.0.mca"), new byte[8192]);
        assertThat(WorldGuard.hasStrataData(w)).isFalse();

        Path entities = Files.createDirectories(w.resolve("dimensions/minecraft/the_nether/entities"));
        Files.write(entities.resolve("r.-3.7.strata"), new byte[64]);

        assertThat(WorldGuard.hasStrataData(w)).isTrue();
    }

    // ---- reading, editing and writing level.dat ------------------------------------------------------------------

    @Test
    void readEditWriteChangesOnlyTheSeries(@TempDir Path w) throws IOException {
        CompoundTag original = levelDat("main");
        NbtIo.writeGzipAtomic(w.resolve("level.dat"), original);

        WorldGuard.arm(w);

        CompoundTag armed = NbtIo.readGzip(w.resolve("level.dat"));
        // the same keys in the same order at every level, and every other value unchanged
        assertThat(paths(armed)).containsExactlyElementsOf(paths(original));
        CompoundTag expected = levelDat("main");
        version(expected).put("Series", new StringTag("strata"));
        assertThat(NbtEquality.semanticEquals(armed, expected)).isTrue();

        WorldGuard.disarm(w);

        CompoundTag restored = NbtIo.readGzip(w.resolve("level.dat"));
        assertThat(paths(restored)).containsExactlyElementsOf(paths(original));
        assertThat(NbtEquality.semanticEquals(restored, original)).isTrue();
    }

    @Test
    void aMissingSeriesIsAddedAndRemovedAgain(@TempDir Path w) throws IOException {
        CompoundTag original = levelDat("main");
        version(original).remove("Series"); // Minecraft reads an absent Series as "main"
        NbtIo.writeGzipAtomic(w.resolve("level.dat"), original);

        WorldGuard.arm(w);
        assertThat(series(w.resolve("level.dat"))).isEqualTo("strata");
        assertThat(record(w)).containsExactly(Map.entry("series-absent", "true"));

        WorldGuard.disarm(w);
        CompoundTag restored = NbtIo.readGzip(w.resolve("level.dat"));
        assertThat(version(restored).containsKey("Series")).isFalse();
        assertThat(NbtEquality.semanticEquals(restored, original)).isTrue();
    }

    @Test
    void aMissingVersionIsCreatedAndRemovedAgain(@TempDir Path w) throws IOException {
        CompoundTag original = levelDat("main");
        original.getCompound("Data").orElseThrow().remove("Version"); // Minecraft reads this as series "main" too
        NbtIo.writeGzipAtomic(w.resolve("level.dat"), original);

        WorldGuard.arm(w);
        assertThat(series(w.resolve("level.dat"))).isEqualTo("strata");
        assertThat(record(w)).containsExactly(Map.entry("version-absent", "true"));

        WorldGuard.disarm(w);
        CompoundTag restored = NbtIo.readGzip(w.resolve("level.dat"));
        assertThat(restored.getCompound("Data").orElseThrow().containsKey("Version")).isFalse();
        assertThat(NbtEquality.semanticEquals(restored, original)).isTrue();
    }

    @Test
    void wrongTypesAreDamageNotAbsence(@TempDir Path w) throws IOException {
        List<CompoundTag> damaged = new ArrayList<>();
        damaged.add(new CompoundTag().put("Data", new StringTag("not a compound")));
        CompoundTag versionNotACompound = levelDat("main");
        versionNotACompound.getCompound("Data").orElseThrow().put("Version", new IntTag(4750));
        damaged.add(versionNotACompound);
        CompoundTag seriesNotAString = levelDat("main");
        version(seriesNotAString).put("Series", new IntTag(1));
        damaged.add(seriesNotAString);
        damaged.add(new CompoundTag().put("data", levelDat("main").get("Data"))); // no Data at all

        for (CompoundTag root : damaged) {
            NbtIo.writeGzipAtomic(w.resolve("level.dat"), root);
            byte[] before = Files.readAllBytes(w.resolve("level.dat"));

            assertThatThrownBy(() -> WorldGuard.isArmed(w)).isInstanceOf(StrataFormatException.class)
                    .hasMessageContaining("level.dat");
            assertThatThrownBy(() -> WorldGuard.arm(w)).isInstanceOf(StrataFormatException.class);
            assertThatThrownBy(() -> WorldGuard.disarm(w)).isInstanceOf(StrataFormatException.class);

            assertThat(w.resolve("level.dat")).hasBinaryContent(before);
            assertThat(w.resolve("strata/guard.properties")).doesNotExist();
        }
    }

    @Test
    void aDamagedLevelDatIsAnError(@TempDir Path w) throws IOException {
        Files.write(w.resolve("level.dat"), new byte[] {0x1f, (byte) 0x8b, 8, 0, 1, 2, 3});

        assertThatThrownBy(() -> WorldGuard.isArmed(w)).isInstanceOf(StrataFormatException.class);
        assertThatThrownBy(() -> WorldGuard.arm(w)).isInstanceOf(StrataFormatException.class);
    }

    @Test
    void aDamagedLevelDatDoesNotKeepLevelDatOldFromBeingArmed(@TempDir Path w) throws IOException {
        // Paper falls back to level.dat_old when level.dat cannot be read: that one must be armed all the same.
        Files.write(w.resolve("level.dat"), new byte[] {0x1f, (byte) 0x8b, 8, 0, 1, 2, 3});
        NbtIo.writeGzipAtomic(w.resolve("level.dat_old"), levelDat("main"));

        assertThatThrownBy(() -> WorldGuard.arm(w))
                .isInstanceOf(StrataFormatException.class)
                .hasMessageContaining("level.dat");

        assertThat(series(w.resolve("level.dat_old"))).isEqualTo("strata");
        assertThat(record(w)).containsExactly(Map.entry("series", "main"));
    }

    @Test
    void aDamagedLevelDatOldDoesNotKeepLevelDatFromBeingArmed(@TempDir Path w) throws IOException {
        NbtIo.writeGzipAtomic(w.resolve("level.dat"), levelDat("main"));
        Files.write(w.resolve("level.dat_old"), new byte[] {1, 2, 3});

        assertThatThrownBy(() -> WorldGuard.arm(w))
                .isInstanceOf(StrataFormatException.class)
                .hasMessageContaining("level.dat_old");

        assertThat(WorldGuard.isArmed(w)).isTrue();
        assertThat(record(w)).containsExactly(Map.entry("series", "main"));
    }

    @Test
    void aWorldWithoutLevelDatCannotBeArmed(@TempDir Path w) throws IOException {
        assertThatThrownBy(() -> WorldGuard.isArmed(w)).isInstanceOf(NoSuchFileException.class);
        assertThatThrownBy(() -> WorldGuard.arm(w)).isInstanceOf(NoSuchFileException.class);
        WorldGuard.disarm(w); // nothing is armed: nothing to do

        assertThat(w.resolve("strata")).doesNotExist();
    }

    @Test
    void withoutLevelDatPaperReadsLevelDatOldAndSoDoesTheGuard(@TempDir Path w) throws IOException {
        // a crash between the two renames of Paper's save leaves only level.dat_old
        NbtIo.writeGzipAtomic(w.resolve("level.dat_old"), levelDat("main"));

        assertThat(WorldGuard.isArmed(w)).isFalse();
        WorldGuard.arm(w);
        assertThat(WorldGuard.isArmed(w)).isTrue();
        assertThat(w.resolve("level.dat")).doesNotExist();
        assertThat(record(w)).containsExactly(Map.entry("series", "main"));

        WorldGuard.disarm(w);
        assertThat(series(w.resolve("level.dat_old"))).isEqualTo("main");
    }

    @Test
    void disarmingAWorldThatIsNotArmedChangesNothing(@TempDir Path w) throws IOException {
        NbtIo.writeGzipAtomic(w.resolve("level.dat"), levelDat("main"));
        byte[] before = Files.readAllBytes(w.resolve("level.dat"));

        WorldGuard.disarm(w);

        assertThat(w.resolve("level.dat")).hasBinaryContent(before);
        assertThat(w.resolve("strata")).doesNotExist();
    }

    @Test
    void armingAgainAfterTheServerRewroteLevelDatRecordsWhatTheServerWrote(@TempDir Path w) throws IOException {
        NbtIo.writeGzipAtomic(w.resolve("level.dat"), levelDat("main"));
        WorldGuard.arm(w);
        // what Paper's save does: level.dat -> level.dat_old, a new level.dat with the server's own series
        Files.move(w.resolve("level.dat"), w.resolve("level.dat_old"));
        CompoundTag saved = levelDat("main");
        saved.getCompound("Data").orElseThrow().put("Time", new LongTag(99_999));
        NbtIo.writeGzipAtomic(w.resolve("level.dat"), saved);
        assertThat(WorldGuard.isArmed(w)).isFalse();

        WorldGuard.arm(w);

        assertThat(series(w.resolve("level.dat"))).isEqualTo("strata");
        assertThat(series(w.resolve("level.dat_old"))).isEqualTo("strata");
        assertThat(record(w)).containsExactly(Map.entry("series", "main"));
        WorldGuard.disarm(w);
        assertThat(NbtEquality.semanticEquals(NbtIo.readGzip(w.resolve("level.dat")), saved)).isTrue();
    }

    @Test
    void anArmedWorldWithoutRecordNeverRecordsStrataAsTheOriginal(@TempDir Path w) throws IOException {
        NbtIo.writeGzipAtomic(w.resolve("level.dat"), levelDat("strata"));

        WorldGuard.arm(w); // it is protected; the original is unknown and must not be guessed

        assertThat(WorldGuard.isArmed(w)).isTrue();
        assertThat(w.resolve("strata/guard.properties")).doesNotExist();
        assertThatThrownBy(() -> WorldGuard.disarm(w)).isInstanceOf(StrataFormatException.class);
    }

    @Test
    void theOriginalIsRecoveredFromAnUnprotectedLevelDatOld(@TempDir Path w) throws IOException {
        NbtIo.writeGzipAtomic(w.resolve("level.dat"), levelDat("strata"));
        NbtIo.writeGzipAtomic(w.resolve("level.dat_old"), levelDat("main"));

        WorldGuard.arm(w);

        assertThat(series(w.resolve("level.dat_old"))).isEqualTo("strata");
        assertThat(record(w)).containsExactly(Map.entry("series", "main"));
        WorldGuard.disarm(w);
        assertThat(series(w.resolve("level.dat"))).isEqualTo("main");
    }

    @Test
    void aDamagedRecordIsAnError(@TempDir Path w) throws IOException {
        NbtIo.writeGzipAtomic(w.resolve("level.dat"), levelDat("main"));
        WorldGuard.arm(w);
        for (String text : List.of("", "series=strata\n", "series=main\nseries-absent=true\n", "colour=red\n")) {
            Files.writeString(w.resolve("strata/guard.properties"), text);

            assertThatThrownBy(() -> WorldGuard.disarm(w)).as(text).isInstanceOf(StrataFormatException.class)
                    .hasMessageContaining("guard.properties");
            assertThat(WorldGuard.isArmed(w)).isTrue();
        }
    }

    @Test
    void armKeepsThePermissionsOfLevelDat(@TempDir Path w) throws IOException {
        Assumptions.assumeTrue(w.getFileSystem().supportedFileAttributeViews().contains("posix"));
        Path levelDat = w.resolve("level.dat");
        NbtIo.writeGzipAtomic(levelDat, levelDat("main"));
        Files.setPosixFilePermissions(levelDat, PosixFilePermissions.fromString("rw-------")); // as Paper leaves it

        WorldGuard.arm(w);
        assertThat(Files.getPosixFilePermissions(levelDat)).isEqualTo(PosixFilePermissions.fromString("rw-------"));

        Files.setPosixFilePermissions(levelDat, PosixFilePermissions.fromString("rw-rw-r--"));
        WorldGuard.disarm(w);
        assertThat(Files.getPosixFilePermissions(levelDat)).isEqualTo(PosixFilePermissions.fromString("rw-rw-r--"));
    }

    @Test
    void hasStrataDataSkipsStrataOwnFolderAndTemporaryFiles(@TempDir Path w) throws IOException {
        NbtIo.writeGzipAtomic(w.resolve("level.dat"), levelDat("main"));
        Files.createDirectories(w.resolve("strata/quarantine"));
        Files.write(w.resolve("strata/quarantine/r.0.0.strata"), new byte[1]);
        Path region = Files.createDirectories(w.resolve("dimensions/minecraft/overworld/region"));
        Files.write(region.resolve("r.0.0.strata.tmp"), new byte[1]);
        Files.write(region.resolve("r.0.0.strata.compact.tmp"), new byte[1]);
        Files.createDirectories(region.resolve("odd.strata")); // a folder is not a region file

        assertThat(WorldGuard.hasStrataData(w)).isFalse();

        Files.write(region.resolve("r.1.0.strata"), new byte[1]);
        assertThat(WorldGuard.hasStrataData(w)).isTrue();
    }

    @Test
    void hasStrataDataFindsALegacyLayoutAndFollowsLinks(@TempDir Path w, @TempDir Path elsewhere)
            throws IOException {
        NbtIo.writeGzipAtomic(w.resolve("level.dat"), levelDat("main"));
        Files.createDirectories(w.resolve("DIM-1/region"));
        Files.write(w.resolve("DIM-1/region/r.0.0.strata"), new byte[1]);
        assertThat(WorldGuard.hasStrataData(w)).isTrue();

        Path other = Files.createTempDirectory(elsewhere, "world");
        NbtIo.writeGzipAtomic(other.resolve("level.dat"), levelDat("main"));
        Path disk = Files.createDirectories(elsewhere.resolve("disk2/poi"));
        Files.write(disk.resolve("r.5.5.strata"), new byte[1]);
        Files.createDirectories(other.resolve("dimensions/minecraft/the_end"));
        try {
            Files.createSymbolicLink(other.resolve("dimensions/minecraft/the_end/poi"), disk);
        } catch (UnsupportedOperationException | IOException e) {
            Assumptions.abort("symbolic links are not available here: " + e);
        }
        assertThat(WorldGuard.hasStrataData(other)).isTrue(); // hosts move dimension folders to other disks
    }

    @Test
    void filesThatVanishDuringTheScanDoNotHideStrataData(@TempDir Path w) throws IOException {
        // The review's probe: a writer renames its temporary files away while the folder is being walked. The listing
        // of the folder is read at once, so the walker still meets the names of the files that are gone.
        NbtIo.writeGzipAtomic(w.resolve("level.dat"), levelDat("main"));
        Path region = Files.createDirectories(w.resolve("dimensions/minecraft/overworld/region"));
        for (int i = 0; i < 50; i++) {
            Files.write(region.resolve("r." + i + ".0.tmpfile"), new byte[1]);
        }
        // The order of the listing is the file system's: the region file is looked for from several names, so that in
        // at least one listing it comes after the files that vanish.
        boolean[] deleted = {false};
        for (int name = 100; name < 164 && !deleted[0]; name++) {
            Path data = Files.write(region.resolve("r." + name + ".0.strata"), new byte[1]);
            assertThat(vanishingDuringTheScan(w, region, deleted)).as(data.toString()).isTrue();
            Files.delete(data);
        }
        assertThat(deleted[0]).as("files vanished before the scan met the region file").isTrue();
    }

    private static boolean vanishingDuringTheScan(Path w, Path region, boolean[] deleted) throws IOException {
        return WorldGuard.hasStrataData(w, file -> {
            if (!deleted[0] && file.getFileName().toString().endsWith(".tmpfile")) {
                deleted[0] = true;
                try (Stream<Path> files = Files.list(region)) {
                    for (Path p : files.filter(p -> !p.equals(file) && p.toString().endsWith(".tmpfile")).toList()) {
                        Files.delete(p);
                    }
                } catch (IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            }
        });
    }

    @Test
    void unreadableFoldersThatStrataNeverWritesDoNotCount(@TempDir Path w) throws IOException {
        NbtIo.writeGzipAtomic(w.resolve("level.dat"), levelDat("main"));
        Files.createDirectories(w.resolve("dimensions/minecraft/overworld/region"));
        List<Path> locked = new ArrayList<>();
        for (String name : List.of("lost+found", ".snapshots", "backups/old")) {
            Path folder = Files.createDirectories(w.resolve(name));
            Files.write(folder.resolve("r.0.0.strata"), new byte[1]); // not where a server reads region files
            locked.add(folder);
        }
        try {
            for (Path folder : locked) {
                Assumptions.assumeTrue(lockOut(folder), "permissions do not apply here");
            }

            assertThat(WorldGuard.hasStrataData(w)).isFalse();
        } finally {
            for (Path folder : locked) {
                unlock(folder);
            }
        }
    }

    @Test
    void strataFilesOutsideTheStorageFoldersOfTheWorldDoNotCount(@TempDir Path w) throws IOException {
        NbtIo.writeGzipAtomic(w.resolve("level.dat"), levelDat("main"));
        for (String place : List.of("backup/region", "dimensions/minecraft/overworld/region/old",
                "world-copy/dimensions/minecraft/overworld/region")) {
            Path folder = Files.createDirectories(w.resolve(place));
            Files.write(folder.resolve("r.0.0.strata"), new byte[1]);
        }
        assertThat(WorldGuard.hasStrataData(w)).isFalse();

        for (String place : List.of("region", "entities", "poi", "DIM-1/region", "DIM1/poi",
                "dimensions/minecraft/the_end/entities", "dimensions/myplugin/arena/region",
                "dimensions/minecraft/region" /* R34: any depth below dimensions/ */)) {
            Path world = Files.createDirectories(w.resolve("w-" + place.replace('/', '_')));
            NbtIo.writeGzipAtomic(world.resolve("level.dat"), levelDat("main"));
            Path folder = Files.createDirectories(world.resolve(place));
            Files.write(folder.resolve("r.0.0.strata"), new byte[1]);
            assertThat(WorldGuard.hasStrataData(world)).as(place).isTrue();
        }
    }

    @Test
    void anUnreadableStorageFolderOrStrataFolderMayHideStrataData(@TempDir Path w) throws IOException {
        NbtIo.writeGzipAtomic(w.resolve("level.dat"), levelDat("main"));
        for (String place : List.of("dimensions/minecraft/overworld/poi", "dimensions/minecraft", "DIM1", "strata")) {
            Path folder = Files.createDirectories(w.resolve(place));
            try {
                Assumptions.assumeTrue(lockOut(folder), "permissions do not apply here");

                assertThatThrownBy(() -> WorldGuard.hasStrataData(w)).as(place).isInstanceOf(IOException.class);
            } finally {
                unlock(folder);
            }
        }
    }

    @Test
    void storageFoldersAtAnyDepthBelowDimensionsCount(@TempDir Path w) throws IOException {
        // R34, the re-review's probe (N2): a dimension key with a nested path, minecraft:foo/bar/baz style
        NbtIo.writeGzipAtomic(w.resolve("level.dat"), levelDat("main"));
        Path nested = Files.createDirectories(w.resolve("dimensions/foo/bar/baz/region"));
        assertThat(WorldGuard.hasStrataData(w)).isFalse();

        Files.write(nested.resolve("r.0.0.strata"), new byte[64]);

        assertThat(WorldGuard.hasStrataData(w)).isTrue();
        Files.delete(nested.resolve("r.0.0.strata"));
        Path deeper = Files.createDirectories(w.resolve("dimensions/a/b/c/d/e/poi"));
        Files.write(deeper.resolve("r.1.1.strata"), new byte[64]);
        assertThat(WorldGuard.hasStrataData(w)).isTrue();
    }

    @Test
    void aDimensionBelowAFolderNamedLikeAStorageFolderCounts(@TempDir Path w) throws IOException {
        // R37: the key ns:poi is legal, and so are ns:entities/a and ns:region/region
        NbtIo.writeGzipAtomic(w.resolve("level.dat"), levelDat("main"));
        for (String place : List.of("ns/poi/region", "ns/entities/a/poi", "ns/region/region/entities")) {
            Path storage = Files.createDirectories(w.resolve("dimensions").resolve(place));
            assertThat(WorldGuard.hasStrataData(w)).as(place).isFalse();
            Path file = Files.write(storage.resolve("r.0.0.strata"), new byte[1]);

            assertThat(WorldGuard.hasStrataData(w)).as(place).isTrue();
            Files.delete(file);
        }
        Path unreadable = w.resolve("dimensions/ns/poi/region");
        try {
            Assumptions.assumeTrue(lockOut(unreadable), "permissions do not apply here");

            assertThatThrownBy(() -> WorldGuard.hasStrataData(w))
                    .as("named like a storage folder: Strata data may be there").isInstanceOf(IOException.class);
        } finally {
            unlock(unreadable);
        }
    }

    @Test
    void aFolderWhoseEntriesCannotBeAskedWhatTheyAreMayHideStrataData(@TempDir Path w) throws IOException {
        NbtIo.writeGzipAtomic(w.resolve("level.dat"), levelDat("main"));
        Files.createDirectories(w.resolve("dimensions/ns/a/region"));
        Files.write(w.resolve("dimensions/ns/a/region/r.0.0.strata"), new byte[1]);
        for (String place : List.of("dimensions/ns/a/region", "dimensions/ns")) {
            Path folder = w.resolve(place);
            try {
                Assumptions.assumeTrue(lockOut(folder), "permissions do not apply here");
                Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString("r--------")); // names only

                assertThatThrownBy(() -> WorldGuard.hasStrataData(w)).as(place).isInstanceOf(IOException.class);
            } finally {
                unlock(folder);
            }
        }
    }

    @Test
    void linksThatLeadBackUpEndTheScan(@TempDir Path w) throws IOException {
        NbtIo.writeGzipAtomic(w.resolve("level.dat"), levelDat("main"));
        Path region = Files.createDirectories(w.resolve("dimensions/ns/a/region"));
        try {
            Files.createSymbolicLink(region.resolve("up"), w.resolve("dimensions"));
            Files.createSymbolicLink(w.resolve("dimensions/ns/again"), w.resolve("dimensions/ns"));
            Files.createSymbolicLink(w.resolve("dimensions/ns/nowhere"), w.resolve("missing"));
            Files.createSymbolicLink(w.resolve("dimensions/ns/itself"), w.resolve("dimensions/ns/itself"));
        } catch (UnsupportedOperationException | IOException e) {
            Assumptions.abort("no symbolic links here");
        }
        assertThat(WorldGuard.hasStrataData(w)).isFalse();

        Files.createDirectories(w.resolve("dimensions/ns/z/region"));
        Files.write(w.resolve("dimensions/ns/z/region/r.0.0.strata"), new byte[1]);
        assertThat(WorldGuard.hasStrataData(w)).isTrue();
    }

    /** Names that sort before and after those of the storage folders, and that a file system lists in any order. */
    private static final List<String> TARGETS = List.of("0", "A", "a_region", "backup_region", "big", "chunks",
            "current", "data", "disk2_region", "ext", "hdd", "live_region", "main", "new_region", "nvme", "old_region",
            "overworld_region", "region.ssd", "z", "zz");

    /** A folder that was already looked at under another name was not looked at as a storage folder. */
    @Test
    void aStorageFolderMayBeALinkToAnyOtherFolder(@TempDir Path dir) throws IOException {
        for (String storage : List.of("region", "entities", "poi")) {
            for (String target : TARGETS) {
                for (String parent : List.of("ns/a", "ns", "", "ns/a/region", "ns/a/" + target)) {
                    String as = storage + " leads to " + parent + "/" + target;
                    Path w = dir.resolve(as.replace('/', '-'));
                    Path disk = Files.createDirectories(w.resolve("dimensions").resolve(parent).resolve(target));
                    Files.createDirectories(w.resolve("dimensions/ns/a"));
                    Path link = w.resolve("dimensions/ns/a").resolve(storage);
                    if (parent.endsWith("region")) {
                        link = Files.createDirectories(w.resolve("dimensions/ns/b")).resolve(storage);
                    }
                    link(link, disk);
                    assertThat(WorldGuard.hasStrataData(w)).as(as).isFalse();

                    Files.write(disk.resolve("r.0.0.strata"), new byte[1]);

                    assertThat(WorldGuard.hasStrataData(w)).as(as).isTrue();
                }
            }
        }
    }

    /** In a storage folder a closed folder is nobody's dimension; where a dimension may be, the same one is. */
    @Test
    void aClosedFolderCountsWhereADimensionMayBeWhateverElseLeadsToIt(@TempDir Path dir) throws IOException {
        for (String target : TARGETS) {
            for (boolean inside : new boolean[] {false, true}) { // the folder itself, or one in it
                Path w = dir.resolve(target + "-" + inside);
                Path folder = Files.createDirectories(w.resolve("dimensions/ns").resolve(target));
                Path region = Files.createDirectories(w.resolve("dimensions/ns/m/region"));
                link(region.resolve("elsewhere"), folder);
                Path closed = inside ? Files.createDirectories(folder.resolve("b")) : folder;
                try {
                    Assumptions.assumeTrue(lockOut(closed), "permissions do not apply here");

                    assertThatThrownBy(() -> WorldGuard.hasStrataData(w)).as(w.toString())
                            .isInstanceOf(IOException.class);
                } finally {
                    unlock(closed);
                }
            }
        }
    }

    private static void link(Path link, Path target) {
        try {
            Files.createSymbolicLink(link, target);
        } catch (UnsupportedOperationException | IOException e) {
            Assumptions.abort("no symbolic links here");
        }
    }

    /** A folder with the name of a region file is not found in a storage folder: that is the price of not asking. */
    @Test
    void regionFilesInAStorageFolderAreToldByTheirNames(@TempDir Path w) throws IOException {
        NbtIo.writeGzipAtomic(w.resolve("level.dat"), levelDat("main"));
        Path region = Files.createDirectories(w.resolve("dimensions/ns/a/region"));
        for (String name : List.of("r.0.0.mca", "c.1.1.mcc", "r.0.0.strata.compact.tmp")) {
            Files.createDirectories(region.resolve(name).resolve("region"));
            Files.write(region.resolve(name).resolve("region/r.0.0.strata"), new byte[1]);
        }
        assertThat(WorldGuard.hasStrataData(w)).isFalse();
    }

    @Test
    void aLevelDatThatWouldFillTheMemoryIsRefused(@TempDir Path w) throws IOException {
        try (DataOutputStream out = new DataOutputStream(
                new GZIPOutputStream(Files.newOutputStream(w.resolve("level.dat"))))) {
            out.writeByte(10); // the root compound, without a name
            out.writeUTF("");
            for (String name : List.of("a", "b", "c", "d")) {
                out.writeByte(12); // 72 MiB of zeros as a long array, about 70 KiB as gzip
                out.writeUTF(name);
                out.writeInt(9 * 1024 * 1024);
                for (int i = 0; i < 72 * 1024 && !name.equals("d"); i++) {
                    out.write(new byte[1024]);
                }
            }
        }

        assertThatThrownBy(() -> WorldGuard.isArmed(w))
                .isInstanceOf(StrataFormatException.class)
                .hasMessageContaining("level.dat")
                .hasMessageContaining("size budget");
        assertThatThrownBy(() -> WorldGuard.arm(w)).isInstanceOf(StrataFormatException.class);
    }

    /** A server reads up to 100 MiB, counted in its own way: a world that it opens must not be refused for its size. */
    @Test
    void aLevelDatThatAServerReadsIsNotTooBig(@TempDir Path w) throws IOException {
        CompoundTag root = levelDat("main");
        root.put("plugins", new LongArrayTag(new long[(100 * 1024 * 1024 - 8192) / Long.BYTES]));
        NbtIo.writeGzipAtomic(w.resolve("level.dat"), root);

        assertThat(WorldGuard.isArmed(w)).isFalse();
    }

    @Test
    void theScanSkipsOtherFoldersInStorageFolders(@TempDir Path w) throws IOException {
        // R37 (B3): region files are not asked what they are (a big world has thousands), and a folder in a storage
        // folder that is not a storage folder itself neither counts nor fails the scan
        NbtIo.writeGzipAtomic(w.resolve("level.dat"), levelDat("main"));
        Path region = Files.createDirectories(w.resolve("dimensions/minecraft/overworld/region"));
        Files.write(region.resolve("r.0.0.mca"), new byte[8192]);
        Path inside = Files.createDirectories(region.resolve("old"));
        Files.write(inside.resolve("r.0.0.strata"), new byte[1]); // not a storage folder of a dimension
        try {
            Assumptions.assumeTrue(lockOut(inside), "permissions do not apply here");

            assertThat(WorldGuard.hasStrataData(w)).isFalse(); // neither walked into nor failed on
        } finally {
            unlock(inside);
        }
        Files.write(region.resolve("r.0.0.strata"), new byte[1]);
        assertThat(WorldGuard.hasStrataData(w)).isTrue();
    }

    @Test
    void anUnreadableFolderAnywhereBelowDimensionsMayHideStrataData(@TempDir Path w) throws IOException {
        NbtIo.writeGzipAtomic(w.resolve("level.dat"), levelDat("main"));
        Path folder = Files.createDirectories(w.resolve("dimensions/foo/bar/baz"));
        try {
            Assumptions.assumeTrue(lockOut(folder), "permissions do not apply here");

            assertThatThrownBy(() -> WorldGuard.hasStrataData(w)).isInstanceOf(IOException.class);
        } finally {
            unlock(folder);
        }
    }

    @Test
    void aStorageFolderItselfCanBeAsked(@TempDir Path w) throws IOException {
        Path region = Files.createDirectories(w.resolve("region"));
        assertThat(WorldGuard.storageFolderHoldsStrataData(region)).isFalse();
        Files.write(region.resolve("r.0.0.strata"), new byte[1]);
        assertThat(WorldGuard.storageFolderHoldsStrataData(region)).isTrue();
        assertThat(WorldGuard.storageFolderHoldsStrataData(w.resolve("missing"))).isFalse();
    }

    private static boolean lockOut(Path folder) throws IOException {
        if (!folder.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            return false;
        }
        Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString("---------"));
        return !Files.isReadable(folder);
    }

    private static void unlock(Path folder) throws IOException {
        Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString("rwx------"));
    }

    @Test
    void hasStrataDataOfAMissingFolderIsAnError(@TempDir Path w) {
        assertThatThrownBy(() -> WorldGuard.hasStrataData(w.resolve("missing"))).isInstanceOf(IOException.class);
    }

    // ---- helpers -------------------------------------------------------------------------------------------------

    /** A level.dat shaped like the one Paper 26.x writes (PrimaryLevelData.setTagData), with every kind of tag. */
    static CompoundTag levelDat(String series) {
        CompoundTag version = new CompoundTag()
                .put("Name", new StringTag("26.3"))
                .put("Id", new IntTag(4750))
                .put("Snapshot", new ByteTag((byte) 0))
                .put("Series", new StringTag(series));
        ListTag brands = new ListTag();
        brands.add(new StringTag("Paper"));
        ListTag history = new ListTag();
        history.add(new IntTag(4671));
        history.add(new IntTag(4750));
        ListTag enabled = new ListTag();
        enabled.add(new StringTag("vanilla"));
        ListTag features = new ListTag();
        features.add(new StringTag("minecraft:vanilla"));
        CompoundTag data = new CompoundTag()
                .put("ServerBrands", brands)
                .put("WasModded", new ByteTag((byte) 0))
                .put("Version", version)
                .put("version_history", history)
                .put("DataVersion", new IntTag(4750))
                .put("GameType", new IntTag(0))
                .put("spawn", new CompoundTag()
                        .put("pos", new IntArrayTag(new int[] {16, 70, -32}))
                        .put("yaw", new FloatTag(0.0f))
                        .put("dimension", new StringTag("minecraft:overworld")))
                .put("Time", new LongTag(123_456))
                .put("LastPlayed", new LongTag(1_800_000_000_000L))
                .put("LevelName", new StringTag("world"))
                .put("version", new IntTag(19133))
                .put("allowCommands", new ByteTag((byte) 0))
                .put("initialized", new ByteTag((byte) 1))
                .put("difficulty_settings", new CompoundTag()
                        .put("difficulty", new StringTag("normal"))
                        .put("hardcore", new ByteTag((byte) 0)))
                .put("DataPacks", new CompoundTag().put("Enabled", enabled).put("Disabled", new ListTag()))
                .put("enabled_features", features)
                .put("seeds", new LongArrayTag(new long[] {12345L, -1L}))
                .put("Bukkit.Version", new StringTag("Paper/26.3-277/26.3-R0.1-SNAPSHOT"));
        return new CompoundTag().put("Data", data);
    }

    private static CompoundTag version(CompoundTag root) {
        return root.getCompound("Data").orElseThrow().getCompound("Version").orElseThrow();
    }

    private static String series(Path file) throws IOException {
        return version(NbtIo.readGzip(file)).getString("Series").orElseThrow();
    }

    private static Map<String, String> record(Path w) throws IOException {
        Properties p = new Properties();
        try (var in = Files.newBufferedReader(w.resolve("strata/guard.properties"))) {
            p.load(in);
        }
        java.util.TreeMap<String, String> map = new java.util.TreeMap<>();
        p.stringPropertyNames().forEach(k -> map.put(k, p.getProperty(k)));
        return map;
    }

    /** Every key path of the tree in document order, e.g. "Data/Version/Series". */
    private static List<String> paths(CompoundTag root) {
        List<String> out = new ArrayList<>();
        collect("", root, out);
        return out;
    }

    private static void collect(String prefix, CompoundTag compound, List<String> out) {
        for (Map.Entry<String, Tag> e : compound.entries().entrySet()) {
            String path = prefix + e.getKey();
            out.add(path);
            if (e.getValue() instanceof CompoundTag child) {
                collect(path + "/", child, out);
            }
        }
    }

    private static List<Path> temporaryFiles(Path w) throws IOException {
        try (Stream<Path> walk = Files.walk(w)) {
            return walk.filter(p -> p.getFileName().toString().endsWith(".tmp")).toList();
        }
    }
}
