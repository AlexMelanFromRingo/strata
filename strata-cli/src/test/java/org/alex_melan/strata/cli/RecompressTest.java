package org.alex_melan.strata.cli;

import static java.nio.file.StandardOpenOption.READ;
import static java.nio.file.StandardOpenOption.WRITE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.TreeMap;
import org.alex_melan.strata.cli.TestWorlds.Chunk;
import org.alex_melan.strata.format.StrataFormatException;
import org.alex_melan.strata.format.codec.ChunkCodec;
import org.alex_melan.strata.format.codec.CodecId;
import org.alex_melan.strata.format.codec.EncodedChunk;
import org.alex_melan.strata.format.container.ChunkEntry;
import org.alex_melan.strata.format.container.ContainerOptions;
import org.alex_melan.strata.format.container.RegionContainer;
import org.alex_melan.strata.format.dict.DictionaryStore;
import org.alex_melan.strata.format.nbt.CompoundTag;
import org.alex_melan.strata.format.nbt.NbtEquality;
import org.alex_melan.strata.format.nbt.NbtIo;
import org.alex_melan.strata.format.nbt.NumericTags.LongTag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

class RecompressTest {

    private static final String REGION = TestWorlds.OVERWORLD + "/region";

    private static CompoundTag nbt(byte[] raw) throws IOException {
        return NbtIo.readNamedRoot(new DataInputStream(new ByteArrayInputStream(raw)));
    }

    /** Exports the world and compares it with the chunks it was made from: same slots and times, same content. */
    private static void assertExports(Path w, Map<String, Chunk> expected) throws IOException {
        CliRun export = CliRun.of("export", w);
        assertThat(export.exit()).as(export.all()).isZero();
        TreeMap<String, Chunk> actual = TestWorlds.allRawChunks(w);
        assertThat(actual.keySet()).isEqualTo(expected.keySet());
        for (Map.Entry<String, Chunk> chunk : expected.entrySet()) {
            Chunk now = actual.get(chunk.getKey());
            assertThat(now.timestamp()).as(chunk.getKey()).isEqualTo(chunk.getValue().timestamp());
            if (!now.equals(chunk.getValue())) { // the dense codec may have put the keys in another order
                assertThat(NbtEquality.semanticEquals(nbt(now.bytes()), nbt(chunk.getValue().bytes())))
                        .as(chunk.getKey())
                        .isTrue();
            }
        }
    }

    private static Map<CodecId, Integer> codecs(Path strata, int x, int z) throws IOException {
        Map<CodecId, Integer> codecs = new TreeMap<>();
        try (RegionContainer container = RegionContainer.openReadOnly(strata, x, z)) {
            for (int index : container.presentIndexes().toArray()) {
                ChunkEntry entry = container.entry(index & 31, index >> 5).orElseThrow();
                codecs.merge(entry.codec(), 1, Integer::sum);
            }
        }
        return codecs;
    }

    @Test
    void recompressKeepsEveryChunk(@TempDir Path w) throws IOException {
        TestWorlds.withTerrain(w);
        Map<String, Chunk> recorded = TestWorlds.allRawChunks(w);
        CliRun convert = CliRun.of("convert", w);
        assertThat(convert.exit()).as(convert.all()).isZero();
        Path strata = w.resolve(REGION).resolve("r.0.0.strata");
        long before = Files.size(strata);

        CliRun recompress = CliRun.of("recompress", "--threads", 3, w);

        assertThat(recompress.exit()).as(recompress.all()).isZero();
        // 40 + 25 + 25 + 8 chunks of terrain; the one that holds noise instead of NBT stays as it is
        assertThat(recompress.out()).contains("Recompressed 98 chunks in 4 regions").contains("1 chunks were left");
        assertThat(codecs(strata, 0, 0)).isEqualTo(Map.of(CodecId.DENSE, 40, CodecId.ZSTD, 1));
        assertThat(Files.size(strata)).isLessThan(before);
        assertThat(codecs(w.resolve(TestWorlds.OVERWORLD).resolve("poi/r.0.0.strata"), 0, 0))
                .containsOnlyKeys(CodecId.ZSTD);
        assertThat(TestWorlds.files(w, ".tmp")).isEmpty();
        CliRun verify = CliRun.of("verify", w);
        assertThat(verify.exit()).as(verify.all()).isZero();
        assertThat(CliRun.of("stats", w).out()).contains("dense=98");
        assertExports(w, recorded);
    }

