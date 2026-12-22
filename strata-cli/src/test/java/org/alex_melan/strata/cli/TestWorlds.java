package org.alex_melan.strata.cli;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Random;
import java.util.TreeMap;
import java.util.stream.Stream;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.GZIPOutputStream;
import net.jpountz.lz4.LZ4BlockOutputStream;
import org.alex_melan.strata.format.anvil.AnvilRegionReader;
import org.alex_melan.strata.format.anvil.AnvilRegionWriter;
import org.alex_melan.strata.format.anvil.RegionFileNames;
import org.alex_melan.strata.format.nbt.ArrayTags.IntArrayTag;
import org.alex_melan.strata.format.nbt.ArrayTags.LongArrayTag;
import org.alex_melan.strata.format.nbt.CompoundTag;
import org.alex_melan.strata.format.nbt.ListTag;
import org.alex_melan.strata.format.nbt.NbtIo;
import org.alex_melan.strata.format.nbt.NumericTags.ByteTag;
import org.alex_melan.strata.format.nbt.NumericTags.IntTag;
import org.alex_melan.strata.format.nbt.StringTag;

/** Builds small Minecraft-like worlds for the CLI tests and snapshots every chunk of a world. */
final class TestWorlds {

    static final String OVERWORLD = "dimensions/minecraft/overworld";
    static final String NETHER = "dimensions/minecraft/the_nether";

    /** Chunk (5, 7) of region (0, 0) is stored in a {@code .mcc} file: it needs 256 sectors or more. */
    static final int OVERSIZED_X = 5;
    static final int OVERSIZED_Z = 7;

    private static final String[] VOCABULARY = {
        "minecraft:stone", "minecraft:deepslate", "minecraft:dirt", "minecraft:grass_block", "minecraft:sand",
        "minecraft:water", "minecraft:oak_log", "minecraft:oak_leaves", "minecraft:cobblestone", "minecraft:gravel",
        "minecraft:coal_ore", "minecraft:iron_ore", "minecraft:tuff", "minecraft:andesite", "minecraft:air",
    };

    private TestWorlds() {}

    /** A chunk as it sits in an Anvil file: the decompressed stream and the header timestamp. */
    record Chunk(int timestamp, byte[] bytes) {
        @Override
        public boolean equals(Object o) {
            return o instanceof Chunk other && timestamp == other.timestamp && Arrays.equals(bytes, other.bytes);
        }

        @Override
        public int hashCode() {
            return 31 * timestamp + Arrays.hashCode(bytes);
        }

        @Override
        public String toString() {
            return "Chunk[timestamp=" + timestamp + ", " + bytes.length + " bytes, hash " + Arrays.hashCode(bytes)
                    + "]";
        }
    }

    /** Only a fingerprint of a chunk, for worlds too big to hold in memory. */
    record Digest(int timestamp, int length, String sha256) {}

    /**
     * {@code level.dat} and, under {@code dimensions/minecraft/overworld}, three region files (with negative
     * coordinates and one oversized chunk), two entities files and two poi files; one more region file in the nether.
     */
    static void synthetic(Path world) throws IOException {
        writeLevelDat(world);
        Path overworld = world.resolve(OVERWORLD);
        writeMca(overworld.resolve("region"), 0, 0, 40, 1L, true);
        writeMca(overworld.resolve("region"), -1, 0, 25, 2L, false);
        writeMca(overworld.resolve("region"), -1, -2, 25, 3L, false);
        writeMca(overworld.resolve("entities"), 0, 0, 12, 4L, false);
        writeMca(overworld.resolve("entities"), -1, -2, 6, 5L, false);
        writeMca(overworld.resolve("poi"), 0, 0, 10, 6L, false);
        writeMca(overworld.resolve("poi"), -1, 0, 4, 7L, false);
        writeMca(world.resolve(NETHER).resolve("region"), 0, 0, 8, 8L, false);
    }

