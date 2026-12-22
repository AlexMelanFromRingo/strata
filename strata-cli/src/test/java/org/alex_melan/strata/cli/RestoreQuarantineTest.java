package org.alex_melan.strata.cli;

import static org.alex_melan.strata.cli.ConvertExportTest.NO_SYNC;
import static org.alex_melan.strata.cli.ConvertExportTest.REGION;
import static org.alex_melan.strata.cli.ConvertExportTest.file;
import static org.assertj.core.api.Assertions.assertThat;

import com.github.luben.zstd.ZstdDictTrainer;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.stream.Stream;
import org.alex_melan.strata.format.StorageType;
import org.alex_melan.strata.format.codec.ChunkCodec;
import org.alex_melan.strata.format.codec.CodecId;
import org.alex_melan.strata.format.codec.EncodedChunk;
import org.alex_melan.strata.format.codec.ZstdDictionary;
import org.alex_melan.strata.format.container.ChunkEntry;
import org.alex_melan.strata.format.container.RegionContainer;
import org.alex_melan.strata.format.dict.DictionaryStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** {@code strata restore-quarantine}: ruling R31. */
class RestoreQuarantineTest {

    private static final int X = 4;
    private static final int Z = 2;
    private static final int INDEX = Z * 32 + X;
    private static final int OLD = 1_700_000_000;
    private static final int NEW = 1_700_009_999;
    private static final int RECORD_HEADER = 32;
    private static final String REC = "region-r.0.0-68-1700005000.rec";

    private static byte[] payload(long seed, String storage) throws IOException {
        return TestWorlds.payload(seed, storage, X, Z);
    }

    private static EncodedChunk zstd(byte[] raw) {
        return ChunkCodec.encode(raw, 0, raw.length, CodecId.ZSTD, 3, null);
    }

    /** Region (0, 0) of the overworld with {@code first} in the slot and a neighbour. */
    private static Path region(Path w, String folder, EncodedChunk first) throws IOException {
        TestWorlds.writeLevelDat(w);
        Path strata = file(w, folder, 0, 0, "strata");
        Files.createDirectories(strata.getParent());
        try (RegionContainer region = RegionContainer.open(strata, 0, 0, NO_SYNC)) {
            region.write(X, Z, first, OLD);
            region.write(X + 1, Z, zstd(TestWorlds.payload(5)), OLD);
        }
        return strata;
    }

    /**
     * Copies the slot's record to the quarantine exactly as {@code Quarantine.save} of the plugin does, and then writes
     * what the server generated anew.
     */
    private static Path quarantineAndOverwrite(Path w, Path strata, String storage, byte[] regenerated)
            throws IOException {
        Path rec = w.resolve("strata/quarantine").resolve(storage + "-r.0.0-" + INDEX + "-1700005000.rec");
        Files.createDirectories(rec.getParent());
        try (RegionContainer region = RegionContainer.open(strata, 0, 0, NO_SYNC)) {
            ChunkEntry e = region.entry(X, Z).orElseThrow();
            byte[] all = Files.readAllBytes(strata);
            Files.write(rec, Arrays.copyOfRange(all, (int) e.offset(),
                    (int) e.offset() + RECORD_HEADER + e.bodyLength()));
            Files.writeString(rec.resolveSibling(rec.getFileName().toString().replace(".rec", ".txt")), """
                    Strata quarantine: the stored data of one chunk could not be read and was about to be replaced.
                    file: %s
                    storage: %s
                    chunk: local (4, 2) in region r.0.0, index 68, world chunk (4, 2)
                    record: offset %d, %d bytes (32-byte header + %d-byte body)
                    codec: ZSTD, dictionary: none, raw length: %d, written at: %s
                    reason: Missing zstd dictionary
                    quarantined: 2023-11-14T23:36:40Z, before the overwrite of the slot
                    The .rec file holds the raw container record exactly as it was on disk.
                    """.formatted(strata.toAbsolutePath(), storage, e.offset(), e.bodyLength() + 32, e.bodyLength(),
                    e.rawLength(), Instant.ofEpochSecond(e.timestamp())));
            region.write(X, Z, zstd(regenerated), NEW);
        }
        return rec;
    }

