package org.alex_melan.strata.cli;

import static java.nio.file.StandardOpenOption.READ;
import static java.nio.file.StandardOpenOption.WRITE;
import static org.alex_melan.strata.cli.ConvertExportTest.file;
import static org.alex_melan.strata.cli.ConvertExportTest.glob;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;
import org.alex_melan.strata.cli.TestWorlds.Chunk;
import org.alex_melan.strata.format.anvil.AnvilRegionReader;
import org.alex_melan.strata.format.codec.ChunkCodec;
import org.alex_melan.strata.format.codec.CodecId;
import org.alex_melan.strata.format.container.RegionContainer;
import org.alex_melan.strata.format.nbt.ArrayTags.IntArrayTag;
import org.alex_melan.strata.format.nbt.CompoundTag;
import org.alex_melan.strata.format.nbt.NbtIo;
import org.alex_melan.strata.format.nbt.NumericTags.IntTag;
import org.alex_melan.strata.format.nbt.NumericTags.LongTag;
import org.alex_melan.strata.format.nbt.StringTag;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * An {@code .mca} whose header points a slot at another chunk's sectors (ruling R24): the reader locates the chunks by
 * reading the whole file, and no command may take the header's word for what the region holds.
 */
class DamagedHeaderTest {

    private static final String REGION = TestWorlds.OVERWORLD + "/region";
    private static final String KEY = REGION + "/r.-1.0.mca#";

    private final TreeMap<String, Chunk> recorded = new TreeMap<>();
    private Path mca;
    private int first;
    private int second;
    private int last;
    private boolean backwards;

    /** The world, its chunks as they are, and three slots of region (-1, 0). */
    private void world(Path w) throws IOException {
        TestWorlds.synthetic(w);
        recorded.putAll(TestWorlds.allRawChunks(w));
        mca = file(w, REGION, -1, 0, "mca");
        try (AnvilRegionReader reader = AnvilRegionReader.open(mca)) {
            int[] present = reader.presentIndexes().toArray();
            first = present[0];
            second = present[1];
            last = present[present.length - 1];
        }
        if (backwards) { // the slot that shows the damage comes after the one that is not listed
            int swap = first;
            first = last;
            last = swap;
        }
    }

    private static int entry(Path mca, int index) throws IOException {
        try (FileChannel channel = FileChannel.open(mca, READ)) {
            ByteBuffer entry = ByteBuffer.allocate(4);
            channel.read(entry, 4L * index);
            return entry.getInt(0);
        }
    }

    private static void setEntry(Path mca, int index, int value) throws IOException {
        try (FileChannel channel = FileChannel.open(mca, WRITE)) {
            channel.write(ByteBuffer.allocate(4).putInt(0, value), 4L * index);
        }
    }

    /** The first chunk's slot leads to the last chunk's sectors, and the last chunk's slot is empty: no overlap. */
    private void loseTheLastSlot() throws IOException {
        setEntry(mca, first, entry(mca, last));
        setEntry(mca, last, 0);
    }

    private static void wipeSectorsOf(Path mca, int entry) throws IOException {
        try (FileChannel channel = FileChannel.open(mca, WRITE)) {
            channel.write(ByteBuffer.allocate((entry & 0xFF) * 4096), (long) (entry >>> 8) * 4096);
        }
    }

    private static String slot(int index) {
        return "(" + (index & 31) + ", " + (index >> 5) + ")";
    }

    private static String key(int index) {
        return KEY + (index & 31) + "," + (index >> 5);
    }

    // ---- convert ---------------------------------------------------------------------------------------------------

    @Test
    void convertReadsChunksWhoseSlotsShareSectorsFromWhereTheyAre(@TempDir Path w) throws IOException {
        world(w);
        setEntry(mca, first, entry(mca, second));

        CliRun convert = CliRun.of("convert", w);

        assertThat(convert.exit()).as(convert.all()).isZero();
        assertThat(convert.err()).containsOnlyOnce("is damaged").contains("r.-1.0.mca").contains("share sectors");
        assertThat(CliRun.of("export", w).exit()).isZero();
        assertThat(TestWorlds.allRawChunks(w)).isEqualTo(recorded);
    }