    /** A level.dat with what the world guard and Minecraft's version check look at ({@code Data.Version.Series}). */
    static void writeLevelDat(Path world) throws IOException {
        Files.createDirectories(world);
        CompoundTag version = new CompoundTag()
                .put("Name", new StringTag("26.3"))
                .put("Id", new IntTag(4671))
                .put("Snapshot", new ByteTag((byte) 0))
                .put("Series", new StringTag("main"));
        CompoundTag data = new CompoundTag()
                .put("Version", version)
                .put("LevelName", new StringTag("synthetic"))
                .put("DataVersion", new IntTag(4671));
        NbtIo.writeGzipAtomic(world.resolve("level.dat"), new CompoundTag().put("Data", data));
    }

    /**
     * Writes {@code r.<x>.<z>.mca} with {@code chunks} chunks at deterministic slots; {@code withOversized} adds the
     * chunk at ({@value #OVERSIZED_X}, {@value #OVERSIZED_Z}) that goes to a {@code .mcc} file.
     */
    static Path writeMca(Path dir, int x, int z, int chunks, long seed, boolean withOversized) throws IOException {
        Files.createDirectories(dir);
        Path mca = dir.resolve(RegionFileNames.name(x, z, "mca"));
        AnvilRegionWriter writer = AnvilRegionWriter.create(mca);
        try {
            Random slots = new Random(seed);
            boolean[] used = new boolean[1024];
            for (int i = 0; i < chunks; i++) {
                int slot;
                do {
                    slot = slots.nextInt(1024);
                } while (used[slot] || withOversized && slot == OVERSIZED_Z * 32 + OVERSIZED_X);
                used[slot] = true;
                byte[] raw = payload(seed * 1000 + i, String.valueOf(dir.getFileName()), x * 32 + (slot & 31),
                        z * 32 + (slot >> 5));
                writer.write(slot & 31, slot >> 5, raw, timestamp(seed, i));
            }
            if (withOversized) {
                byte[] noise = new byte[1_300_000];
                new Random(seed).nextBytes(noise); // incompressible: more than 255 sectors even after deflate
                writer.write(OVERSIZED_X, OVERSIZED_Z, noise, timestamp(seed, 999));
            }
            writer.close();
        } catch (Throwable t) {
            writer.abort();
            throw t;
        }
        return mca;
    }

    private static int timestamp(long seed, int i) {
        return 1_700_000_000 + (int) seed * 1000 + i;
    }

    /** A valid NBT document of a few KiB with the repetitive structure real chunks have; it names no position. */
    static byte[] payload(long seed) throws IOException {
        return payload(seed, "", 0, 0);
    }

    /** Like {@link #payload(long)}, with the position where the data of a {@code storage} folder names it. */
    static byte[] payload(long seed, String storage, int chunkX, int chunkZ) throws IOException {
        Random rnd = new Random(seed);
        CompoundTag root = new CompoundTag();
        root.put("DataVersion", new IntTag(4671));
        if (storage.equals("region")) {
            root.put("xPos", new IntTag(chunkX));
            root.put("zPos", new IntTag(chunkZ));
        } else if (storage.equals("entities")) {
            root.put("Position", new IntArrayTag(new int[] {chunkX, chunkZ}));
        }
        root.put("Status", new StringTag("minecraft:full"));
        ListTag sections = new ListTag();
        for (int s = 0; s < 4; s++) {
            CompoundTag section = new CompoundTag();
            section.put("Y", new IntTag(s - 4));
            ListTag palette = new ListTag();
            for (int p = 0; p < 4 + rnd.nextInt(6); p++) {
                palette.add(new CompoundTag().put("Name", new StringTag(VOCABULARY[rnd.nextInt(VOCABULARY.length)])));
            }
            section.put("palette", palette);
            long[] states = new long[256];
            for (int i = 0; i < states.length; i++) {
                states[i] = rnd.nextInt(8) == 0 ? rnd.nextLong() : 0x1111_1111_1111_1111L * rnd.nextInt(3);
            }
            section.put("data", new LongArrayTag(states));
            sections.add(section);
        }
        root.put("sections", sections);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        NbtIo.writeNamedRoot(new DataOutputStream(bytes), "", root);
        return bytes.toByteArray();
    }

