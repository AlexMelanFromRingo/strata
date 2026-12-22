package org.alex_melan.strata.format.codec.dense;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.luben.zstd.Zstd;
import java.io.DataInputStream;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.alex_melan.strata.format.StrataFormatException;
import org.alex_melan.strata.format.codec.dense.TestChunks.Notation;
import org.alex_melan.strata.format.codec.dense.TestChunks.Shape;
import org.alex_melan.strata.format.nbt.ArrayTags.ByteArrayTag;
import org.alex_melan.strata.format.nbt.ArrayTags.IntArrayTag;
import org.alex_melan.strata.format.nbt.ArrayTags.LongArrayTag;
import org.alex_melan.strata.format.nbt.CompoundTag;
import org.alex_melan.strata.format.nbt.ListTag;
import org.alex_melan.strata.format.nbt.NbtEquality;
import org.alex_melan.strata.format.nbt.NumericTags.ByteTag;
import org.alex_melan.strata.format.nbt.NumericTags.DoubleTag;
import org.alex_melan.strata.format.nbt.NumericTags.FloatTag;
import org.alex_melan.strata.format.nbt.NumericTags.IntTag;
import org.alex_melan.strata.format.nbt.NumericTags.LongTag;
import org.alex_melan.strata.format.nbt.NumericTags.ShortTag;
import org.alex_melan.strata.format.nbt.StringTag;
import org.alex_melan.strata.format.nbt.Tag;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;

class DenseCodecTest {

    private static DenseModel model;

    @BeforeAll
    static void loadModel() throws StrataFormatException {
        model = DenseModels.newest();
    }

    /** Encodes, decodes, compares; returns the body. */
    private static byte[] roundTrip(CompoundTag root) throws StrataFormatException {
        byte[] raw = TestChunks.bytes(root);
        byte[] body = DenseCodec.encode(raw, model, TestChunks.WORLD_SEED);
        assertThat(body).as("the codec accepts the chunk").isNotNull();
        byte[] decoded = DenseCodec.decode(body, raw.length, model);
        assertThat(NbtEquality.semanticEquals(TestChunks.parse(decoded), root)).as("same content").isTrue();
        return body;
    }

    static Stream<Shape> shapes() {
        List<Shape> shapes = new ArrayList<>();
        for (Notation notation : Notation.values()) {
            for (boolean light : new boolean[] {true, false}) {
                for (boolean strangers : new boolean[] {true, false}) {
                    shapes.add(new Shape(-4, 24, notation, light, true, strangers));
                    shapes.add(new Shape(0, 8, notation, light, false, strangers));
                }
            }
        }
        shapes.add(new Shape(-128, 1, Notation.CLASSIC, false, true, false));
        shapes.add(new Shape(-20, 100, Notation.SHORT, true, true, false));
        return shapes.stream();
    }

    @ParameterizedTest
    @MethodSource("shapes")
    void roundTripsChunksOfEveryShape(Shape shape) throws StrataFormatException {
        for (int seed = 0; seed < 5; seed++) {
            roundTrip(TestChunks.chunk(seed, shape));
        }
    }

    @Test
    void isMuchSmallerThanZstd() throws StrataFormatException {
        long dense = 0;
        long zstd = 0;
        for (int seed = 0; seed < 20; seed++) {
            CompoundTag chunk = TestChunks.chunk(seed, Shape.OVERWORLD);
            dense += roundTrip(chunk).length;
            zstd += Zstd.compress(TestChunks.bytes(chunk), 19).length;
        }
        assertThat(dense).isLessThan(zstd / 2);
    }

    @Test
    void theWorldSeedExplainsBedrockAndDeepslate() {
        byte[] raw = TestChunks.bytes(TestChunks.chunk(1, Shape.OVERWORLD));
        byte[] right = DenseCodec.encode(raw, model, TestChunks.WORLD_SEED);
        byte[] wrong = DenseCodec.encode(raw, model, TestChunks.WORLD_SEED + 1);
        byte[] none = DenseCodec.encode(raw, model, null);
        assertThat(right.length).isLessThan(none.length - 200);
        assertThat(wrong).as("a seed that explains nothing is not stored").isEqualTo(none);
    }