    @Test
    void convertKeepsAChunkThatOnlyTheSectorsStillHold(@TempDir Path dir) throws IOException {
        convertKeepsTheUnlistedChunk(dir.resolve("forwards"));
        backwards = true;
        recorded.clear();
        convertKeepsTheUnlistedChunk(dir.resolve("backwards"));
    }

    private void convertKeepsTheUnlistedChunk(Path w) throws IOException {
        world(w);
        loseTheLastSlot(); // noticed only when the first chunk is read; until then the last one does not exist

        CliRun convert = CliRun.of("convert", w);

        assertThat(convert.exit()).as(convert.all()).isZero();
        assertThat(convert.err()).containsOnlyOnce("is damaged").contains("not listed in the header")
                .contains(slot(last));
        assertThat(CliRun.of("export", w).exit()).isZero();
        assertThat(TestWorlds.allRawChunks(w)).isEqualTo(recorded);
    }

    @Test
    void aStrataThatCoversEveryListedChunkDoesNotCoverTheUnlistedOne(@TempDir Path dir) throws IOException {
        coversEveryListedChunk(dir.resolve("forwards"));
        backwards = true;
        recorded.clear();
        coversEveryListedChunk(dir.resolve("backwards"));
    }

    private void coversEveryListedChunk(Path w) throws IOException {
        world(w);
        loseTheLastSlot();
        Path strata = file(w, REGION, -1, 0, "strata");
        byte[] newer = TestWorlds.payload(5);
        try (RegionContainer container = RegionContainer.open(strata, -1, 0, ConvertExportTest.NO_SYNC)) {
            for (String key : recorded.keySet()) {
                if (key.startsWith(KEY) && !key.equals(key(last))) {
                    String[] xz = key.substring(KEY.length()).split(",");
                    container.write(Integer.parseInt(xz[0]), Integer.parseInt(xz[1]),
                            ChunkCodec.encode(newer, 0, newer.length, CodecId.ZSTD, 3, null), 1_800_000_000);
                    recorded.put(key, new Chunk(1_800_000_000, newer));
                }
            }
        }

        CliRun convert = CliRun.of("convert", w);

        assertThat(convert.exit()).as(convert.all()).isZero();
        assertThat(mca).doesNotExist();
        assertThat(CliRun.of("export", w).exit()).isZero();
        assertThat(TestWorlds.allRawChunks(w)).isEqualTo(recorded);
    }

    @Test
    void aChunkThatIsNowhereStopsItsRegionAndNothingIsChanged(@TempDir Path w) throws IOException {
        world(w);
        wipeSectorsOf(mca, entry(mca, first));
        setEntry(mca, first, entry(mca, second));
        byte[] before = Files.readAllBytes(mca);

        CliRun convert = CliRun.of("convert", w);

        assertThat(convert.exit()).as(convert.all()).isEqualTo(1);
        assertThat(convert.err()).contains("error: " + REGION + "/r.-1.0.mca chunk (" + (first & 31) + ","
                + (first >> 5) + "): ").contains("no data of this chunk was found in the whole file");
        assertThat(mca).hasBinaryContent(before);
        assertThat(file(w, REGION, -1, 0, "strata")).doesNotExist();
        assertThat(glob(w, ".tmp")).isEmpty();
    }

    @Test
    void anMccBesideADamagedHeaderThatDoesNotLeadToItIsNotThrownAway(@TempDir Path w) throws IOException {
        world(w);
        setEntry(mca, first, entry(mca, second));
        // A version of the last chunk that cannot be read, while the file has one that can: which one is newer?
        Path mcc = mca.resolveSibling("c." + (-32 + (last & 31)) + "." + (last >> 5) + ".mcc");
        Files.write(mcc, new byte[] {1, 2, 3});

        CliRun convert = CliRun.of("convert", w);

        assertThat(convert.exit()).as(convert.all()).isEqualTo(1);
        assertThat(convert.err()).contains(String.valueOf(mcc.getFileName())).contains("nothing was changed");
        assertThat(mcc).exists();
        assertThat(mca).exists();
    }