    private static byte[] stored(Path w, Path strata, int x) throws IOException {
        try (RegionContainer region = RegionContainer.openReadOnly(strata, 0, 0)) {
            assertThat(region.recoveryWarning()).isEmpty();
            return ChunkCodec.decode(region.read(x, Z), DictionaryStore.forWorld(w));
        }
    }

    private static int timestamp(Path strata) throws IOException {
        try (RegionContainer region = RegionContainer.openReadOnly(strata, 0, 0)) {
            return region.entry(X, Z).orElseThrow().timestamp();
        }
    }

    private static List<Path> records(Path w) throws IOException {
        try (Stream<Path> files = Files.list(w.resolve("strata/quarantine"))) {
            return files.filter(p -> p.toString().endsWith(".rec")).sorted().toList();
        }
    }

    // ---- the case it is for: a dictionary that was missing for a while ---------------------------------------------

    @Test
    void aRecordComesBackOnceItsDictionaryDoesAndWhatItReplacesIsKept(@TempDir Path w) throws IOException {
        ZstdDictionary dictionary = trained();
        DictionaryStore.forWorld(w).install(StorageType.CHUNK, dictionary, false);
        byte[] lost = payload(1, "region");
        byte[] regenerated = payload(2, "region");
        Path strata = region(w, REGION, ChunkCodec.encode(lost, 0, lost.length, CodecId.ZSTD, 3, dictionary));
        Path rec = quarantineAndOverwrite(w, strata, "region", regenerated);
        Path dicts = w.resolve("strata/dicts");
        Path away = Files.move(dicts, w.resolve("away"));
        byte[] before = Files.readAllBytes(strata);

        CliRun without = CliRun.of("restore-quarantine", w);
        assertThat(without.exit()).as(without.all()).isZero();
        assertThat(without.out()).contains(REC).contains("cannot be restored").contains("ictionary");
        CliRun refused = CliRun.of("restore-quarantine", w, REC, "--apply");
        assertThat(refused.exit()).as(refused.all()).isEqualTo(1);
        assertThat(refused.err()).contains(REC).contains("ictionary");
        assertThat(strata).hasBinaryContent(before);
        assertThat(records(w)).containsExactly(rec);
        if (Files.exists(dicts)) {
            Disk.deleteTree(dicts); // the bundled ones
        }
        Files.move(away, dicts);

        CliRun list = CliRun.of("restore-quarantine", w);
        assertThat(list.exit()).as(list.all()).isZero();
        assertThat(list.out()).contains(REC).contains(REGION + "/r.0.0.strata chunk (4,2)")
                .contains("can be restored").contains("2023-11-14T22:13:20Z").contains("--apply");
        assertThat(strata).hasBinaryContent(before);

        CliRun apply = CliRun.of("restore-quarantine", w, REC, "--apply");
        assertThat(apply.exit()).as(apply.all()).isZero();
        assertThat(stored(w, strata, X)).isEqualTo(lost);
        assertThat(timestamp(strata)).isEqualTo(OLD);
        assertThat(stored(w, strata, X + 1)).isEqualTo(TestWorlds.payload(5));
        assertThat(CliRun.of("verify", w).exit()).isZero();

        // The regenerated chunk is a record of its own now, and can come back the same way.
        List<Path> kept = new ArrayList<>(records(w));
        assertThat(kept).contains(rec).hasSize(2);
        kept.remove(rec);
        assertThat(apply.out()).contains(kept.get(0).getFileName().toString());
        CliRun relist = CliRun.of("restore-quarantine", w);
        assertThat(relist.out().lines().filter(l -> l.contains(REC))).singleElement().asString()
                .contains("holds it already");
        CliRun undo = CliRun.of("restore-quarantine", w, kept.get(0), "--apply");
        assertThat(undo.exit()).as(undo.all()).isZero();
        assertThat(stored(w, strata, X)).isEqualTo(regenerated);
        assertThat(timestamp(strata)).isEqualTo(NEW);
    }

    private static ZstdDictionary trained() throws IOException {
        List<byte[]> samples = new ArrayList<>();
        for (int i = 0; i < 300; i++) {
            samples.add(payload(1000 + i, "region"));
        }
        ZstdDictTrainer trainer = new ZstdDictTrainer(4_000_000, 16 * 1024);
        samples.forEach(trainer::addSample);
        return ZstdDictionary.fromBytes(trainer.trainSamples());
    }

