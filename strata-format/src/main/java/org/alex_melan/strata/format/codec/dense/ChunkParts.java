package org.alex_melan.strata.format.codec.dense;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.alex_melan.strata.format.StrataFormatException;
import org.alex_melan.strata.format.nbt.ArrayTags.ByteArrayTag;
import org.alex_melan.strata.format.nbt.ArrayTags.LongArrayTag;
import org.alex_melan.strata.format.nbt.CompoundTag;
import org.alex_melan.strata.format.nbt.ListTag;
import org.alex_melan.strata.format.nbt.NumericTags.ByteTag;
import org.alex_melan.strata.format.nbt.StringTag;
import org.alex_melan.strata.format.nbt.Tag;
import org.jspecify.annotations.Nullable;

/**
 * The encoder's view of a chunk: which of its parts have exactly the form that Minecraft writes and that the models
 * for blocks, biomes, light and height maps can give back. Whatever has not is left to {@link NbtCoder}.
 */
final class ChunkParts {

    static final int CELLS = 4096;
    static final int BIOME_CELLS = 64;
    static final int LIGHT_BYTES = 2048;
    /** Height maps with nine bits a value: worlds 256 to 511 blocks high. */
    static final int HEIGHTMAP_LONGS = 37;

    static final int HEIGHTMAP_BITS = 9;

    /** One section's blocks: the state of every cell and the palette's order. */
    record Blocks(char[] cells, int[] palette, int form) {}

    /** One section's biomes: every entry of the palette is used. */
    record Biomes(String[] palette, byte[] cells) {}

    private final Blocks[] blocks;
    private final Biomes[] biomes;
    private final byte[][][] light;
    private int first;
    private final Set<Tag> heightmaps = Collections.newSetFromMap(new IdentityHashMap<>());
    private final List<LongArrayTag> heightmapList = new ArrayList<>();
    /**
     * Palette entries that the state table does not know; the states after its last one stand for them, in the order
     * in which {@link BlockCoder} meets them: first those in the cells, from the bottom up, then unused ones.
     */
    final List<Tag> literals = new ArrayList<>();

    ChunkParts(CompoundTag root, StateTable states) throws StrataFormatException {
        List<Tag> sections = root.get("sections") instanceof ListTag l ? l.elements() : List.of();
        int n = sections.size();
        blocks = new Blocks[n];
        biomes = new Biomes[n];
        light = new byte[2][n][];
        Map<Key, Integer> literalIndex = new HashMap<>();
        Set<Integer> heights = new HashSet<>();
        boolean contiguous = true;
        Integer previous = null;
        for (int i = 0; i < n; i++) {
            if (!(sections.get(i) instanceof CompoundTag s) || !(s.get("Y") instanceof ByteTag y)) {
                contiguous = false;
                continue;
            }
            contiguous &= heights.add((int) y.value());
            if (s.containsKey("block_states")) {
                blocks[i] = blocks(s.get("block_states"), states, literalIndex);
                contiguous &= blocks[i] != null && (previous == null || y.value() == previous + 1);
                if (previous == null) {
                    first = y.value();
                }
                previous = (int) y.value();
            }
            if (s.containsKey("biomes")) {
                biomes[i] = biomes(s.get("biomes"));
            }
            light[0][i] = light(s.get("BlockLight"));
            light[1][i] = light(s.get("SkyLight"));
        }
        if (!contiguous || previous == null) {
            Arrays.fill(blocks, null);
            Arrays.fill(biomes, null);
            light[0] = new byte[n][];
            light[1] = new byte[n][];
            return;
        }
        if (literals.size() > 1) {
            sortLiterals(states.size() + 1);
        }
        for (int i = 0; i < n; i++) {
            // Light can be modelled up to one section above and below the blocks.
            int y = ((ByteTag) ((CompoundTag) sections.get(i)).get("Y")).value();
            if (y < first - 1 || y > previous + 1) {
                light[0][i] = null;
                light[1][i] = null;
            }
        }
        if (root.get("Heightmaps") instanceof CompoundTag maps) {
            for (Tag map : maps.entries().values()) {
                if (map instanceof LongArrayTag m && isStandardHeightmap(m.value()) && heightmaps.add(m)) {
                    heightmapList.add(m);
                }
            }
        }
    }