    // ---- export, verify, stats, train-dict -------------------------------------------------------------------------

    @Test
    void exportReplacesADamagedHeaderEvenIfTheFileHoldsEveryChunk(@TempDir Path w) throws IOException {
        world(w);
        assertThat(CliRun.of("convert", "--keep-original", w).exit()).isZero();
        loseTheLastSlot();
        Path strata = file(w, REGION, -1, 0, "strata");
        assertThat(strata).exists();

        CliRun export = CliRun.of("export", w);

        assertThat(export.exit()).as(export.all()).isZero();
        assertThat(strata).doesNotExist();
        assertThat(entry(mca, last)).as("the header is sound again").isNotZero();
        try (AnvilRegionReader reader = AnvilRegionReader.open(mca)) {
            reader.presentIndexes().forEach(i -> assertThat(reader.has(i & 31, i >> 5)).isTrue());
            assertThat(reader.readRaw(first & 31, first >> 5)).isEqualTo(recorded.get(key(first)).bytes());
            assertThat(reader.headerWarning()).isEmpty();
        }
        assertThat(TestWorlds.allRawChunks(w)).isEqualTo(recorded);
    }

    @Test
    void exportMergesWithWhatTheSectorsHold(@TempDir Path w) throws IOException {
        world(w);
        loseTheLastSlot();
        byte[] newer = TestWorlds.payload(5);
        try (RegionContainer container =
                RegionContainer.open(file(w, REGION, -1, 0, "strata"), -1, 0, ConvertExportTest.NO_SYNC)) {
            container.write(second & 31, second >> 5, ChunkCodec.encode(newer, 0, newer.length, CodecId.ZSTD, 3, null),
                    1_800_000_000);
        }
        recorded.put(key(second), new Chunk(1_800_000_000, newer));

        CliRun export = CliRun.of("export", w);

        assertThat(export.exit()).as(export.all()).isZero();
        assertThat(TestWorlds.allRawChunks(w)).isEqualTo(recorded);
    }

    @Test
    void verifyCountsAndReadsTheChunksThatTheHeaderDoesNotList(@TempDir Path w) throws IOException {
        world(w);
        assertThat(CliRun.of("convert", w).exit()).isZero();
        CliRun sound = CliRun.of("verify", w);
        assertThat(CliRun.of("export", "--region", "region:-1,0", w).exit()).isZero();
        loseTheLastSlot();
        try (RegionContainer container =
                RegionContainer.open(file(w, REGION, -1, 0, "strata"), -1, 0, ConvertExportTest.NO_SYNC)) {
            Chunk same = recorded.get(key(second));
            container.write(second & 31, second >> 5,
                    ChunkCodec.encode(same.bytes(), 0, same.bytes().length, CodecId.ZSTD, 3, null), same.timestamp());
        }

        CliRun verify = CliRun.of("verify", w);

        assertThat(verify.exit()).as(verify.all()).isZero();
        assertThat(verify.out()).as("the same number of chunks").isEqualTo(sound.out());
        assertThat(verify.err()).containsOnlyOnce("is damaged");
        CliRun stats = CliRun.of("stats", w);
        assertThat(stats.exit()).as(stats.all()).isZero();
    }

    @Test
    void trainDictReadsARegionWithADamagedHeader(@TempDir Path w) throws IOException {
        world(w);
        loseTheLastSlot();

        CliRun train = CliRun.of("train-dict", w, "--type", "region", "--size", "8192");

        assertThat(train.exit()).as(train.all()).isZero();
        assertThat(train.err()).containsOnlyOnce("is damaged").doesNotContain("could not be read");
    }

    // ---- what a damaged header must not change: data that is damaged, deleted or older ------------------------------