    @Test
    void aSecondRunFindsNothingToDo(@TempDir Path w) throws IOException {
        TestWorlds.withTerrain(w);
        CliRun.of("convert", w);
        CliRun.of("recompress", w);
        byte[] file = Files.readAllBytes(w.resolve(REGION).resolve("r.0.0.strata"));

        CliRun again = CliRun.of("recompress", w);

        assertThat(again.exit()).isZero();
        assertThat(again.out()).contains("Nothing to recompress").contains("98 chunks already had the dense codec");
        assertThat(Files.readAllBytes(w.resolve(REGION).resolve("r.0.0.strata"))).isEqualTo(file);
    }

    @Test
    void convertDenseDoesBothAndCanBeRunAgain(@TempDir Path w) throws IOException {
        TestWorlds.withTerrain(w);
        Map<String, Chunk> recorded = TestWorlds.allRawChunks(w);
        // one region is converted already, but not recompressed
        Path other = w.resolve(REGION).resolve("r.-1.0.mca");
        Path aside = w.resolve("aside");
        Files.move(other, aside);
        assertThat(CliRun.of("convert", w).exit()).isZero();
        Files.move(aside, other);

        CliRun convert = CliRun.of("convert", "--dense", w);

        assertThat(convert.exit()).as(convert.all()).isZero();
        assertThat(convert.out()).contains("Converted 1 regions").contains("Recompressed 98 chunks in 4 regions");
        assertThat(TestWorlds.files(w, ".mca")).isEmpty();
        assertExports(w, recorded);
    }

    @Test
    void aTombstoneThatHidesAnOldChunkSurvives(@TempDir Path w) throws IOException {
        TestWorlds.withTerrain(w);
        assertThat(CliRun.of("convert", "--keep-original", w).exit()).isZero();
        Path strata = w.resolve(REGION).resolve("r.0.0.strata");
        int deleted;
        try (RegionContainer container =
                RegionContainer.open(strata, 0, 0, new ContainerOptions(false, 256, 0.25, 262_144))) {
            deleted = container.presentIndexes().findFirst().orElseThrow();
            container.delete(deleted & 31, deleted >> 5, 5);
        }

        assertThat(CliRun.of("recompress", w).exit()).isZero();

        try (RegionContainer container = RegionContainer.openReadOnly(strata, 0, 0)) {
            assertThat(container.entry(deleted & 31, deleted >> 5).orElseThrow().tombstone()).isTrue();
        }
    }

    @Test
    void aRegionWithADamagedChunkIsReportedAndLeft(@TempDir Path w) throws IOException {
        TestWorlds.withTerrain(w);
        assertThat(CliRun.of("convert", w).exit()).isZero();
        Path strata = w.resolve(REGION).resolve("r.0.0.strata");
        ChunkEntry damaged;
        try (RegionContainer container = RegionContainer.openReadOnly(strata, 0, 0)) {
            damaged = container.entry(5, 0).orElseThrow();
        }
        try (FileChannel channel = FileChannel.open(strata, READ, WRITE)) {
            channel.write(ByteBuffer.wrap(new byte[] {1, 2, 3, 4, 5}), damaged.offset() + 32 + 20);
        }

        byte[] before = Files.readAllBytes(strata);

        CliRun recompress = CliRun.of("recompress", w);

        assertThat(recompress.exit()).isEqualTo(1);
        assertThat(recompress.err()).contains("r.0.0.strata chunk (5,0)").contains("not recompressed because of that");
        assertThat(Files.readAllBytes(strata)).isEqualTo(before);
        try (RegionContainer container = RegionContainer.openReadOnly(strata, 0, 0)) {
            assertThat(container.presentIndexes().count()).isEqualTo(41);
            assertThatThrownBy(() -> container.read(damaged.index() & 31, damaged.index() >> 5))
                    .isInstanceOf(StrataFormatException.class);
        }
        assertThat(codecs(w.resolve(REGION).resolve("r.-1.0.strata"), -1, 0)).containsOnlyKeys(CodecId.DENSE);
    }