    private void sortLiterals(int firstLiteral) {
        List<Tag> before = List.copyOf(literals);
        literals.clear();
        int[] now = new int[before.size()];
        Arrays.fill(now, -1);
        for (Blocks b : blocks) {
            for (int i = 0; b != null && i < CELLS; i++) {
                b.cells[i] = (char) literal(b.cells[i], firstLiteral, before, now);
            }
        }
        for (Blocks b : blocks) {
            for (int i = 0; b != null && i < b.palette.length; i++) {
                b.palette[i] = literal(b.palette[i], firstLiteral, before, now);
            }
        }
    }

    /** The new number of a state, which it gets when it is asked for the first time. */
    private int literal(int state, int firstLiteral, List<Tag> before, int[] now) {
        int index = state - firstLiteral;
        if (index < 0) {
            return state;
        }
        if (now[index] < 0) {
            now[index] = literals.size();
            literals.add(before.get(index));
        }
        return firstLiteral + now[index];
    }

    /** An array as a map key. */
    private record Key(byte[] bytes) {
        @Override
        public boolean equals(Object o) {
            return o instanceof Key k && Arrays.equals(bytes, k.bytes);
        }

        @Override
        public int hashCode() {
            return Arrays.hashCode(bytes);
        }
    }

    /** How many sections have blocks that can be modelled. */
    int sections() {
        int n = 0;
        for (Blocks b : blocks) {
            n += b == null ? 0 : 1;
        }
        return n;
    }

    /** The states of all sections with blocks. */
    char[] allBlocks() {
        char[] all = new char[sections() * CELLS];
        int at = 0;
        for (Blocks b : blocks) {
            if (b != null) {
                System.arraycopy(b.cells, 0, all, at, CELLS);
                at += CELLS;
            }
        }
        return all;
    }

    /** The states of the lowest section with blocks, or null. */
    char @Nullable [] lowestBlocks() {
        for (Blocks b : blocks) {
            if (b != null) {
                return b.cells;
            }
        }
        return null;
    }

    /** The height of the lowest section with blocks, in sections. */
    int lowestSection() {
        return first;
    }

    boolean hasBlocks(int section) {
        return blocks[section] != null;
    }

    boolean hasBiomes(int section) {
        return biomes[section] != null;
    }

    boolean hasLight(int section, boolean sky) {
        return light[sky ? 1 : 0][section] != null;
    }

    boolean isHeightmap(@Nullable Tag tag) {
        return tag != null && heightmaps.contains(tag);
    }

    Blocks blocks(int section) {
        return blocks[section];
    }

    Biomes biomes(int section) {
        return biomes[section];
    }

    byte[] light(int section, boolean sky) {
        return light[sky ? 1 : 0][section];
    }

    /** The height maps in the order in which the walk meets them. */
    long[] heightmap(int index) {
        return heightmapList.get(index).value();
    }

    private static byte @Nullable [] light(@Nullable Tag tag) {
        return tag instanceof ByteArrayTag a && a.length() == LIGHT_BYTES ? a.value() : null;
    }

    private static boolean isStandardHeightmap(long[] map) {
        if (map.length != HEIGHTMAP_LONGS) {
            return false;
        }
        for (int i = 0; i < HEIGHTMAP_LONGS; i++) {
            if (map[i] >>> (i == HEIGHTMAP_LONGS - 1 ? 4 * HEIGHTMAP_BITS : 63) != 0) {
                return false;
            }
        }
        return true;
    }