    /** The data of a chunk that names its position, with a text to tell versions apart. */
    private static byte[] data(String type, int x, long lastUpdate, String what) throws IOException {
        CompoundTag root = new CompoundTag().put("DataVersion", new IntTag(4671));
        if (type.equals("region")) {
            root.put("xPos", new IntTag(x)).put("zPos", new IntTag(0)).put("LastUpdate", new LongTag(lastUpdate));
        } else {
            root.put("Position", new IntArrayTag(new int[] {x, 0}));
        }
        root.put("what", new StringTag(what));
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        NbtIo.writeNamedRoot(new DataOutputStream(bytes), "", root);
        return bytes.toByteArray();
    }

    /**
     * r.0.0.mca with chunks 0 and 1, and chunk 2 in up to two versions: an old one in sector 4, to which no entry
     * leads, and the current one in sector 5. With {@code damagedHeader} the entry of chunk 0 leads to chunk 1.
     */
    private Path handMade(Path w, String type, byte @Nullable [] old, byte @Nullable [] current, int time,
            boolean damagedHeader) throws IOException {
        TestWorlds.writeLevelDat(w);
        ByteBuffer file = ByteBuffer.allocate(6 * 4096);
        byte[][] chunks = {data(type, 0, 200, "a"), data(type, 1, 200, "b"), old, current};
        for (int i = 0; i < chunks.length; i++) {
            byte[] chunk = chunks[i];
            if (chunk != null) {
                byte[] stream = i == 3 ? chunk : TestWorlds.compress(2, chunk);
                file.position((2 + i) * 4096).putInt(stream.length + 1).put((byte) 2).put(stream);
            }
        }
        file.putInt(0, (damagedHeader ? 3 : 2) << 8 | 1).putInt(4, 3 << 8 | 1);
        file.putInt(8, current == null ? 0 : 5 << 8 | 1);
        file.putInt(4096, 1000).putInt(4100, 1000).putInt(4104, time);
        Path path = file(w, TestWorlds.OVERWORLD + "/" + type, 0, 0, "mca");
        Files.createDirectories(path.getParent());
        return Files.write(path, file.array());
    }

    private static List<Path> quarantined(Path w, String name) throws IOException {
        Path quarantine = w.resolve("strata/quarantine");
        if (!Files.exists(quarantine)) {
            return List.of();
        }
        try (Stream<Path> walk = Files.walk(quarantine)) {
            return walk.filter(p -> p.endsWith(name)).toList();
        }
    }

    @Test
    void aDamagedChunkStopsConvertAndExportWhateverTheHeaderOfAnotherSaysAboutIt(@TempDir Path dir)
            throws IOException {
        for (String type : List.of("region", "entities")) {
            for (boolean damagedHeader : new boolean[] {false, true}) {
                Path w = dir.resolve(type + "-" + damagedHeader);
                byte[] current = TestWorlds.compress(2, data(type, 2, 200, "current"));
                current[40] ^= 1;
                Path file = handMade(w, type, data(type, 2, 100, "old"), current, 2000, damagedHeader);
                byte[] before = Files.readAllBytes(file);

                CliRun convert = CliRun.of("convert", w);

                assertThat(convert.exit()).as(convert.all()).isEqualTo(1);
                assertThat(convert.err()).contains("chunk (2,0)");
                assertThat(file).hasBinaryContent(before);
                assertThat(glob(w, ".strata")).isEmpty();

                byte[] raw = data(type, 5, 300, "from Strata");
                try (RegionContainer region = RegionContainer.open(file.resolveSibling("r.0.0.strata"), 0, 0,
                        ConvertExportTest.NO_SYNC)) {
                    region.write(5, 0, ChunkCodec.encode(raw, 0, raw.length, CodecId.ZSTD, 3, null), 3000);
                }
                assertThat(CliRun.of("verify", w).exit()).isEqualTo(1);
                CliRun export = CliRun.of("export", w);
                assertThat(export.exit()).as(export.all()).isEqualTo(1);
                assertThat(file).hasBinaryContent(before);
                assertThat(file.resolveSibling("r.0.0.strata")).exists();
            }
        }
    }

