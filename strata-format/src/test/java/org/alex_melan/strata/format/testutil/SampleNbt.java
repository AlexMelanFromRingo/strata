package org.alex_melan.strata.format.testutil;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Random;
import org.alex_melan.strata.format.StorageType;

/**
 * Deterministic generators of NBT-like byte arrays that resemble what Minecraft writes into region, entities and poi
 * files: repeated key names, {@code minecraft:...} palettes and bit-packed {@code long[]} block indices. The same seed
 * always yields the same bytes, and different seeds yield different content with the same overall structure, which is
 * what a zstd dictionary needs to be useful.
 *
 * <p>The output is uncompressed, big-endian NBT (a named root compound), i.e. the payload that Strata compresses.
 */
public final class SampleNbt {

    private static final int TAG_END = 0;
    private static final int TAG_BYTE = 1;
    private static final int TAG_SHORT = 2;
    private static final int TAG_INT = 3;
    private static final int TAG_LONG = 4;
    private static final int TAG_FLOAT = 5;
    private static final int TAG_DOUBLE = 6;
    private static final int TAG_BYTE_ARRAY = 7;
    private static final int TAG_STRING = 8;
    private static final int TAG_LIST = 9;
    private static final int TAG_COMPOUND = 10;
    private static final int TAG_INT_ARRAY = 11;
    private static final int TAG_LONG_ARRAY = 12;

    private static final int DATA_VERSION = 4671;

    private static final String[] BLOCKS = {
        "minecraft:air", "minecraft:stone", "minecraft:deepslate", "minecraft:dirt", "minecraft:grass_block",
        "minecraft:sand", "minecraft:gravel", "minecraft:water", "minecraft:lava", "minecraft:bedrock",
        "minecraft:tuff", "minecraft:andesite", "minecraft:granite", "minecraft:diorite", "minecraft:coal_ore",
        "minecraft:iron_ore", "minecraft:copper_ore", "minecraft:gold_ore", "minecraft:deepslate_iron_ore",
        "minecraft:deepslate_redstone_ore", "minecraft:oak_log", "minecraft:oak_leaves", "minecraft:oak_planks",
        "minecraft:cobblestone", "minecraft:mossy_cobblestone", "minecraft:clay", "minecraft:short_grass",
        "minecraft:cave_air", "minecraft:glow_lichen", "minecraft:sandstone",
    };

    private static final String[] BIOMES = {
        "minecraft:plains", "minecraft:forest", "minecraft:river", "minecraft:desert", "minecraft:lush_caves",
        "minecraft:dripstone_caves", "minecraft:deep_dark",
    };

    private static final String[] ENTITY_IDS = {
        "minecraft:cow", "minecraft:sheep", "minecraft:pig", "minecraft:chicken", "minecraft:zombie",
        "minecraft:skeleton", "minecraft:item", "minecraft:villager",
    };

    private static final String[] POI_TYPES = {
        "minecraft:home", "minecraft:armorer", "minecraft:butcher", "minecraft:meeting", "minecraft:nether_portal",
    };

    private SampleNbt() {}

    /** Region-file payload: a full chunk with sections, palettes, packed block indices and heightmaps (~14 KiB). */
    public static byte[] chunkLike(long seed) {
        Random rnd = new Random(seed);
        Writer w = new Writer();
        w.rootCompound();
        w.intTag("DataVersion", DATA_VERSION);
        w.intTag("xPos", rnd.nextInt(2000) - 1000);
        w.intTag("zPos", rnd.nextInt(2000) - 1000);
        w.intTag("yPos", -4);
        w.stringTag("Status", "minecraft:full");
        w.longTag("LastUpdate", 1_000_000L + rnd.nextInt(5_000_000));
        w.longTag("InhabitedTime", rnd.nextInt(500_000));
        w.byteTag("isLightOn", (byte) 1);

        int sectionCount = 5;
        w.listHeader("sections", TAG_COMPOUND, sectionCount);
        for (int i = 0; i < sectionCount; i++) {
            writeSection(w, rnd, i - 4);
        }

        w.compoundTag("Heightmaps");
        for (String name : new String[] {"MOTION_BLOCKING", "MOTION_BLOCKING_NO_LEAVES", "OCEAN_FLOOR", "WORLD_SURFACE"}) {
            long[] heights = new long[37];
            int base = 60 + rnd.nextInt(10);
            for (int i = 0; i < 256; i++) {
                heights[i / 7] |= (long) (base + rnd.nextInt(4) + 64) << ((i % 7) * 9);
            }
            w.longArrayTag(name, heights);
        }
        w.end();

        w.listHeader("block_entities", TAG_END, 0);
        w.compoundTag("structures");
        w.compoundTag("starts");
        w.end();
        w.compoundTag("References");
        w.end();
        w.end();
        w.listHeader("PostProcessing", TAG_LIST, 0);
        w.end();
        return w.toByteArray();
    }