    /** A chunk that has the dense codec already is not encoded again, but it would be copied. */
    @Test
    void aDamagedDenseChunkIsFoundBeforeAnythingIsWritten(@TempDir Path w) throws IOException {
        TestWorlds.withTerrain(w);
        CliRun.of("convert", w, "--dense");
        Path strata = w.resolve(REGION).resolve("r.0.0.strata");
        ChunkEntry damaged;
        EncodedChunk dense;
        try (RegionContainer container = RegionContainer.open(strata, 0, 0, NO_SYNC)) {
            damaged = container.entry(5, 0).orElseThrow();
            assertThat(damaged.codec()).isEqualTo(CodecId.DENSE);
            dense = container.read(6, 0);
            byte[] raw = ChunkCodec.decode(dense, DictionaryStore.forWorld(w));
            container.write(6, 0, new EncodedChunk(CodecId.RAW, 0, raw.length, raw), 1); // the server has saved it
        }
        try (FileChannel channel = FileChannel.open(strata, READ, WRITE)) {
            channel.write(ByteBuffer.wrap(new byte[] {1, 2, 3, 4, 5}), damaged.offset() + 32 + 20);
        }
        byte[] before = Files.readAllBytes(strata);

        CliRun recompress = CliRun.of("recompress", w);

        assertThat(recompress.exit()).isEqualTo(1);
        assertThat(recompress.err()).contains("r.0.0.strata chunk (5,0)").contains("not recompressed because of that")
                .doesNotContain("Every chunk is still there");
        assertThat(Files.readAllBytes(strata)).isEqualTo(before);
    }

    private static final ContainerOptions NO_SYNC = new ContainerOptions(false, 1024, 0.25, 262_144);

    /** What a run leaves that was killed, or had no room for the copy, between the last chunk and the compaction. */
    @Test
    void theNextRunCompactsWhatAnInterruptedOneLeft(@TempDir Path w) throws IOException {
        TestWorlds.withTerrain(w);
        CliRun.of("convert", w);
        Path strata = w.resolve(REGION).resolve("r.0.0.strata");
        long original = Files.size(strata);
        try (RegionContainer container = RegionContainer.open(strata, 0, 0, NO_SYNC)) {
            for (int index : container.presentIndexes().toArray()) {
                ChunkEntry entry = container.entry(index & 31, index >> 5).orElseThrow();
                Optional<EncodedChunk> dense;
                try {
                    dense = ChunkCodec.denser(container.read(index & 31, index >> 5), DictionaryStore.forWorld(w),
                            OptionalLong.empty());
                } catch (StrataFormatException | IllegalStateException e) {
                    continue; // the one that is no NBT
                }
                if (dense.isPresent()) {
                    container.write(index & 31, index >> 5, dense.get(), entry.timestamp());
                }
            }
        }
        assertThat(Files.size(strata)).isGreaterThan(original);

        CliRun again = CliRun.of("recompress", w);

        assertThat(again.exit()).as(again.all()).isZero();
        assertThat(again.out()).contains("Compacted 1 regions that had the dense codec already")
                .contains("40 chunks already had the dense codec");
        assertThat(Files.size(strata)).isLessThan(original);
    }

    @Test
    void crashDamageIsReportedAndACopyKept(@TempDir Path w) throws IOException {
        TestWorlds.withTerrain(w);
        CliRun.of("convert", w);
        Path strata = w.resolve(REGION).resolve("r.0.0.strata");
        byte[] image;
        long damaged;
        try (RegionContainer container = RegionContainer.open(strata, 0, 0, NO_SYNC)) {
            int[] present = container.presentIndexes().toArray();
            int a = present[0];
            int b = present[1];
            container.write(a & 31, a >> 5, container.read(a & 31, a >> 5), 2_000_000_000);
            damaged = container.entry(a & 31, a >> 5).orElseThrow().offset();
            container.write(b & 31, b >> 5, container.read(b & 31, b >> 5), 2_000_000_000);
            image = Files.readAllBytes(strata); // the crash
        }
        Arrays.fill(image, (int) damaged, (int) damaged + 64, (byte) 0);
        Files.write(strata, image);

        CliRun recompress = CliRun.of("recompress", w);

        assertThat(recompress.exit()).as(recompress.all()).isZero();
        assertThat(recompress.err()).contains("warning: ").contains("r.0.0.strata: skipped 1 damaged record");
        assertThat(recompress.out()).contains("copied to");
        assertThat(TestWorlds.files(w.resolve("strata/quarantine"), ".strata")).singleElement()
                .satisfies(copy -> assertThat(Files.readAllBytes(copy)).isEqualTo(image));
    }