    /** {@link #synthetic}, but the chunks of the {@code region} files are {@link #terrain}: 41, 25, 25 and 8 chunks. */
    static void withTerrain(Path world) throws IOException {
        synthetic(world);
        Path region = world.resolve(OVERWORLD).resolve("region");
        writeTerrain(region, 0, 0, 40, true);
        writeTerrain(region, -1, 0, 25, false);
        writeTerrain(region, -1, -2, 25, false);
        writeTerrain(world.resolve(NETHER).resolve("region"), 0, 0, 8, false);
    }

    private static void writeTerrain(Path dir, int x, int z, int chunks, boolean withOversized) throws IOException {
        AnvilRegionWriter writer = AnvilRegionWriter.create(dir.resolve(RegionFileNames.name(x, z, "mca")));
        for (int slot = 0; slot < chunks; slot++) {
            writer.write(slot & 31, slot >> 5, terrain(x * 32 + (slot & 31), z * 32 + (slot >> 5)), timestamp(1, slot));
        }
        if (withOversized) {
            byte[] noise = new byte[1_300_000];
            new Random(1).nextBytes(noise);
            writer.write(OVERSIZED_X, OVERSIZED_Z, noise, timestamp(1, 999));
        }
        writer.close();
    }

    /** A chunk with blocks as Minecraft stores them: hills of deepslate, stone, dirt and grass with round caves. */
    static byte[] terrain(int chunkX, int chunkZ) throws IOException {
        String[] names = {"air", "stone", "dirt", "grass_block", "deepslate"};
        ListTag sections = new ListTag();
        for (int s = -4; s < 8; s++) {
            long[] data = new long[256];
            for (int i = 0; i < 4096; i++) {
                double x = chunkX * 16 + (i & 15);
                double z = chunkZ * 16 + (i >> 4 & 15);
                int y = s * 16 + (i >> 8);
                int depth = (int) (55 + 20 * noise(x / 16, 0, z / 16)) - y;
                boolean cave = noise(x / 7, y / 5.0, z / 7) > 0.65;
                long block = depth < 0 ? 0 : depth == 0 ? 3 : depth < 4 ? 2 : cave ? 0 : y < 0 ? 4 : 1;
                data[i >> 4] |= block << (i & 15) * 4;
            }
            ListTag palette = new ListTag();
            for (String name : names) {
                palette.add(new CompoundTag().put("Name", new StringTag("minecraft:" + name)));
            }
            CompoundTag blocks = new CompoundTag().put("palette", palette).put("data", new LongArrayTag(data));
            sections.add(new CompoundTag().put("Y", new ByteTag((byte) s)).put("block_states", blocks));
        }
        CompoundTag root = new CompoundTag()
                .put("DataVersion", new IntTag(4671))
                .put("xPos", new IntTag(chunkX))
                .put("yPos", new IntTag(-4))
                .put("zPos", new IntTag(chunkZ))
                .put("Status", new StringTag("minecraft:full"))
                .put("sections", sections);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        NbtIo.writeNamedRoot(new DataOutputStream(bytes), "", root);
        return bytes.toByteArray();
    }

    /** Random numbers from 0 to 1 at the whole coordinates, with smooth transitions between them. */
    private static double noise(double x, double y, double z) {
        double sum = 0;
        for (int corner = 0; corner < 8; corner++) {
            int cx = (int) Math.floor(x) + (corner & 1);
            int cy = (int) Math.floor(y) + (corner >> 1 & 1);
            int cz = (int) Math.floor(z) + (corner >> 2);
            double weight = (1 - Math.abs(x - cx)) * (1 - Math.abs(y - cy)) * (1 - Math.abs(z - cz));
            sum += weight * new Random((cx * 73_856_093L ^ cy * 19_349_663L ^ cz * 83_492_791L) * 31).nextDouble();
        }
        return sum;
    }