    /** Entities-file payload: a handful of mobs with positions, motion, rotation and UUIDs. */
    public static byte[] entitiesLike(long seed) {
        Random rnd = new Random(seed);
        Writer w = new Writer();
        w.rootCompound();
        w.intTag("DataVersion", DATA_VERSION);
        w.intArrayTag("Position", new int[] {rnd.nextInt(64) - 32, rnd.nextInt(64) - 32});
        int count = 3 + rnd.nextInt(6);
        w.listHeader("Entities", TAG_COMPOUND, count);
        for (int i = 0; i < count; i++) {
            w.stringTag("id", ENTITY_IDS[rnd.nextInt(ENTITY_IDS.length)]);
            w.listHeader("Pos", TAG_DOUBLE, 3);
            for (int k = 0; k < 3; k++) {
                w.rawDouble(rnd.nextDouble() * 512 - 256);
            }
            w.listHeader("Motion", TAG_DOUBLE, 3);
            for (int k = 0; k < 3; k++) {
                w.rawDouble(0.0);
            }
            w.listHeader("Rotation", TAG_FLOAT, 2);
            w.rawFloat(rnd.nextFloat() * 360f);
            w.rawFloat(0f);
            w.intArrayTag("UUID", new int[] {rnd.nextInt(), rnd.nextInt(), rnd.nextInt(), rnd.nextInt()});
            w.shortTag("Air", (short) 300);
            w.floatTag("Health", 4f + rnd.nextInt(17));
            w.floatTag("FallDistance", 0f);
            w.shortTag("Fire", (short) -1);
            w.byteTag("OnGround", (byte) 1);
            w.byteTag("Invulnerable", (byte) 0);
            w.intTag("PortalCooldown", 0);
            w.end();
        }
        w.end();
        return w.toByteArray();
    }

    /** Poi-file payload: a few sections with point-of-interest records. */
    public static byte[] poiLike(long seed) {
        Random rnd = new Random(seed);
        Writer w = new Writer();
        w.rootCompound();
        w.intTag("DataVersion", DATA_VERSION);
        w.compoundTag("Sections");
        int sections = 1 + rnd.nextInt(3);
        for (int s = 0; s < sections; s++) {
            w.compoundTag(Integer.toString(s));
            w.byteTag("Valid", (byte) 1);
            int records = 1 + rnd.nextInt(4);
            w.listHeader("Records", TAG_COMPOUND, records);
            for (int i = 0; i < records; i++) {
                w.stringTag("type", POI_TYPES[rnd.nextInt(POI_TYPES.length)]);
                w.intArrayTag("pos", new int[] {rnd.nextInt(16), rnd.nextInt(16), rnd.nextInt(16)});
                w.intTag("free_tickets", rnd.nextInt(2));
                w.end();
            }
            w.end();
        }
        w.end();
        w.end();
        return w.toByteArray();
    }

    /** The generator that matches a storage type, for tests that are parameterized over all three. */
    public static byte[] forType(StorageType type, long seed) {
        return switch (type) {
            case CHUNK -> chunkLike(seed);
            case ENTITIES -> entitiesLike(seed);
            case POI -> poiLike(seed);
        };
    }

    private static void writeSection(Writer w, Random rnd, int y) {
        w.byteTag("Y", (byte) y);

        int paletteSize = 5 + rnd.nextInt(8);
        int[] palette = new int[paletteSize];
        palette[0] = 0; // air first, like the real thing
        for (int i = 1; i < paletteSize; i++) {
            palette[i] = 1 + rnd.nextInt(BLOCKS.length - 1);
        }
        w.compoundTag("block_states");
        w.listHeader("palette", TAG_COMPOUND, paletteSize);
        for (int block : palette) {
            w.stringTag("Name", BLOCKS[block]);
            switch (BLOCKS[block]) {
                case "minecraft:grass_block" -> propertiesTag(w, "snowy", "false");
                case "minecraft:water", "minecraft:lava" -> propertiesTag(w, "level", "0");
                case "minecraft:oak_log" -> propertiesTag(w, "axis", "y");
                default -> { }
            }
            w.end();
        }
        int bits = Math.max(4, 32 - Integer.numberOfLeadingZeros(paletteSize - 1));
        w.longArrayTag("data", pack(layeredIndices(rnd, paletteSize), bits));
        w.end();

        int biomeCount = 1 + rnd.nextInt(3);
        w.compoundTag("biomes");
        w.listHeader("palette", TAG_STRING, biomeCount);
        for (int i = 0; i < biomeCount; i++) {
            w.rawString(BIOMES[rnd.nextInt(BIOMES.length)]);
        }
        if (biomeCount > 1) {
            int[] cells = new int[64];
            for (int i = 0; i < cells.length; i++) {
                cells[i] = rnd.nextInt(biomeCount);
            }
            w.longArrayTag("data", pack(cells, Math.max(1, 32 - Integer.numberOfLeadingZeros(biomeCount - 1))));
        }
        w.end();
        w.end();
    }