    static Stream<Arguments> unusualChunks() {
        List<Arguments> list = new ArrayList<>();
        class Cases {
            void add(String name, Consumer<CompoundTag> change) {
                list.add(Arguments.of(name, change));
            }
        }
        Cases cases = new Cases();
        cases.add("no sections", c -> c.remove("sections"));
        cases.add("empty list of sections", c -> c.put("sections", new ListTag(Tag.TYPE_COMPOUND)));
        cases.add("sections of another type", c -> c.put("sections", new IntTag(5)));
        cases.add("sections as a list of strings", c -> c.put("sections", new ListTag().add(new StringTag("a"))));
        cases.add("sections as a compound", c -> c.put("sections", new CompoundTag().put("[]", new CompoundTag()
                .put("Y", new ByteTag((byte) 0)).put("block_states", new CompoundTag()))));
        // The path of this key has the same hash as the path of a section.
        cases.add("a key that collides with the sections", c -> c.put("block_entities", new ListTag().add(
                new CompoundTag().put("Items", new ListTag().add(new CompoundTag().put("components", new CompoundTag()
                        .put("minecraft:custom_data", new CompoundTag().put("AEJR[GCS", new CompoundTag()
                                .put("block_states", new CompoundTag()).put("SkyLight", new IntTag(1))))))))));
        cases.add("sections upside down", c -> {
            List<Tag> sections = new ArrayList<>(((ListTag) c.get("sections")).elements());
            Collections.reverse(sections);
            replaceSections(c, sections);
        });
        cases.add("a section missing in the middle", c -> {
            List<Tag> sections = new ArrayList<>(((ListTag) c.get("sections")).elements());
            sections.remove(3);
            replaceSections(c, sections);
        });
        cases.add("the same section twice", c -> {
            List<Tag> sections = new ArrayList<>(((ListTag) c.get("sections")).elements());
            sections.add(sections.get(2));
            replaceSections(c, sections);
        });
        cases.add("a section without a height", c -> section(c, 2).remove("Y"));
        cases.add("a height that is an int", c -> section(c, 2).put("Y", new IntTag(-3)));
        cases.add("no blocks in one section", c -> section(c, 2).remove("block_states"));
        cases.add("no blocks in the lowest section", c -> section(c, 1).remove("block_states"));
        cases.add("no biomes in one section", c -> section(c, 2).remove("biomes"));
        cases.add("another field in a section", c -> section(c, 2).put("extra", new StringTag("field")));
        cases.add("another field in block_states", c -> blocks(c, 2).put("extra", new ByteTag((byte) 1)));
        cases.add("an empty palette", c -> section(c, 2)
                .put("block_states", new CompoundTag().put("palette", new ListTag(Tag.TYPE_COMPOUND))));
        cases.add("data for a palette of one", c -> section(c, 2).put(
                "block_states", TestChunks.paletted(List.of("minecraft:stone"), new int[4096], Notation.CLASSIC)
                        .put("data", new LongArrayTag(new long[256]))));
        cases.add("data that is too short", c -> blocks(c, 2).put("data", new LongArrayTag(new long[255])));
        cases.add("indexes beyond the palette", c -> {
            blocks(c, 2).put("data", new LongArrayTag(filled(256, -1)));
        });
        cases.add("palette entries that no cell uses", c -> section(c, 2).put("block_states", TestChunks.paletted(
                List.of("minecraft:stone", "minecraft:dirt", "somemod:x[a=b]", "minecraft:granite"), alternate(0, 1),
                Notation.CLASSIC)));
        cases.add("several unknown states in unusual palettes", c -> {
            section(c, 1).put("block_states", TestChunks.paletted(
                    List.of("somemod:unused", "somemod:b", "somemod:a", "minecraft:stone"), alternate(2, 1),
                    Notation.CLASSIC));
            section(c, 2).put("block_states", TestChunks.paletted(
                    List.of("somemod:c", "somemod:unused", "somemod:b", "somemod:d"), alternate(3, 0),
                    Notation.CLASSIC));
        });
        cases.add("a palette in another order", c -> section(c, 2).put("block_states", TestChunks.paletted(
                List.of("minecraft:stone", "minecraft:dirt", "minecraft:granite"), alternate(2, 0), Notation.CLASSIC)));
        cases.add("a state twice in the palette", c -> section(c, 2).put("block_states", TestChunks.paletted(
                List.of("minecraft:stone", "minecraft:stone"), alternate(0, 1), Notation.CLASSIC)));
        cases.add("notations mixed in one palette", c -> ((ListTag) blocks(c, 2).get("palette"))
                .add(TestChunks.entry("minecraft:oak_log[axis=x]", Notation.LONG)));
        cases.add("a state with a property too few", c -> ((ListTag) blocks(c, 2).get("palette"))
                .add(TestChunks.entry("minecraft:oak_stairs[facing=east]", Notation.CLASSIC)));
        cases.add("a state with an unknown property value", c -> ((ListTag) blocks(c, 2).get("palette"))
                .add(TestChunks.entry("minecraft:oak_log[axis=q]", Notation.CLASSIC)));
        cases.add("a palette of numbers", c -> blocks(c, 2).put("palette", new ListTag().add(new IntTag(1))));
        cases.add("a full palette", c -> {
            List<String> palette = new ArrayList<>();
            int[] indexes = new int[4096];
            for (int i = 0; i < 4096; i++) {
                palette.add("somemod:block_" + i);
                indexes[i] = i;
            }
            section(c, 2).put("block_states", TestChunks.paletted(palette, indexes, Notation.CLASSIC));
        });
        cases.add("a biome twice in the palette", c -> section(c, 2).put("biomes", new CompoundTag()
                .put("palette", new ListTag().add(new StringTag("a:b")).add(new StringTag("a:b")))
                .put("data", new LongArrayTag(new long[] {5}))));
        cases.add("a biome that no cell uses", c -> section(c, 2).put("biomes", new CompoundTag()
                .put("palette", new ListTag().add(new StringTag("a:b")).add(new StringTag("a:c")))
                .put("data", new LongArrayTag(new long[] {0}))));
        cases.add("64 biomes", c -> {
            ListTag palette = new ListTag();
            int[] indexes = new int[64];
            for (int i = 0; i < 64; i++) {
                palette.add(new StringTag("pack:biome_" + i));
                indexes[i] = 63 - i;
            }
            section(c, 2).put("biomes", new CompoundTag()
                    .put("palette", palette)
                    .put("data", new LongArrayTag(TestChunks.pack(indexes, 6))));
        });
        cases.add("light of the wrong length", c -> section(c, 2).put("SkyLight", new ByteArrayTag(new byte[2047])));
        cases.add("random light", c -> {
            byte[] light = new byte[2048];
            new Random(3).nextBytes(light);
            section(c, 2).put("SkyLight", new ByteArrayTag(light)).put("BlockLight", new ByteArrayTag(light.clone()));
        });
        cases.add("light far above the blocks", c -> ((ListTag) c.get("sections")).add(new CompoundTag()
                .put("Y", new ByteTag((byte) 100))
                .put("SkyLight", new ByteArrayTag(new byte[2048]))));
        cases.add("random height maps", c -> {
            int[] heights = new Random(4).ints(256, 0, 512).toArray();
            c.put("Heightmaps", new CompoundTag()
                    .put("WORLD_SURFACE", new LongArrayTag(TestChunks.pack(heights, 9)))
                    .put("SOMETHING_ELSE", new LongArrayTag(TestChunks.pack(heights, 9)))
                    .put("TOO_SHORT", new LongArrayTag(new long[36]))
                    .put("STRAY_BITS", new LongArrayTag(filled(37, -1)))
                    .put("NOT_AN_ARRAY", new StringTag("x")));
        });
        cases.add("post processing beyond a section", c -> c.put("PostProcessing", new ListTag().add(new ListTag()
                .add(new ShortTag((short) -1))
                .add(new ShortTag((short) 5000)))));
        cases.add("ticks that are no list", c -> c.put("block_ticks", new IntArrayTag(new int[] {1, 2, 3})));
        cases.add("coordinates of another type", c -> c.put("xPos", new StringTag("7")).put("zPos", new LongTag(7)));
        cases.add("extreme numbers", c -> c.put("extreme", new CompoundTag()
                .put("a", new LongTag(Long.MIN_VALUE)).put("b", new LongTag(Long.MAX_VALUE))
                .put("c", new IntTag(Integer.MIN_VALUE)).put("d", new LongTag(-1))
                .put("e", new FloatTag(Float.intBitsToFloat(0x7FC12345))).put("f", new DoubleTag(-0.0))
                .put("g", new DoubleTag(Double.NEGATIVE_INFINITY))
                .put("h", new LongArrayTag(new long[] {Long.MIN_VALUE, Long.MAX_VALUE, 0, -1}))
                .put("i", new IntArrayTag(new int[] {Integer.MAX_VALUE, Integer.MIN_VALUE, 0}))));
        cases.add("every type of number, twice", c -> {
            ListTag numbers = new ListTag();
            for (int i = 0; i < 2; i++) {
                numbers.add(new CompoundTag().put("b", new ByteTag((byte) -3)).put("s", new ShortTag((short) (300 + i)))
                        .put("i", new IntTag(70_000 + i)).put("l", new LongTag(1L << 40 | i))
                        .put("f", new FloatTag(1.5f + i)).put("d", new DoubleTag(64.0625 + i))
                        .put("text", new StringTag("said twice")).put("spelled", new StringTag("Zażółć " + i))
                        .put("bytes", new ByteArrayTag(new byte[] {1, 1, 2, 3, 5, 8}))
                        .put("ints", new IntArrayTag(new int[] {-5, -5, 1 << 20}))
                        .put("longs", new LongArrayTag(new long[] {7, 8, 9})));
            }
            c.put("numbers", numbers);
        });
        cases.add("empty names and lists", c -> c.put("", new CompoundTag()
                .put("", new StringTag("")).put("list", new ListTag()).put("bytes", new ListTag(Tag.TYPE_BYTE))
                .put("array", new ByteArrayTag(new byte[0]))));
        cases.add("a text that looks like the end mark", c -> c.put("text", new StringTag(NbtCoder.END)));
        cases.add("a long string", c -> c.put("text", new StringTag("Привет, мир! ".repeat(2500))));
        cases.add("a warehouse", c -> {
            Random rnd = new Random(8);
            ListTag chests = new ListTag();
            for (int i = 0; i < 3000; i++) {
                chests.add(new CompoundTag().put("id", new StringTag("minecraft:item_" + rnd.nextInt(5000)))
                        .put("n", new LongTag(rnd.nextLong())));
            }
            c.put("block_entities", chests).put("block_ticks", new ByteArrayTag(new byte[40_000]));
        });
        cases.add("many small fields", c -> {
            Random rnd = new Random(9);
            for (int i = 0; i < 30; i++) {
                c.put("field" + i, new ByteArrayTag(randomBytes(rnd, 500)));
            }
        });
        cases.add("deep nesting", c -> {
            Tag inner = new IntTag(1);
            for (int i = 0; i < 250; i++) {
                inner = new CompoundTag().put("k", new ListTag().add(inner));
            }
            c.put("deep", inner);
        });
        return list.stream();
    }