    @Test
    void recordsOfEntitiesAndPoiComeBackToo(@TempDir Path w) throws IOException {
        for (String storage : List.of("entities", "poi")) {
            byte[] lost = payload(1, storage);
            Path strata = region(w, TestWorlds.OVERWORLD + "/" + storage, zstd(lost));
            Path rec = quarantineAndOverwrite(w, strata, storage, payload(2, storage));
            String wrongSlot = storage + "-r.0.0-69-1700005000";
            Files.copy(rec, rec.resolveSibling(wrongSlot + ".rec"));
            Files.copy(rec.resolveSibling(rec.getFileName().toString().replace(".rec", ".txt")),
                    rec.resolveSibling(wrongSlot + ".txt"));

            CliRun wrong = CliRun.of("restore-quarantine", w, wrongSlot + ".rec", "--apply");
            assertThat(wrong.exit()).as("POI data does not name its chunk: " + wrong.all()).isEqualTo(1);
            assertThat(stored(w, strata, X + 1)).isEqualTo(TestWorlds.payload(5));
            CliRun apply = CliRun.of("restore-quarantine", w, rec, "--apply");

            assertThat(apply.exit()).as(apply.all()).isZero();
            assertThat(stored(w, strata, X)).isEqualTo(lost);
        }
    }

    @Test
    void aSlotThatIsDeletedOrEmptyByNowIsFilledAgain(@TempDir Path w) throws IOException {
        byte[] lost = payload(1, "region");
        Path strata = region(w, REGION, zstd(lost));
        Path rec = quarantineAndOverwrite(w, strata, "region", payload(2, "region"));
        try (RegionContainer region = RegionContainer.open(strata, 0, 0, NO_SYNC)) {
            region.delete(X, Z, NEW);
        }

        CliRun apply = CliRun.of("restore-quarantine", w, rec, "--apply");

        assertThat(apply.exit()).as(apply.all()).isZero();
        assertThat(stored(w, strata, X)).isEqualTo(lost);
        assertThat(records(w)).as("a deletion is nothing to keep").containsExactly(rec);
    }

    // ---- damage ----------------------------------------------------------------------------------------------------

    private static void flip(Path file, int at) throws IOException {
        byte[] bytes = Files.readAllBytes(file);
        bytes[at] ^= 0x55;
        Files.write(file, bytes);
    }

    @Test
    void aRecordWithADamagedBodyIsRefusedAndOneWithADamagedHeaderIsNot(@TempDir Path w) throws IOException {
        byte[] lost = payload(1, "region");
        Path strata = region(w, REGION, zstd(lost));
        Path rec = quarantineAndOverwrite(w, strata, "region", payload(2, "region"));
        byte[] intact = Files.readAllBytes(rec);
        byte[] before = Files.readAllBytes(strata);

        flip(rec, RECORD_HEADER + 300);
        CliRun damaged = CliRun.of("restore-quarantine", w, rec, "--apply");
        assertThat(damaged.exit()).as(damaged.all()).isEqualTo(1);
        Files.write(rec, Arrays.copyOf(intact, intact.length - 9));
        CliRun cut = CliRun.of("restore-quarantine", w, rec, "--apply");
        assertThat(cut.exit()).as(cut.all()).isEqualTo(1);
        assertThat(strata).hasBinaryContent(before);
        assertThat(records(w)).hasSize(1);

        Files.write(rec, intact);
        flip(rec, 13); // the timestamp in the header: the .txt has it, too, and the body proves itself
        CliRun apply = CliRun.of("restore-quarantine", w, rec, "--apply");
        assertThat(apply.exit()).as(apply.all()).isZero();
        assertThat(stored(w, strata, X)).isEqualTo(lost);
        assertThat(timestamp(strata)).isEqualTo(OLD);
    }

