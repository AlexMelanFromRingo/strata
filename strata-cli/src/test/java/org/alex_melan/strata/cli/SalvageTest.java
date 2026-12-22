package org.alex_melan.strata.cli;

import static org.alex_melan.strata.cli.ConvertExportTest.NO_SYNC;
import static org.alex_melan.strata.cli.ConvertExportTest.REGION;
import static org.alex_melan.strata.cli.ConvertExportTest.file;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.stream.Stream;
import org.alex_melan.strata.format.FolderSync;
import org.alex_melan.strata.format.anvil.AnvilRegionWriter;
import org.alex_melan.strata.format.codec.ChunkCodec;
import org.alex_melan.strata.format.codec.CodecId;
import org.alex_melan.strata.format.codec.EncodedChunk;
import org.alex_melan.strata.format.container.RegionContainer;
import org.alex_melan.strata.format.guard.WorldGuard;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** {@code strata salvage}: ruling R23. */
class SalvageTest {

    private static final int RECORD_HEADER = 32;

    /** Region (0, 0) with chunks (0,0) to (4,0), then a newer version of (1,0); as a crash leaves it. */
    private static long[] region(Path w) throws IOException {
        TestWorlds.writeLevelDat(w);
        Path strata = file(w, REGION, 0, 0, "strata");
        Files.createDirectories(strata.getParent());
        long[] offsets = new long[6];
        Path image = w.resolve("image");
        try (RegionContainer region = RegionContainer.open(strata, 0, 0, NO_SYNC)) {
            for (int i = 0; i < 6; i++) {
                int x = i == 5 ? 1 : i;
                region.write(x, 0, chunk(i), 1000 + i);
                offsets[i] = region.entry(x, 0).orElseThrow().offset();
            }
            region.flush(); // everything so far is known to be on disk
            Files.copy(strata, image);
        }
        Files.move(image, strata, StandardCopyOption.REPLACE_EXISTING);
        return offsets;
    }

    private static EncodedChunk chunk(int seed) throws IOException {
        byte[] raw = TestWorlds.payload(seed);
        return ChunkCodec.encode(raw, 0, raw.length, CodecId.ZSTD, 3, null);
    }