    private static long[] filled(int length, long value) {
        long[] longs = new long[length];
        Arrays.fill(longs, value);
        return longs;
    }

    private static byte[] randomBytes(Random rnd, int length) {
        byte[] bytes = new byte[length];
        rnd.nextBytes(bytes);
        return bytes;
    }

    private static int[] alternate(int a, int b) {
        int[] indexes = new int[4096];
        for (int i = 0; i < indexes.length; i++) {
            indexes[i] = i % 7 < 3 ? a : b;
        }
        return indexes;
    }

    private static void replaceSections(CompoundTag chunk, List<Tag> sections) {
        ListTag list = new ListTag();
        sections.forEach(list::add);
        chunk.put("sections", list);
    }

    private static CompoundTag section(CompoundTag chunk, int index) {
        return (CompoundTag) ((ListTag) chunk.get("sections")).get(index);
    }

    private static CompoundTag blocks(CompoundTag chunk, int section) {
        return (CompoundTag) section(chunk, section).get("block_states");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("unusualChunks")
    void roundTripsUnusualChunks(String name, Consumer<CompoundTag> change) throws StrataFormatException {
        CompoundTag chunk = TestChunks.chunk(7, Shape.SMALL);
        change.accept(chunk);
        roundTrip(chunk);
    }

    @Test
    void roundTripsDataThatIsNoChunk() throws StrataFormatException {
        roundTrip(new CompoundTag());
        CompoundTag entity = new CompoundTag().put("id", new StringTag("minecraft:cow"));
        roundTrip(new CompoundTag().put("Entities", new ListTag().add(entity)));
    }

    @Test
    void refusesWhatItCannotGiveBack() {
        CompoundTag chunk = TestChunks.chunk(7, Shape.SMALL);
        byte[] raw = TestChunks.bytes(chunk);
        assertThat(DenseCodec.encode(TestChunks.bytes("name", chunk), model, null)).as("a named root").isNull();
        assertThat(DenseCodec.encode(Arrays.copyOf(raw, raw.length + 1), model, null)).as("a byte after it").isNull();
        assertThat(DenseCodec.encode(Arrays.copyOf(raw, raw.length - 1), model, null)).as("cut off").isNull();
        assertThat(DenseCodec.encode(new byte[0], model, null)).as("nothing").isNull();
        chunk.put(NbtCoder.END, new StringTag("x"));
        assertThat(DenseCodec.encode(TestChunks.bytes(chunk), model, null)).as("the end mark as a key").isNull();
    }

    @Test
    void randomlyChangedChunksRoundTripOrAreRefused() throws StrataFormatException {
        Random rnd = new Random(11);
        int accepted = 0;
        for (int i = 0; i < 300; i++) {
            byte[] raw = TestChunks.bytes(TestChunks.chunk(i, Shape.SMALL));
            for (int k = 1 + rnd.nextInt(4); k > 0; k--) {
                raw[rnd.nextInt(raw.length)] = (byte) rnd.nextInt(256);
            }
            byte[] body = DenseCodec.encode(raw, model, TestChunks.WORLD_SEED);
            if (body != null) {
                byte[] decoded = DenseCodec.decode(body, raw.length, model);
                assertThat(NbtEquality.semanticEquals(TestChunks.parse(decoded), TestChunks.parse(raw))).isTrue();
                accepted++;
            }
        }
        assertThat(accepted).as("a changed byte mostly leaves valid NBT").isGreaterThan(150);
    }

    @Test
    void damagedBodiesAreNoticed() throws StrataFormatException {
        CompoundTag chunk = TestChunks.chunk(5, Shape.SMALL);
        chunk.put("big", new ByteArrayTag(new byte[30_000]));
        byte[] raw = TestChunks.bytes(chunk);
        byte[] body = DenseCodec.encode(raw, model, TestChunks.WORLD_SEED);
        Random rnd = new Random(6);
        long start = System.nanoTime();
        int noticed = 0;
        for (int i = 0; i < 1500; i++) {
            byte[] damaged = body.clone();
            int at = i < body.length ? i : rnd.nextInt(body.length);
            damaged[at] ^= (byte) (1 + rnd.nextInt(255));
            if (i % 10 == 9) {
                damaged = Arrays.copyOf(damaged, rnd.nextInt(damaged.length));
            }
            try {
                byte[] decoded = DenseCodec.decode(damaged, raw.length, model);
                // A change in the last bits of the arithmetic code or in a zstd frame's header may not matter.
                assertThat(NbtEquality.semanticEquals(TestChunks.parse(decoded), chunk)).isTrue();
            } catch (StrataFormatException e) {
                noticed++;
            }
        }
        assertThat(noticed).isGreaterThan(1450);
        assertThat(Duration.ofNanos(System.nanoTime() - start)).as("no damage makes it run away")
                .isLessThan(Duration.ofMinutes(1));
    }

    @Test
    void aWrongLengthIsNoticed() throws StrataFormatException {
        byte[] raw = TestChunks.bytes(TestChunks.chunk(5, Shape.SMALL));
        byte[] body = DenseCodec.encode(raw, model, null);
        for (int length : new int[] {0, 1, raw.length - 1, raw.length + 1, Integer.MAX_VALUE}) {
            assertThatThrownBy(() -> DenseCodec.decode(body, length, model)).isInstanceOf(StrataFormatException.class);
        }
        assertThatThrownBy(() -> DenseCodec.decode(new byte[0], 10, model)).isInstanceOf(StrataFormatException.class);
    }

    /**
     * Chunks that an earlier build encoded with a bundled model must stay readable for ever. If this fails after a
     * change, the change broke the format: chunks in people's worlds would be lost. The checksum inside each body
     * proves that the content is right. The model's id says nothing about changes of the code; only this test does.
     *
     * <p>Two files for each model: chunks of generated worlds ({@code DenseTool golden} in {@code docs/research/dense}
     * writes the file) and unusual ones ({@link GoldenChunks}).
     */
    @ParameterizedTest
    @CsvSource({"golden, 2917df01, 30", "golden-unusual, 2917df01, 125"})
    void readsWhatEarlierBuildsWrote(String file, String id, int chunks) throws IOException {
        DenseModel old = DenseModels.byId(Integer.parseUnsignedInt(id, 16));
        try (DataInputStream in = new DataInputStream(
                DenseCodecTest.class.getResourceAsStream(file + "-" + id + ".bin"))) {
            int n = in.readInt();
            assertThat(n).isEqualTo(chunks);
            for (int i = 0; i < n; i++) {
                int rawLength = in.readInt();
                byte[] body = in.readNBytes(in.readInt());
                assertThat(DenseCodec.decode(body, rawLength, old)).as("chunk %d", i).hasSize(rawLength);
            }
            assertThat(in.read()).isEqualTo(-1);
        }
    }

    /** What a workspace still holds from other chunks must not show in the result, not even with less luck. */
    @Test
    void decodesInAnyWorkspace() throws StrataFormatException {
        Workspace used = new Workspace(model);
        List<CompoundTag> chunks = new ArrayList<>();
        shapes().forEach(shape -> chunks.add(TestChunks.chunk(20, shape)));
        for (CompoundTag chunk : chunks) {
            byte[] raw = TestChunks.bytes(chunk);
            byte[] body = DenseCodec.encode(raw, model, TestChunks.WORLD_SEED);
            byte[] fresh = DenseCodec.decode(body, raw.length, model, new Workspace(model));
            assertThat(DenseCodec.decode(body, raw.length, model, used)).as("after another chunk").isEqualTo(fresh);
            used.scramble();
            assertThat(DenseCodec.decode(body, raw.length, model, used)).as("after garbage").isEqualTo(fresh);
        }
    }

    /** One chunk must not keep the recompressing thread, which cannot be interrupted, busy for minutes. */
    @Test
    void encodingTakesABoundedTime() {
        long start = System.nanoTime();
        for (int fields : new int[] {1000, 30_000}) {
            CompoundTag chunk = TestChunks.chunk(3, Shape.SMALL);
            for (int i = 0; i < fields; i++) {
                chunk.put("field" + i, new ByteArrayTag(randomBytes(new Random(i), 30)));
            }
            DenseCodec.encode(TestChunks.bytes(chunk), model, null); // whether it can is not the question
        }
        CompoundTag warehouse = TestChunks.chunk(3, Shape.SMALL);
        Random rnd = new Random(8);
        ListTag chests = new ListTag();
        for (int i = 0; i < 60_000; i++) {
            chests.add(new CompoundTag().put("id", new StringTag("minecraft:item_" + rnd.nextInt(5000)))
                    .put("CustomName", new StringTag("Предмет №" + rnd.nextInt())).put("n", new IntTag(i)));
        }
        warehouse.put("block_entities", chests);
        byte[] raw = TestChunks.bytes(warehouse);
        assertThat(DenseCodec.encode(raw, model, null)).as("%d bytes of NBT", raw.length).isNotNull();
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(60));

        warehouse.put("too much", new ByteArrayTag(new byte[16 << 20]));
        assertThat(DenseCodec.encode(TestChunks.bytes(warehouse), model, null)).isNull();
    }

    @Test
    void theResultDependsOnNothingButTheInput() throws Exception {
        List<byte[]> raws = new ArrayList<>();
        List<byte[]> alone = new ArrayList<>();
        for (int seed = 0; seed < 40; seed++) {
            Shape shape = seed % 3 == 0 ? Shape.SMALL : Shape.OVERWORLD;
            raws.add(TestChunks.bytes(TestChunks.chunk(seed, shape)));
            // A model without used workspaces.
            alone.add(DenseCodec.encode(raws.get(seed), DenseModel.load(model.toBytes()), TestChunks.WORLD_SEED));
        }
        try (ExecutorService pool = Executors.newFixedThreadPool(8)) {
            List<Future<byte[]>> together = new ArrayList<>();
            for (int i = 0; i < 400; i++) {
                byte[] raw = raws.get(i * 7 % raws.size());
                together.add(pool.submit(() -> DenseCodec.encode(raw, model, TestChunks.WORLD_SEED)));
            }
            for (int i = 0; i < 400; i++) {
                assertThat(together.get(i).get()).isEqualTo(alone.get(i * 7 % raws.size()));
            }
        }
    }
}
