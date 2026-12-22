package org.alex_melan.strata.format.codec.dense;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.alex_melan.strata.format.nbt.ArrayTags.ByteArrayTag;
import org.alex_melan.strata.format.nbt.ArrayTags.LongArrayTag;
import org.alex_melan.strata.format.nbt.CompoundTag;
import org.alex_melan.strata.format.nbt.ListTag;
import org.alex_melan.strata.format.nbt.NbtIo;
import org.alex_melan.strata.format.nbt.NumericTags.ByteTag;
import org.alex_melan.strata.format.nbt.NumericTags.IntTag;
import org.alex_melan.strata.format.nbt.NumericTags.LongTag;
import org.alex_melan.strata.format.nbt.NumericTags.ShortTag;
import org.alex_melan.strata.format.nbt.StringTag;
import org.alex_melan.strata.format.nbt.Tag;

/** Invented chunks in exactly the form that Minecraft gives them: hills over stone and deepslate, caves, some trees. */
final class TestChunks {

    static final long WORLD_SEED = 12345;

    private static final List<String> HEIGHTMAPS =
            List.of("MOTION_BLOCKING", "MOTION_BLOCKING_NO_LEAVES", "OCEAN_FLOOR", "WORLD_SURFACE");

    /** The notations of a palette entry, see {@link StateTable}. */
    enum Notation {
        CLASSIC,
        SHORT,
        LONG
    }

    /** What to build; every combination is a legitimate chunk. */
    record Shape(int lowest, int sections, Notation notation, boolean light, boolean heightmaps, boolean strangers) {
        static final Shape OVERWORLD = new Shape(-4, 24, Notation.SHORT, true, true, false);
        static final Shape SMALL = new Shape(-4, 6, Notation.CLASSIC, true, true, false);
    }

    private TestChunks() {}

    static CompoundTag chunk(long seed, Shape shape) {
        Random rnd = new Random(seed);
        int chunkX = rnd.nextInt(200) - 100;
        int chunkZ = rnd.nextInt(200) - 100;
        int height = shape.sections * 16;
        int minY = shape.lowest * 16;
        String[] cells = terrain(rnd, chunkX, chunkZ, minY, height, shape.strangers);

        CompoundTag root = new CompoundTag()
                .put("DataVersion", new IntTag(4671))
                .put("xPos", new IntTag(chunkX))
                .put("yPos", new IntTag(shape.lowest))
                .put("zPos", new IntTag(chunkZ))
                .put("Status", new StringTag("minecraft:full"))
                .put("LastUpdate", new LongTag(rnd.nextInt(1_000_000)))
                .put("InhabitedTime", new LongTag(rnd.nextInt(5000)));
        ListTag sections = new ListTag();
        if (shape.light) {
            sections.add(new CompoundTag().put("Y", new ByteTag((byte) (shape.lowest - 1))));
        }
        for (int s = 0; s < shape.sections; s++) {
            CompoundTag section = new CompoundTag().put("Y", new ByteTag((byte) (shape.lowest + s)));
            section.put("block_states", blocks(cells, s, shape.notation));
            section.put("biomes", biomes(rnd, s));
            if (shape.light) {
                section.put("SkyLight", new ByteArrayTag(skyLight(cells, s, height)));
                if (s % 3 == 1) {
                    section.put("BlockLight", new ByteArrayTag(new byte[2048]));
                }
            }
            sections.add(section);
        }
        root.put("sections", sections);
        if (shape.heightmaps) {
            CompoundTag maps = new CompoundTag();
            for (String name : HEIGHTMAPS) {
                maps.put(name, new LongArrayTag(heightmap(cells, height)));
            }
            root.put("Heightmaps", maps);
        }
        root.put("block_entities", blockEntities(rnd, chunkX, chunkZ));
        ListTag ticks = new ListTag();
        for (int i = rnd.nextInt(5); i > 0; i--) {
            ticks.add(new CompoundTag()
                    .put("i", new StringTag("minecraft:water"))
                    .put("p", new IntTag(0))
                    .put("t", new IntTag(rnd.nextInt(20)))
                    .put("x", new IntTag(chunkX * 16 + rnd.nextInt(16)))
                    .put("y", new IntTag(rnd.nextInt(60)))
                    .put("z", new IntTag(chunkZ * 16 + rnd.nextInt(16))));
        }
        root.put("fluid_ticks", ticks);
        ListTag post = new ListTag();
        for (int s = 0; s < shape.sections; s++) {
            ListTag offsets = new ListTag();
            for (int i = rnd.nextInt(4); i > 0; i--) {
                offsets.add(new ShortTag((short) rnd.nextInt(4096)));
            }
            post.add(offsets);
        }
        root.put("PostProcessing", post);
        return root;
    }