    private @Nullable Blocks blocks(@Nullable Tag tag, StateTable states, Map<Key, Integer> literalIndex)
            throws StrataFormatException {
        if (!(tag instanceof CompoundTag c) || !(c.get("palette") instanceof ListTag palette) || palette.isEmpty()) {
            return null;
        }
        int[] indexes = indexes(c, palette.size(), CELLS, 4);
        if (indexes == null) {
            return null;
        }
        int[] ids = new int[palette.size()];
        Set<Integer> distinct = new HashSet<>();
        int form = -1;
        for (int candidate = 0; candidate < StateTable.FORMS && form < 0; candidate++) {
            form = isForm(palette, candidate, states) ? candidate : -1;
        }
        if (form < 0) {
            return null;
        }
        for (int i = 0; i < ids.length; i++) {
            Tag entry = palette.get(i);
            int id = states.lookup(entry);
            if (id == 0) {
                Tag bare = unwrap(entry);
                Key key = new Key(NbtCoder.payload(new ListTag().add(bare)));
                Integer known = literalIndex.get(key);
                if (known == null) {
                    known = literals.size();
                    literalIndex.put(key, known);
                    literals.add(bare);
                }
                id = states.size() + 1 + known;
            }
            if (id > Character.MAX_VALUE || !distinct.add(id)) {
                return null;
            }
            ids[i] = id;
        }
        char[] cells = new char[CELLS];
        for (int i = 0; i < CELLS; i++) {
            cells[i] = (char) ids[indexes[i]];
        }
        return new Blocks(cells, ids, form);
    }

    /** Whether the notation gives back every entry and the list's element type. */
    private static boolean isForm(ListTag palette, int form, StateTable states) {
        boolean anyCompound = false;
        for (Tag entry : palette.elements()) {
            int id = states.lookup(entry);
            if (id != 0 && !states.spells(entry, id, form)) {
                return false;
            }
            anyCompound |= !(unwrap(entry) instanceof StringTag);
        }
        for (Tag entry : palette.elements()) {
            boolean wrapped = unwrap(entry) != entry;
            if (wrapped != (anyCompound && unwrap(entry) instanceof StringTag)) {
                return false;
            }
        }
        return palette.elementType() == (anyCompound ? Tag.TYPE_COMPOUND : Tag.TYPE_STRING);
    }

    /** Minecraft puts a string among compounds into a compound with an empty key. */
    private static Tag unwrap(Tag entry) {
        return entry instanceof CompoundTag c && c.size() == 1 && c.get("") instanceof StringTag s ? s : entry;
    }

    private static @Nullable Biomes biomes(@Nullable Tag tag) {
        if (!(tag instanceof CompoundTag c)
                || !(c.get("palette") instanceof ListTag palette)
                || palette.isEmpty()
                || palette.elementType() != Tag.TYPE_STRING) {
            return null;
        }
        int[] indexes = indexes(c, palette.size(), BIOME_CELLS, 1);
        if (indexes == null) {
            return null;
        }
        String[] names = new String[palette.size()];
        for (int i = 0; i < names.length; i++) {
            names[i] = ((StringTag) palette.get(i)).value();
        }
        if (new HashSet<>(Arrays.asList(names)).size() != names.length) {
            return null;
        }
        byte[] cells = new byte[BIOME_CELLS];
        boolean[] used = new boolean[names.length];
        for (int i = 0; i < BIOME_CELLS; i++) {
            cells[i] = (byte) indexes[i];
            used[indexes[i]] = true;
        }
        for (boolean u : used) {
            if (!u) {
                return null;
            }
        }
        return new Biomes(names, cells);
    }

    static int bits(int paletteSize, int least) {
        return Math.max(least, 32 - Integer.numberOfLeadingZeros(paletteSize - 1));
    }

    /** Unpacks the {@code data} of a paletted container; null if there is anything unusual about it. */
    private static int @Nullable [] indexes(CompoundTag container, int paletteSize, int cells, int leastBits) {
        Tag data = container.get("data");
        if (container.size() != (data == null ? 1 : 2) || paletteSize > cells) {
            return null;
        }
        if (paletteSize == 1) {
            return data == null ? new int[cells] : null;
        }
        if (!(data instanceof LongArrayTag tag)) {
            return null;
        }
        long[] longs = tag.value();
        int bits = bits(paletteSize, leastBits);
        int perLong = 64 / bits;
        if (longs.length != (cells + perLong - 1) / perLong) {
            return null;
        }
        int[] out = new int[cells];
        long mask = (1L << bits) - 1;
        int cell = 0;
        for (long word : longs) {
            for (int k = 0; k < perLong && cell < cells; k++) {
                int index = (int) (word & mask);
                if (index >= paletteSize) {
                    return null;
                }
                out[cell++] = index;
                word >>>= bits;
            }
            if (word != 0) {
                return null;
            }
        }
        return out;
    }
}