    @Test
    void aRecordThatIsNotWhatItsNameSaysIsRefused(@TempDir Path w) throws IOException {
        Path strata = region(w, REGION, zstd(payload(1, "region")));
        Path rec = quarantineAndOverwrite(w, strata, "region", payload(2, "region"));
        byte[] before = Files.readAllBytes(strata);
        Path quarantine = rec.getParent();
        String text = Files.readString(quarantine.resolve(REC.replace(".rec", ".txt")));

        // another slot than the record's own, another region than the chunk's own, no name, no description
        for (String name : List.of("region-r.0.0-69-1700005000", "region-r.1.0-68-1700005000", "something")) {
            Files.copy(rec, quarantine.resolve(name + ".rec"));
            Files.writeString(quarantine.resolve(name + ".txt"), text.replace("r.0.0.strata",
                    name.contains("r.1.0") ? "r.1.0.strata" : "r.0.0.strata"));
        }
        try (RegionContainer region = RegionContainer.open(file(w, REGION, 1, 0, "strata"), 1, 0, NO_SYNC)) {
            region.write(0, 0, zstd(TestWorlds.payload(3)), 1);
        }
        Files.copy(rec, quarantine.resolve("region-r.0.0-68-1700005001.rec"));

        for (String name : List.of("region-r.0.0-69-1700005000.rec", "region-r.1.0-68-1700005000.rec",
                "something.rec", "region-r.0.0-68-1700005001.rec", "region-r.0.0-68-1.rec")) {
            CliRun run = CliRun.of("restore-quarantine", w, name, "--apply");
            assertThat(run.exit()).as(run.all()).isEqualTo(1);
            assertThat(run.err()).contains(name);
        }
        assertThat(strata).hasBinaryContent(before);
        CliRun list = CliRun.of("restore-quarantine", w);
        assertThat(list.exit()).as(list.all()).isZero();
        assertThat(list.out().lines().filter(l -> l.contains("cannot be restored"))).hasSize(4);
        assertThat(list.out().lines().filter(l -> l.contains("can be restored"))).hasSize(1);
    }

    // ---- where it belongs ------------------------------------------------------------------------------------------

    @Test
    void aWorldThatWasMovedIsFoundAgainButNeverAnotherDimension(@TempDir Path dir) throws IOException {
        Path w = dir.resolve("world");
        byte[] lost = payload(1, "region");
        Path strata = region(w, REGION, zstd(lost));
        Path rec = quarantineAndOverwrite(w, strata, "region", payload(2, "region"));
        Path legacy = region(w, "region", zstd(payload(7, "region")));
        byte[] untouched = Files.readAllBytes(legacy);
        Path moved = Files.move(w, dir.resolve("moved"));
        Path txt = moved.resolve("strata/quarantine").resolve(REC.replace(".rec", ".txt"));
        String text = Files.readString(txt);

        Files.writeString(txt, text.replace(Path.of("minecraft/overworld").toString(), Path.of("mod/gone").toString()));
        CliRun gone = CliRun.of("restore-quarantine", moved, REC, "--apply");
        assertThat(gone.exit()).as(gone.all()).isEqualTo(1);
        assertThat(gone.err()).contains("dimensions/mod/gone/region");

        Files.writeString(txt, text);
        CliRun apply = CliRun.of("restore-quarantine", moved, REC, "--apply");
        assertThat(apply.exit()).as(apply.all()).isZero();
        assertThat(stored(moved, file(moved, REGION, 0, 0, "strata"), X)).isEqualTo(lost);
        assertThat(file(moved, "region", 0, 0, "strata")).hasBinaryContent(untouched);
        assertThat(rec).doesNotExist();
    }

    @Test
    void aRegionThatIsNotInStrataFormOrIsDamagedIsLeftAlone(@TempDir Path w) throws IOException {
        Path strata = region(w, REGION, zstd(payload(1, "region")));
        quarantineAndOverwrite(w, strata, "region", payload(2, "region"));
        byte[] intact = Files.readAllBytes(strata);
        byte[] damaged = intact.clone();
        damaged[30] ^= 1; // the file header

        Files.write(strata, damaged);
        CliRun damagedRun = CliRun.of("restore-quarantine", w, REC, "--apply");
        assertThat(damagedRun.exit()).as(damagedRun.all()).isEqualTo(1);
        assertThat(damagedRun.err()).contains("salvage");
        assertThat(strata).hasBinaryContent(damaged);

        Files.delete(strata);
        CliRun none = CliRun.of("restore-quarantine", w, REC, "--apply");
        assertThat(none.exit()).as(none.all()).isEqualTo(1);
        assertThat(none.err()).contains("convert");
        assertThat(strata).doesNotExist();
    }

    // ---- arguments -------------------------------------------------------------------------------------------------