    private static String[] terrain(Random rnd, int chunkX, int chunkZ, int minY, int height, boolean strangers) {
        Gradient noise = new Gradient(Gradient.OVERWORLD, WORLD_SEED);
        String[] cells = new String[height * 256];
        double phase = rnd.nextDouble() * 6;
        double cave = rnd.nextDouble() * 6;
        for (int i = 0; i < cells.length; i++) {
            int x = i & 15;
            int z = i >> 4 & 15;
            int k = i >> 8;
            int y = minY + k;
            double hills = 4 * Math.sin(x / 5.0 + phase) + 3 * Math.cos(z / 7.0);
            int surface = Math.min(height - 8, height / 3 + 40) + (int) hills;
            String state;
            if (k < 5 && noise.bedrock(chunkX * 16 + x, y, chunkZ * 16 + z, minY)) {
                state = "minecraft:bedrock";
            } else if (k > surface) {
                state = "minecraft:air";
            } else if (k == surface) {
                state = "minecraft:grass_block[snowy=false]";
            } else if (k > surface - 4) {
                state = "minecraft:dirt";
            } else if (Math.sin(x / 4.0 + cave) + Math.sin(y / 5.0) + Math.sin(z / 4.0) > 1.6) {
                state = y < -54 ? "minecraft:lava[level=0]" : "minecraft:cave_air";
            } else if (rnd.nextInt(300) == 0) {
                state = strangers ? "somemod:ore_" + rnd.nextInt(3) + "[lit=false]" : "minecraft:coal_ore";
            } else {
                boolean deep = y <= 0 || y < 8 && noise.deepslate(chunkX * 16 + x, y, chunkZ * 16 + z);
                state = deep ? "minecraft:deepslate[axis=y]" : "minecraft:stone";
            }
            cells[i] = state;
        }
        return cells;
    }

    private static CompoundTag blocks(String[] cells, int section, Notation notation) {
        List<String> palette = new ArrayList<>();
        int[] indexes = new int[4096];
        for (int i = 0; i < 4096; i++) {
            String state = cells[section * 4096 + i];
            int index = palette.indexOf(state);
            if (index < 0) {
                index = palette.size();
                palette.add(state);
            }
            indexes[i] = index;
        }
        return paletted(palette, indexes, notation);
    }

    /** A {@code block_states} compound. */
    static CompoundTag paletted(List<String> palette, int[] indexes, Notation notation) {
        CompoundTag result = new CompoundTag();
        ListTag entries = new ListTag();
        boolean mixed = notation == Notation.SHORT && !palette.stream().allMatch(TestChunks::isDefault);
        for (String state : palette) {
            Tag entry = entry(state, notation);
            entries.add(mixed && entry instanceof StringTag ? new CompoundTag().put("", entry) : entry);
        }
        result.put("palette", entries);
        if (palette.size() > 1) {
            result.put("data", new LongArrayTag(pack(indexes, Math.max(4, bits(palette.size())))));
        }
        return result;
    }

    private static boolean isDefault(String state) {
        return !state.startsWith("somemod:");
    }