    private static void propertiesTag(Writer w, String key, String value) {
        w.compoundTag("Properties");
        w.stringTag(key, value);
        w.end();
    }

    /** 4096 palette indices ordered y-major like Minecraft does; layers are mostly one block with sparse noise. */
    private static int[] layeredIndices(Random rnd, int paletteSize) {
        int[] idx = new int[4096];
        for (int y = 0; y < 16; y++) {
            int dominant = y * paletteSize / 16;
            for (int i = 0; i < 256; i++) {
                idx[y * 256 + i] = rnd.nextInt(100) < 85 ? dominant : rnd.nextInt(paletteSize);
            }
        }
        return idx;
    }

    /** Minecraft 1.16+ packing: entries never span two longs. */
    private static long[] pack(int[] values, int bits) {
        int perLong = 64 / bits;
        long[] out = new long[(values.length + perLong - 1) / perLong];
        for (int i = 0; i < values.length; i++) {
            out[i / perLong] |= (long) values[i] << ((i % perLong) * bits);
        }
        return out;
    }

    /** Minimal big-endian NBT writer; every tag-writing method appends a named tag to the open compound. */
    private static final class Writer {
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream(16 * 1024);
        private final DataOutputStream out = new DataOutputStream(bytes);

        byte[] toByteArray() {
            return bytes.toByteArray();
        }

        void rootCompound() {
            run(() -> {
                out.writeByte(TAG_COMPOUND);
                out.writeUTF("");
            });
        }

        void end() {
            run(() -> out.writeByte(TAG_END));
        }

        void compoundTag(String name) {
            header(TAG_COMPOUND, name);
        }

        void byteTag(String name, byte v) {
            header(TAG_BYTE, name);
            run(() -> out.writeByte(v));
        }

        void shortTag(String name, short v) {
            header(TAG_SHORT, name);
            run(() -> out.writeShort(v));
        }

        void intTag(String name, int v) {
            header(TAG_INT, name);
            run(() -> out.writeInt(v));
        }

        void longTag(String name, long v) {
            header(TAG_LONG, name);
            run(() -> out.writeLong(v));
        }

        void floatTag(String name, float v) {
            header(TAG_FLOAT, name);
            run(() -> out.writeFloat(v));
        }

        void stringTag(String name, String v) {
            header(TAG_STRING, name);
            rawString(v);
        }

        void intArrayTag(String name, int[] v) {
            header(TAG_INT_ARRAY, name);
            run(() -> {
                out.writeInt(v.length);
                for (int x : v) {
                    out.writeInt(x);
                }
            });
        }

        void longArrayTag(String name, long[] v) {
            header(TAG_LONG_ARRAY, name);
            run(() -> {
                out.writeInt(v.length);
                for (long x : v) {
                    out.writeLong(x);
                }
            });
        }

        void listHeader(String name, int elementType, int length) {
            header(TAG_LIST, name);
            run(() -> {
                out.writeByte(elementType);
                out.writeInt(length);
            });
        }

        /** Payload-only writers, for list elements (which carry no name or tag id). */
        void rawString(String v) {
            run(() -> out.writeUTF(v));
        }

        void rawDouble(double v) {
            run(() -> out.writeDouble(v));
        }

        void rawFloat(float v) {
            run(() -> out.writeFloat(v));
        }

        private void header(int type, String name) {
            run(() -> {
                out.writeByte(type);
                out.writeUTF(name);
            });
        }

        private void run(IoAction action) {
            try {
                action.run();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }

    @FunctionalInterface
    private interface IoAction {
        void run() throws IOException;
    }
}