    /** Every chunk of every {@code .mca} below {@code world}, by {@code <path relative to world>#<x>,<z>}. */
    static TreeMap<String, Chunk> allRawChunks(Path world) throws IOException {
        TreeMap<String, Chunk> chunks = new TreeMap<>();
        for (Path mca : mcaFiles(world)) {
            try (AnvilRegionReader reader = AnvilRegionReader.open(mca)) {
                for (int index : reader.presentIndexes().toArray()) {
                    int x = index & 31;
                    int z = index >> 5;
                    chunks.put(key(world, mca, x, z), new Chunk(reader.timestamp(x, z), reader.readRaw(x, z)));
                }
            }
        }
        return chunks;
    }

    /** Like {@link #allRawChunks} but keeps only a SHA-256 of each chunk. */
    static TreeMap<String, Digest> allDigests(Path world) throws IOException {
        TreeMap<String, Digest> digests = new TreeMap<>();
        for (Path mca : mcaFiles(world)) {
            try (AnvilRegionReader reader = AnvilRegionReader.open(mca)) {
                for (int index : reader.presentIndexes().toArray()) {
                    int x = index & 31;
                    int z = index >> 5;
                    byte[] raw = reader.readRaw(x, z);
                    digests.put(key(world, mca, x, z),
                            new Digest(reader.timestamp(x, z), raw.length, sha256(raw)));
                }
            }
        }
        return digests;
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String key(Path world, Path mca, int x, int z) {
        return world.relativize(mca).toString().replace('\\', '/') + "#" + x + "," + z;
    }

    /** The world's own {@code .mca} files: not the copies that --quarantine-unreadable keeps in Strata's folder. */
    private static Iterable<Path> mcaFiles(Path world) throws IOException {
        Path quarantine = world.resolve("strata").resolve("quarantine");
        try (Stream<Path> walk = Files.walk(world)) {
            return walk.filter(p -> p.getFileName().toString().endsWith(".mca"))
                    .filter(p -> !p.startsWith(quarantine))
                    .sorted()
                    .toList();
        }
    }

    /** All regular files below {@code world} whose name ends with {@code suffix}, sorted; quarantined copies aside. */
    static java.util.List<Path> files(Path world, String suffix) throws IOException {
        Path quarantine = world.resolve("strata").resolve("quarantine");
        try (Stream<Path> walk = Files.walk(world)) {
            return walk.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(suffix))
                    .filter(p -> !p.startsWith(quarantine))
                    .sorted()
                    .toList();
        }
    }

    /** The compressed stream of {@code raw} as the stub version says (1 gzip, 2 zlib, 3 none, 4 lz4). */
    static byte[] compress(int version, byte[] raw) throws IOException {
        if (version == 3) {
            return raw;
        }
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (OutputStream out = switch (version) {
            case 1 -> new GZIPOutputStream(bytes);
            case 2 -> new DeflaterOutputStream(bytes);
            case 4 -> new LZ4BlockOutputStream(bytes);
            default -> throw new IllegalArgumentException("version " + version);
        }) {
            out.write(raw);
        }
        return bytes.toByteArray();
    }

    static void copyTree(Path from, Path to) throws IOException {
        try (Stream<Path> walk = Files.walk(from)) {
            for (Path p : walk.toList()) {
                Path target = to.resolve(from.relativize(p).toString());
                if (Files.isDirectory(p)) {
                    Files.createDirectories(target);
                } else {
                    Files.copy(p, target, StandardCopyOption.COPY_ATTRIBUTES);
                }
            }
        }
    }
}