    static Tag entry(String state, Notation notation) {
        int bracket = state.indexOf('[');
        String block = bracket < 0 ? state : state.substring(0, bracket);
        if (notation == Notation.SHORT && isDefault(state)) {
            return new StringTag(block);
        }
        CompoundTag entry = new CompoundTag().put(notation == Notation.CLASSIC ? "Name" : "id", new StringTag(block));
        if (bracket >= 0) {
            CompoundTag properties = new CompoundTag();
            for (String pair : state.substring(bracket + 1, state.length() - 1).split(",")) {
                int equals = pair.indexOf('=');
                properties.put(pair.substring(0, equals), new StringTag(pair.substring(equals + 1)));
            }
            entry.put(notation == Notation.CLASSIC ? "Properties" : "properties", properties);
        }
        return entry;
    }

    private static CompoundTag biomes(Random rnd, int section) {
        ListTag palette = new ListTag().add(new StringTag("minecraft:plains"));
        CompoundTag result = new CompoundTag().put("palette", palette);
        if (section % 5 == 2) {
            palette.add(new StringTag("minecraft:dripstone_caves")).add(new StringTag("somepack:moor"));
            int[] indexes = new int[64];
            for (int i = 0; i < 64; i++) {
                indexes[i] = i < 3 ? i : (i & 3) < 2 ? 0 : 1 + rnd.nextInt(2);
            }
            result.put("data", new LongArrayTag(pack(indexes, 2)));
        }
        return result;
    }

    private static byte[] skyLight(String[] cells, int section, int height) {
        byte[] light = new byte[2048];
        for (int i = 0; i < 4096; i++) {
            boolean open = true;
            for (int k = section * 4096 + i; k < height * 256 && open; k += 256) {
                open = cells[k].equals("minecraft:air");
            }
            light[i >> 1] |= (byte) (open ? 15 << (i & 1) * 4 : 0);
        }
        return light;
    }

    private static long[] heightmap(String[] cells, int height) {
        int[] heights = new int[256];
        for (int column = 0; column < 256; column++) {
            int y = height - 1;
            while (y >= 0 && cells[y << 8 | column].endsWith("air")) {
                y--;
            }
            heights[column] = y + 1;
        }
        return pack(heights, 9);
    }

    private static ListTag blockEntities(Random rnd, int chunkX, int chunkZ) {
        ListTag list = new ListTag();
        for (int i = rnd.nextInt(4); i > 0; i--) {
            CompoundTag chest = new CompoundTag()
                    .put("id", new StringTag("minecraft:chest"))
                    .put("x", new IntTag(chunkX * 16 + rnd.nextInt(16)))
                    .put("y", new IntTag(rnd.nextInt(80)))
                    .put("z", new IntTag(chunkZ * 16 + rnd.nextInt(16)))
                    .put("keepPacked", new ByteTag((byte) 0))
                    .put("CustomName", new StringTag("Сундук №" + rnd.nextInt(1000) + " \u0000 \uD83D\uDC8E"));
            ListTag items = new ListTag();
            for (int slot = 0; slot < 5; slot++) {
                items.add(new CompoundTag()
                        .put("Slot", new ByteTag((byte) slot))
                        .put("id", new StringTag("minecraft:diamond"))
                        .put("count", new IntTag(1 + rnd.nextInt(64))));
            }
            list.add(chest.put("Items", items));
        }
        return list;
    }

    static int bits(int paletteSize) {
        return 32 - Integer.numberOfLeadingZeros(paletteSize - 1);
    }

    static long[] pack(int[] values, int bits) {
        int perLong = 64 / bits;
        long[] longs = new long[(values.length + perLong - 1) / perLong];
        for (int i = 0; i < values.length; i++) {
            longs[i / perLong] |= (long) values[i] << i % perLong * bits;
        }
        return longs;
    }

    static byte[] bytes(CompoundTag root) {
        return bytes("", root);
    }

    static byte[] bytes(String name, CompoundTag root) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try {
            NbtIo.writeNamedRoot(new DataOutputStream(out), name, root);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return out.toByteArray();
    }

    static CompoundTag parse(byte[] raw) {
        try {
            return NbtIo.readNamedRoot(new DataInputStream(new ByteArrayInputStream(raw)));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