    private static void flip(Path file, long position) throws IOException {
        try (FileChannel ch = FileChannel.open(file, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            ByteBuffer one = ByteBuffer.allocate(1);
            ch.read(one, position);
            one.put(0, (byte) ~one.get(0));
            ch.write(one.rewind(), position);
        }
    }

    /** Damages the checkpoint and the header of the record at {@code offset}: the region does not open any more. */
    private static byte[] refuseToOpen(Path w, long offset) throws IOException {
        Path strata = file(w, REGION, 0, 0, "strata");
        flip(strata, Files.size(strata) - 5);
        flip(strata, offset + 9);
        assertThatThrownBy(() -> RegionContainer.openReadOnly(strata, 0, 0)).hasMessageContaining("salvage");
        return Files.readAllBytes(strata);
    }

    private static List<Path> quarantined(Path w, String suffix) throws IOException {
        Path quarantine = w.resolve("strata/quarantine");
        if (!Files.exists(quarantine)) {
            return List.of();
        }
        try (Stream<Path> walk = Files.walk(quarantine)) {
            return walk.filter(p -> p.toString().endsWith(suffix)).toList();
        }
    }

    // ---- a world ---------------------------------------------------------------------------------------------------

    @Test
    void aRegionThatDoesNotOpenIsReplacedByItsIntactRecords(@TempDir Path w) throws IOException {
        long[] at = region(w);
        byte[] damaged = refuseToOpen(w, at[3]);
        Path strata = file(w, REGION, 0, 0, "strata");
        Path other = file(w, REGION, 1, 0, "strata");
        try (RegionContainer region = RegionContainer.open(other, 1, 0, NO_SYNC)) {
            region.write(0, 0, chunk(9), 9);
        }
        byte[] intact = Files.readAllBytes(other);

        CliRun dry = CliRun.of("salvage", w);

        assertThat(dry.exit()).as(dry.all()).isEqualTo(1);
        assertThat(dry.out()).contains("4 of its chunks are intact").contains("--apply");
        assertThat(dry.err()).contains("r.0.0.strata: ").contains("at offset " + at[3]);
        assertThat(strata).hasBinaryContent(damaged);
        assertThat(w.resolve("strata")).doesNotExist();
        assertThat(w.resolve("session.lock")).doesNotExist();

        CliRun apply = CliRun.of("salvage", w, "--apply");

        assertThat(apply.exit()).as("something may be lost: " + apply.all()).isEqualTo(1);
        assertThat(apply.err()).contains("at offset " + at[3]);
        try (RegionContainer region = RegionContainer.openReadOnly(strata, 0, 0)) {
            assertThat(region.recoveryWarning()).isEmpty();
            assertThat(region.read(0, 0)).isEqualTo(chunk(0));
            assertThat(region.read(1, 0)).isEqualTo(chunk(5));
            assertThat(region.read(2, 0)).isEqualTo(chunk(2));
            assertThat(region.entry(3, 0)).isEmpty();
            assertThat(region.read(4, 0)).isEqualTo(chunk(4));
            assertThat(region.entry(4, 0).orElseThrow().timestamp()).isEqualTo(1004);
        }
        assertThat(other).hasBinaryContent(intact);
        assertThat(quarantined(w, "r.0.0.strata")).singleElement().satisfies(kept -> {
            assertThat(kept).hasBinaryContent(damaged);
            assertThat(kept.resolveSibling("r.0.0.strata.txt")).content().contains("at offset " + at[3]);
        });
        CliRun verify = CliRun.of("verify", w);
        assertThat(verify.exit()).as(verify.all()).isZero();
        CliRun again = CliRun.of("salvage", w);
        assertThat(again.exit()).as(again.all()).isZero();
        assertThat(again.out()).contains("every .strata file opens");
    }

    @Test
    void everyLostAndRolledBackChunkIsNamed(@TempDir Path w) throws IOException {
        long[] at = region(w);
        Path strata = file(w, REGION, 0, 0, "strata");
        for (int i : new int[] {5, 2, 4}) {
            flip(strata, at[i] + RECORD_HEADER + 20); // the bodies: the headers still say whose they are
        }
        Path mca = file(w, REGION, 0, 0, "mca");
        try (AnvilRegionWriter writer = AnvilRegionWriter.create(mca)) {
            writer.write(2, 0, TestWorlds.payload(77), 1);
        }

        CliRun apply = CliRun.of("salvage", strata, "--apply");

        assertThat(apply.exit()).isEqualTo(1);
        assertThat(apply.err().lines().filter(l -> l.contains("chunk ("))).satisfiesExactlyInAnyOrder(
                l -> assertThat(l).contains("chunk (1,0)", "ROLLED BACK", "1970-01-01T00:16:41Z", "offset " + at[5]),
                l -> assertThat(l).contains("chunk (2,0)", "LOST", "the .mca holds"),
                l -> assertThat(l).contains("chunk (4,0)", "LOST", "anew"));
        try (RegionContainer region = RegionContainer.openReadOnly(strata, 0, 0)) {
            assertThat(region.presentIndexes()).containsExactly(0, 1, 3);
            assertThat(region.read(1, 0)).isEqualTo(chunk(1));
        }
    }

    @Test
    void aRecordWithADamagedHeaderIsRescuedThroughTheCheckpointWithoutAnyLoss(@TempDir Path w) throws IOException {
        long[] at = region(w);
        Path strata = file(w, REGION, 0, 0, "strata");
        flip(strata, at[4] + 9);
        assertThat(CliRun.of("verify", w).exit()).isEqualTo(1);

        CliRun world = CliRun.of("salvage", w);
        assertThat(world.exit()).as("it opens, so it is not salvaged unasked: " + world.all()).isZero();
        CliRun apply = CliRun.of("salvage", strata, "--apply");

        assertThat(apply.exit()).as(apply.all()).isZero();
        assertThat(apply.out()).contains("nothing is lost");
        assertThat(CliRun.of("verify", w).exit()).isZero();
        try (RegionContainer region = RegionContainer.openReadOnly(strata, 0, 0)) {
            assertThat(region.read(4, 0)).isEqualTo(chunk(4));
        }
    }

    /** A copy or a backup that was cut short: what is missing has no name any more, but nobody may miss that. */
    @Test
    void aFileThatWasCutShortStopsEveryCommandAndIsNeverCalledIntact(@TempDir Path dir) throws IOException {
        for (boolean bareHeader : new boolean[] {false, true}) {
            Path w = dir.resolve("bare-" + bareHeader);
            TestWorlds.writeLevelDat(w);
            TestWorlds.writeMca(file(w, REGION, 0, 0, "mca").getParent(), 0, 0, 40, 1, false);
            assertThat(CliRun.of("convert", w).exit()).isZero();
            Path strata = file(w, REGION, 0, 0, "strata");
            byte[] whole = Files.readAllBytes(strata);
            byte[] cut = Arrays.copyOf(whole, bareHeader ? 64 : whole.length / 2);
            Files.write(strata, cut);

            CliRun verify = CliRun.of("verify", w);
            assertThat(verify.exit()).as(verify.all()).isEqualTo(1);
            assertThat(verify.err()).contains("r.0.0.strata", "ends at offset " + cut.length, "strata-cli salvage");
            CliRun export = CliRun.of("export", w);
            assertThat(export.exit()).as(export.all()).isEqualTo(1);
            assertThat(export.err()).contains("ends at offset " + cut.length);
            assertThat(strata).hasBinaryContent(cut);
            assertThat(file(w, REGION, 0, 0, "mca")).doesNotExist();
            assertThat(WorldGuard.isArmed(w)).isTrue();

            for (Object target : List.of(w, strata)) {
                CliRun dry = CliRun.of("salvage", target);
                assertThat(dry.exit()).as(dry.all()).isEqualTo(1);
                assertThat(dry.err()).contains("ends at offset " + cut.length, "cut short");
                assertThat(dry.out()).doesNotContain("nothing to salvage", "nothing is lost");
            }
            CliRun apply = CliRun.of("salvage", w, "--apply");
            assertThat(apply.exit()).as(apply.all()).isEqualTo(1);
            if (bareHeader) {
                assertThat(strata).as("there is nothing to put in its place").hasBinaryContent(cut);
                continue;
            }
            assertThat(quarantined(w, "r.0.0.strata")).singleElement()
                    .satisfies(kept -> assertThat(kept).hasBinaryContent(cut));
            assertThat(quarantined(w, "r.0.0.strata.txt")).singleElement()
                    .satisfies(note -> assertThat(note).content().contains("ends at offset " + cut.length));
            assertThat(CliRun.of("verify", w).exit()).isZero();
        }
    }

    @Test
    void anIntactFileIsLeftAlone(@TempDir Path w) throws IOException {
        region(w);
        Path strata = file(w, REGION, 0, 0, "strata");
        byte[] before = Files.readAllBytes(strata);

        CliRun apply = CliRun.of("salvage", strata, "--apply");

        assertThat(apply.exit()).as(apply.all()).isZero();
        assertThat(apply.out()).contains("nothing to salvage");
        assertThat(strata).hasBinaryContent(before);
        assertThat(quarantined(w, "")).isEmpty();
    }

    @Test
    void aFileWithoutAnyIntactRecordIsLeftAlone(@TempDir Path w) throws IOException {
        region(w);
        Path strata = file(w, REGION, 0, 0, "strata");
        byte[] noise = new byte[9000];
        new Random(4).nextBytes(noise);
        Files.write(strata, noise);

        CliRun apply = CliRun.of("salvage", w, "--apply");

        assertThat(apply.exit()).isEqualTo(1);
        assertThat(apply.err()).contains("r.0.0.strata").contains("nothing was changed").contains("backup");
        assertThat(strata).hasBinaryContent(noise);
        assertThat(quarantined(w, "")).isEmpty();
    }

    /** A file of a newer version of Strata does not open, either, but nothing is wrong with it. */
    @Test
    void aFileOfAnotherRegionOrVersionIsLeftAlone(@TempDir Path w) throws IOException {
        region(w);
        Path misplaced = file(w, REGION, 5, 5, "strata");
        Files.copy(file(w, REGION, 0, 0, "strata"), misplaced);
        byte[] before = Files.readAllBytes(misplaced);

        CliRun apply = CliRun.of("salvage", w, "--apply");

        assertThat(apply.exit()).isEqualTo(1);
        assertThat(apply.err()).contains("r.5.5.strata").contains("belongs to region (0, 0)");
        assertThat(misplaced).hasBinaryContent(before);
        assertThat(quarantined(w, "")).isEmpty();
    }

    // ---- wrong arguments -------------------------------------------------------------------------------------------

    @Test
    void aFileThatIsNoRegionOfAWorldIsAUsageError(@TempDir Path dir) throws IOException {
        Path w = dir.resolve("world");
        region(w);
        Path strata = file(w, REGION, 0, 0, "strata");
        Path outside = Files.copy(strata, dir.resolve("r.0.0.strata"));
        Path elsewhere = Files.copy(strata, w.resolve("r.0.0.strata"));
        Path otherName = Files.copy(strata, strata.resolveSibling("backup.strata"));

        for (Path wrong : List.of(outside, elsewhere, otherName, strata.resolveSibling("r.7.7.strata"), dir)) {
            CliRun run = CliRun.of("salvage", wrong, "--apply");
            assertThat(run.exit()).as("%s: %s", wrong, run.all()).isEqualTo(2);
        }
        assertThat(quarantined(w, "")).isEmpty();
    }

    // ---- interruptions and failures --------------------------------------------------------------------------------

    /** The damaged file is in the quarantine, and the new one complete, before the one replaces the other. */
    @Test
    void theOriginalIsKeptAndTheNewFileProvenBeforeAnythingIsReplaced(@TempDir Path w) throws IOException {
        long[] at = region(w);
        byte[] damaged = refuseToOpen(w, at[3]);
        Path strata = file(w, REGION, 0, 0, "strata");
        List<String> steps = new ArrayList<>();

        CliRun run = CliRun.with(cli -> {
            SalvageCommand salvage = CliRun.command(cli, "salvage", SalvageCommand.class);
            salvage.beforeReplace = tmp -> {
                steps.add("replace");
                assertThat(strata).hasBinaryContent(damaged);
                try (RegionContainer region = RegionContainer.openReadOnly(tmp, 0, 0)) {
                    assertThat(region.presentIndexes()).containsExactly(0, 1, 2, 4);
                    assertThat(quarantined(w, "r.0.0.strata")).singleElement()
                            .satisfies(kept -> assertThat(kept).hasBinaryContent(damaged));
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            };
            salvage.folderSync = folder -> {
                steps.add("folder " + folder.getFileName());
                FolderSync.force(folder);
            };
        }, "salvage", strata, "--apply");

        assertThat(run.err()).doesNotContain("Exception");
        assertThat(steps).containsExactly("replace", "folder region");
    }

    @Test
    void aFailureOnTheWayLeavesTheDamagedFileInPlace(@TempDir Path w) throws IOException {
        long[] at = region(w);
        byte[] damaged = refuseToOpen(w, at[3]);
        Path strata = file(w, REGION, 0, 0, "strata");
        Path leftover = Files.write(strata.resolveSibling("r.0.0.strata.salvage.tmp"), new byte[50]);
        Files.createDirectories(w.resolve("strata"));
        Path blocker = Files.write(w.resolve("strata/quarantine"), new byte[0]);

        CliRun noQuarantine = CliRun.of("salvage", w, "--apply");

        assertThat(noQuarantine.exit()).isEqualTo(1);
        assertThat(strata).hasBinaryContent(damaged);
        assertThat(leftover).doesNotExist();
        Files.delete(blocker);

        CliRun crashed = CliRun.with(cli -> CliRun.command(cli, "salvage", SalvageCommand.class).beforeReplace =
                tmp -> {
                    throw new IllegalStateException("crash");
                }, "salvage", w, "--apply");

        assertThat(crashed.exit()).isEqualTo(1);
        assertThat(strata).hasBinaryContent(damaged);
        assertThat(leftover).doesNotExist();

        CliRun changed = CliRun.with(cli -> CliRun.command(cli, "salvage", SalvageCommand.class).beforeReplace =
                tmp -> {
                    try {
                        Files.write(strata, new byte[1], StandardOpenOption.APPEND);
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                }, "salvage", w, "--apply");

        assertThat(changed.exit()).isEqualTo(1);
        assertThat(changed.err()).contains("changed while");
        assertThat(Files.size(strata)).isEqualTo(damaged.length + 1L);

        CliRun unforced = CliRun.with(cli -> CliRun.command(cli, "salvage", SalvageCommand.class).folderSync =
                folder -> {
                    throw new IOException("Input/output error");
                }, "salvage", w, "--apply");

        assertThat(unforced.exit()).isEqualTo(1);
        assertThat(unforced.err()).contains("Input/output error").contains("strata/quarantine/");
    }
}