    /** An older copy that claims to be newer, or what is left of a deleted chunk: every decision can be undone. */
    @Test
    void whatIsReadThroughADamagedHeaderIsKeptInTheQuarantine(@TempDir Path dir) throws IOException {
        for (String type : List.of("region", "entities")) {
            for (boolean deleted : new boolean[] {false, true}) {
                String as = type + ", deleted " + deleted;
                Path w = dir.resolve(type + "-" + deleted);
                byte[] old = data(type, 2, 900, "old");
                byte[] current = data(type, 2, 50, "current");
                Path file = handMade(w, type, old, deleted ? null : TestWorlds.compress(2, current), 2000, true);
                byte[] before = Files.readAllBytes(file);
                ByteBuffer.wrap(before).position(3 * 4096).putInt(1).put((byte) (2 | 128)); // chunk 1 is external
                Files.write(file, before);
                Path mcc = Files.write(file.resolveSibling("c.1.0.mcc"),
                        TestWorlds.compress(2, data(type, 1, 200, "b")));

                CliRun convert = CliRun.of("convert", w);

                assertThat(convert.exit()).as(as + convert.all()).isZero();
                assertThat(file).doesNotExist();
                assertThat(mcc).doesNotExist();
                assertThat(convert.out()).contains("info: ").contains("its header is damaged; copied to")
                        .contains("strata/quarantine/convert-");
                String path = TestWorlds.OVERWORLD + "/" + type + "/r.0.0.mca";
                assertThat(quarantined(w, path)).singleElement()
                        .satisfies(copy -> assertThat(copy).hasBinaryContent(before));
                assertThat(quarantined(w, "c.1.0.mcc")).hasSize(1);
                assertThat(quarantined(w, path + ".txt")).singleElement()
                        .satisfies(note -> assertThat(note).content().contains("share sectors"));

                byte[] want = !deleted ? current : type.equals("region") ? old : null;
                CliRun export = CliRun.of("export", w);
                assertThat(export.exit()).as(as + export.all()).isZero();
                Chunk have = TestWorlds.allRawChunks(w).get(path + "#2,0");
                assertThat(have == null ? null : have.bytes()).as(as).isEqualTo(want);
            }
        }
    }

    @Test
    void exportKeepsACopyOfTheDamagedHeaderThatItReplaces(@TempDir Path w) throws IOException {
        world(w);
        assertThat(CliRun.of("convert", "--keep-original", w).exit()).isZero();
        assertThat(w.resolve("strata/quarantine")).as("the header is sound").doesNotExist();
        loseTheLastSlot();
        byte[] before = Files.readAllBytes(mca);

        CliRun convert = CliRun.of("convert", "--keep-original", w);
        assertThat(convert.exit()).as(convert.all()).isZero();
        assertThat(w.resolve("strata/quarantine")).as("the original stays").doesNotExist();
        CliRun export = CliRun.of("export", w);

        assertThat(export.exit()).as(export.all()).isZero();
        assertThat(export.out()).contains("its header is damaged; copied to");
        assertThat(quarantined(w, REGION + "/r.-1.0.mca")).singleElement()
                .satisfies(copy -> assertThat(copy).hasBinaryContent(before));
        assertThat(mca).exists();
    }

    /** Whatever single slot of the header is damaged, no chunk disappears without a word. */
    @Test
    void noDamagedSlotLosesAChunkSilently(@TempDir Path dir) throws IOException {
        for (int k = 0; k < 6; k++) {
            Path w = dir.resolve("w" + k);
            recorded.clear();
            world(w);
            int sectors = Math.toIntExact(Files.size(mca) / 4096);
            setEntry(mca, first, (2 + k * (sectors - 2) / 6) << 8 | 1);

            CliRun convert = CliRun.of("convert", w);

            if (convert.exit() == 0) {
                assertThat(CliRun.of("export", w).exit()).isZero();
                Map<String, Chunk> now = TestWorlds.allRawChunks(w);
                assertThat(now).as(convert.all()).isEqualTo(recorded);
            } else {
                assertThat(mca).as(convert.all()).exists();
            }
        }
    }
}