    @Test
    void convertDenseLeavesARegionThatConvertRefuses(@TempDir Path w) throws IOException {
        TestWorlds.withTerrain(w);
        CliRun.of("convert", "--keep-original", w);
        Path mca = w.resolve(REGION).resolve("r.0.0.mca");
        byte[] bytes = Files.readAllBytes(mca);
        int entry = 0;
        for (int i = 0; entry == 0; i++) {
            entry = ByteBuffer.wrap(bytes).getInt(4 * i);
        }
        int stream = (entry >>> 8) * 4096;
        for (int i = 20; i < 60; i++) {
            bytes[stream + i] ^= 0x55; // a chunk that the .strata has, too: convert would throw the damaged one away
        }
        Files.write(mca, bytes);
        Path strata = w.resolve(REGION).resolve("r.0.0.strata");
        byte[] before = Files.readAllBytes(strata);

        CliRun convert = CliRun.of("convert", "--dense", w);

        assertThat(convert.exit()).isEqualTo(1);
        assertThat(convert.err()).contains("r.0.0.mca").contains("nothing was changed");
        assertThat(Files.readAllBytes(strata)).isEqualTo(before);
        assertThat(codecs(w.resolve(REGION).resolve("r.-1.0.strata"), -1, 0)).containsOnlyKeys(CodecId.DENSE);
    }

    @Test
    void theNumberOfThreadsIsChecked(@TempDir Path w) throws IOException {
        TestWorlds.withTerrain(w);
        assertThat(CliRun.of("recompress", "--threads", 0, w).exit()).isEqualTo(2);
        assertThat(CliRun.of("convert", "--dense", "--threads", 0, w).exit()).isEqualTo(2);
    }

    @Test
    void findsTheSeedWhereEachVersionKeepsIt(@TempDir Path w) throws IOException {
        Path region = w.resolve(REGION);
        assertThat(WorldSeed.of(w, region)).isEmpty();

        CompoundTag settings = new CompoundTag().put("seed", new LongTag(3));
        NbtIo.writeGzipAtomic(w.resolve("level.dat"),
                new CompoundTag().put("Data", new CompoundTag().put("WorldGenSettings", settings)));
        assertThat(WorldSeed.of(w, region)).isEqualTo(OptionalLong.of(3));

        writeSettings(w, 2);
        assertThat(WorldSeed.of(w, region)).isEqualTo(OptionalLong.of(2));

        writeSettings(w.resolve(TestWorlds.OVERWORLD), 1);
        assertThat(WorldSeed.of(w, region)).isEqualTo(OptionalLong.of(1));

        Files.write(w.resolve(TestWorlds.OVERWORLD).resolve("data/minecraft/world_gen_settings.dat"), new byte[] {1});
        assertThat(WorldSeed.of(w, region)).as("a file that cannot be read is passed over")
                .isEqualTo(OptionalLong.of(2));
    }

    private static void writeSettings(Path folder, long seed) throws IOException {
        Path file = folder.resolve("data/minecraft/world_gen_settings.dat");
        Files.createDirectories(file.getParent());
        CompoundTag data = new CompoundTag().put("seed", new LongTag(seed));
        NbtIo.writeGzipAtomic(file, new CompoundTag().put("data", data));
    }

    /** Converts, recompresses, verifies and exports a copy of the world in {@code strata.it.world}. */
    @Test
    @EnabledIfSystemProperty(named = "strata.it.world", matches = ".+")
    void realWorld(@TempDir Path w) throws IOException {
        TestWorlds.copyTree(Path.of(System.getProperty("strata.it.world")), w);
        Map<String, Chunk> recorded = TestWorlds.allRawChunks(w);
        CliRun convert = CliRun.of("convert", "--dense", w);
        assertThat(convert.exit()).as(convert.all()).isZero();
        System.out.println(convert.out());
        CliRun verify = CliRun.of("verify", w);
        assertThat(verify.exit()).as(verify.all()).isZero();
        assertExports(w, recorded);
    }
}
