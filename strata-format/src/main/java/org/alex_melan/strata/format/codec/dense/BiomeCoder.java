package org.alex_melan.strata.format.codec.dense;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.alex_melan.strata.format.StrataFormatException;
import org.jspecify.annotations.Nullable;

/** Codes the biomes of a chunk's sections, 4x4x4 cells each, from the bottom up: mostly they repeat what is below. */
final class BiomeCoder {

    private static final int SET_REPEAT = 50;
    private static final int SET_NEIGHBOUR = 51; // to 53
    private static final int SET_RECENT = 54;
    private static final int SET_ORDER = 55;
    private static final int SET_PERMUTATION = 56; // and 57

    private final Contexts cm;
    private final Names names;
    private final List<String> known = new ArrayList<>();
    private final Map<String, Integer> index = new HashMap<>();
    private final int[] below = new int[16];
    private final int[] cell = new int[ChunkParts.BIOME_CELLS];
    private final int[] hashes = new int[ChunkParts.BIOME_CELLS * 32 + 1];
    private boolean repeated;

    BiomeCoder(Contexts cm, Names names) {
        this.cm = cm;
        this.names = names;
        Arrays.fill(below, -1);
    }

    /** Codes the next section. */
    ChunkParts.Biomes section(ChunkParts.@Nullable Biomes in) throws StrataFormatException {
        if (in != null) {
            int[] ids = new int[in.palette().length];
            for (int i = 0; i < ids.length; i++) {
                ids[i] = index.getOrDefault(in.palette()[i], -2 - i);
            }
            for (int i = 0; i < cell.length; i++) {
                cell[i] = ids[in.cells()[i]];
            }
        }
        boolean repeat = below[0] >= 0;
        if (repeat) {
            for (int i = 0; i < cell.length && in != null && repeat; i++) {
                repeat = cell[i] == below[i & 15];
            }
            cm.base[0] = Logistic.hash(401, repeated ? 1 : 0);
            cm.base[1] = Logistic.hash(402, known.size());
            repeat = cm.flag(repeat, SET_REPEAT, 2);
        }
        repeated = repeat;
        for (int i = 0; i < cell.length; i++) {
            if (repeat) {
                cell[i] = below[i & 15];
            } else {
                String name = in == null ? null : in.palette()[in.cells()[i]];
                cell[i] = cell(i, name == null ? 0 : index.getOrDefault(name, -1), name);
            }
        }
        System.arraycopy(cell, 48, below, 0, 16);
        return order(in);
    }

    private int cell(int i, int actual, @Nullable String name) throws StrataFormatException {
        int x = i & 3;
        int z = i >> 2 & 3;
        int d = i >= 16 ? cell[i - 16] : below[i];
        int w = x > 0 ? cell[i - 1] : -1;
        int n = z > 0 ? cell[i - 4] : -1;
        int e = x < 3 ? i >= 16 ? cell[i - 15] : below[i + 1] : -1;
        int s = z < 3 ? i >= 16 ? cell[i - 12] : below[i + 4] : -1;
        int nw = x > 0 && z > 0 ? cell[i - 5] : -1;
        int[] candidates = {d, w, n, e, s};
        int tried = 0;
        for (int k = 0; k < candidates.length; k++) {
            int c = candidates[k];
            if (c < 0) {
                continue;
            }
            boolean repeated = false;
            for (int j = 0; j < k; j++) {
                repeated |= candidates[j] == c;
            }
            if (repeated) {
                continue;
            }
            int pattern = (d == c ? 1 : 0) | (w == c ? 2 : 0) | (n == c ? 4 : 0) | (e == c ? 8 : 0) | (s == c ? 16 : 0)
                    | (nw == c ? 32 : 0) | (w < 0 ? 64 : 0) | (n < 0 ? 128 : 0) | (d < 0 ? 256 : 0) | tried << 9;
            cm.base[0] = Logistic.hash(pattern, 403);
            cm.base[1] = Logistic.hash(pattern & 0xE07, i >> 4 | 0x1000);
            cm.base[2] = Logistic.hash(hashes[c], tried | 0x2000);
            if (cm.flag(actual == c, SET_NEIGHBOUR + Math.min(tried, 2), 3)) {
                return c;
            }
            tried++;
        }
        for (int c = known.size() - 1; c >= 0; c--) {
            if (c == d || c == w || c == n || c == e || c == s) {
                continue;
            }
            cm.base[0] = Logistic.hash(known.size() - c, 404);
            cm.base[1] = Logistic.hash(hashes[c], d < 0 ? 405 : hashes[d]);
            if (cm.flag(actual == c, SET_RECENT, 2)) {
                return c;
            }
        }
        int near = d >= 0 ? hashes[d] : w >= 0 ? hashes[w] : n >= 0 ? hashes[n] : 0;
        String added = names.code(
                name == null ? "" : name, Logistic.hash(near, 406), Logistic.hash(known.size(), 407), 408);
        if (index.containsKey(added)) {
            throw new StrataFormatException("Damaged dense chunk: biome named twice");
        }
        index.put(added, known.size());
        if (known.size() == hashes.length - 1) {
            throw new StrataFormatException("Damaged dense chunk: too many biomes");
        }
        hashes[known.size()] = added.hashCode();
        known.add(added);
        return known.size() - 1;
    }

    private ChunkParts.Biomes order(ChunkParts.@Nullable Biomes in) throws StrataFormatException {
        int[] natural = new int[ChunkParts.BIOME_CELLS];
        int count = 0;
        for (int c : cell) {
            int k = 0;
            while (k < count && natural[k] != c) {
                k++;
            }
            if (k == count) {
                natural[count++] = c;
            }
        }
        int[] order = Arrays.copyOf(natural, count);
        if (count > 1) {
            boolean same = in != null;
            for (int i = 0; i < count && same; i++) {
                same = known.get(natural[i]).equals(in.palette()[i]);
            }
            cm.base[0] = 409;
            if (!cm.flag(same, SET_ORDER, 1)) {
                int left = count;
                for (int i = 0; i < count; i++) {
                    int position = 0;
                    while (in != null && !known.get(natural[position]).equals(in.palette()[i])) {
                        position++;
                    }
                    position = PaletteOrder.next(cm, position, left, SET_PERMUTATION, 410);
                    if (position < 0) {
                        throw new StrataFormatException("Damaged dense chunk: no such palette position");
                    }
                    order[i] = natural[position];
                    System.arraycopy(natural, position + 1, natural, position, left - position - 1);
                    left--;
                }
            }
        }
        String[] palette = new String[count];
        byte[] cells = new byte[cell.length];
        for (int k = 0; k < count; k++) {
            palette[k] = known.get(order[k]);
            for (int i = 0; i < cell.length; i++) {
                if (cell[i] == order[k]) {
                    cells[i] = (byte) k;
                }
            }
        }
        return new ChunkParts.Biomes(palette, cells);
    }
}