    @Test
    void recordsToWriteAreNamedOneByOneAndOnlyOnePerChunk(@TempDir Path w) throws IOException {
        Path strata = region(w, REGION, zstd(payload(1, "region")));
        CliRun empty = CliRun.of("restore-quarantine", w);
        assertThat(empty.exit()).as(empty.all()).isZero();
        assertThat(empty.out()).contains("Nothing");
        Path rec = quarantineAndOverwrite(w, strata, "region", payload(2, "region"));
        Path twin = rec.resolveSibling("region-r.0.0-68-1700005000-2.rec");
        Files.copy(rec, twin);
        Files.copy(rec.resolveSibling(REC.replace(".rec", ".txt")),
                twin.resolveSibling("region-r.0.0-68-1700005000-2.txt"));
        byte[] before = Files.readAllBytes(strata);

        assertThat(CliRun.of("restore-quarantine", w, "--apply").exit()).as("which?").isEqualTo(2);
        CliRun both = CliRun.of("restore-quarantine", w, REC, twin, "--apply");
        assertThat(both.exit()).as(both.all()).isEqualTo(1);
        assertThat(both.err()).contains("same chunk");
        assertThat(strata).hasBinaryContent(before);
        assertThat(records(w)).hasSize(2);
    }

    // ---- failures on the way ---------------------------------------------------------------------------------------

    @Test
    void theCurrentChunkIsInTheQuarantineBeforeTheRegionChanges(@TempDir Path w) throws IOException {
        byte[] lost = payload(1, "region");
        Path strata = region(w, REGION, zstd(lost));
        quarantineAndOverwrite(w, strata, "region", payload(2, "region"));
        byte[] before = Files.readAllBytes(strata);

        CliRun unforced = CliRun.with(cli -> CliRun.command(cli, "restore-quarantine", RestoreQuarantineCommand.class)
                .sync = file -> {
                    throw new IOException("Input/output error");
                }, "restore-quarantine", w, REC, "--apply");
        assertThat(unforced.exit()).as(unforced.all()).isEqualTo(1);
        assertThat(unforced.err()).contains("Input/output error");
        assertThat(strata).hasBinaryContent(before);

        List<Path> seen = new ArrayList<>();
        CliRun crashed = CliRun.with(cli -> CliRun.command(cli, "restore-quarantine", RestoreQuarantineCommand.class)
                .beforeWrite = saved -> {
                    seen.add(saved);
                    throw new IllegalStateException("crash");
                }, "restore-quarantine", w, REC, "--apply");
        assertThat(crashed.exit()).as(crashed.all()).isEqualTo(1);
        assertThat(strata).hasBinaryContent(before);
        assertThat(seen).singleElement().satisfies(saved -> assertThat(Files.size(saved)).isPositive());
        CliRun list = CliRun.of("restore-quarantine", w);
        assertThat(list.out().lines().filter(l -> l.contains(seen.get(0).getFileName().toString())))
                .singleElement().asString().contains("holds it already");

        assertThat(CliRun.of("restore-quarantine", w, REC, "--apply").exit()).isZero();
        assertThat(stored(w, strata, X)).isEqualTo(lost);
    }

    /** A record the plugin copied and then failed to replace: the slot still has the unreadable version. */
    @Test
    void anUnreadableRecordInTheSlotIsKeptByteForByte(@TempDir Path w) throws IOException {
        byte[] lost = payload(1, "region");
        Path strata = region(w, REGION, zstd(lost));
        quarantineAndOverwrite(w, strata, "region", payload(2, "region"));
        long offset;
        try (RegionContainer region = RegionContainer.openReadOnly(strata, 0, 0)) {
            offset = region.entry(X, Z).orElseThrow().offset();
        }
        flip(strata, (int) offset + RECORD_HEADER + new Random(1).nextInt(200));
        byte[] all = Files.readAllBytes(strata);

        CliRun apply = CliRun.of("restore-quarantine", w, REC, "--apply");

        assertThat(apply.exit()).as(apply.all()).isZero();
        assertThat(stored(w, strata, X)).isEqualTo(lost);
        Path kept = records(w).stream().filter(p -> !p.endsWith(REC)).findFirst().orElseThrow();
        byte[] image = Files.readAllBytes(kept);
        assertThat(image).isEqualTo(Arrays.copyOfRange(all, (int) offset, (int) offset + image.length));
    }
}
