package org.alex_melan.strata.format.codec.dense;

import java.util.Arrays;
import java.util.List;
import org.alex_melan.strata.format.StrataFormatException;
import org.alex_melan.strata.format.nbt.Tag;
import org.jspecify.annotations.Nullable;

/**
 * Codes the block states of all sections of a chunk, from the bottom up, row by row. A block is predicted from its
 * neighbours that are already known (below, west, north and the diagonals): "is it the same as the likeliest of them?
 * as the next?" Only if it is none of them it is looked up among the states used recently, or named.
 *
 * <p>Most rows and most cells need no thought: where all neighbours agree, one decision covers a whole row.
 */
final class BlockCoder {

    private static final int SET_SECTION = 30;
    private static final int SET_ROW = 32;
    private static final int SET_EASY = 33; // and 34
    private static final int SET_RECENT = 35; // to 40
    private static final int SET_STATE = 41;
    private static final int SET_LITERAL = 42; // and 43
    private static final int SET_PALETTE = 44; // to 47

    /** The view has two cells of margin at the west, north and bottom and one at the east and south. */
    private static final int ROW = 19;

    private static final int LAYER = ROW * ROW;
    private static final int RECENT = 48;
    private static final int RECENT_TRIES = 24;

    private final Contexts cm;
    private final CellPredictor cells;
    private final StateTable states;
    private final byte[] materials;
    private final int stone;
    private final int deepslate;
    private final int bedrock;

    private NbtCoder nbt;
    private Gradient gradient;
    private int chunkX;
    private int chunkZ;
    private int sections;
    private int minY;
    private @Nullable List<Tag> literalTags;
    private int literals;
    private byte[][] literalBytes = new byte[8][];
    private int[] literalTypes = new int[8];

    /** The states of all cells, in the order y, z, x: what is coded. */
    char[] cell = new char[0];

    /**
     * The states as the predictions see them, with a margin of zeros: bedrock that the noise explains is hidden, and
     * in the transition from stone to deepslate both count as deepslate. Nothing is read here or in {@link #rows}
     * that has not been written in the same chunk, except the margins, which are never written.
     */
    private char[] view = new char[0];
    /** For each row the state that fills it (as seen in the view), or 0. */
    private char[] rows = new char[0];

    private final char[] recent = new char[RECENT];
    private int recentCount;
    private final int[] candidates = new int[8];

    BlockCoder(Contexts cm, CellPredictor cells, DenseModel model) {
        this.cm = cm;
        this.cells = cells;
        this.states = model.states;
        this.materials = model.materials;
        this.stone = states.indexOf("minecraft:stone");
        this.deepslate = states.indexOf("minecraft:deepslate[axis=y]");
        this.bedrock = states.indexOf("minecraft:bedrock");
    }

    /** Prepares for a chunk with so many sections, whose lowest cell is at {@code minY}. */
    void start(
            NbtCoder nbt,
            Gradient gradient,
            int chunkX,
            int chunkZ,
            int sections,
            int minY,
            @Nullable List<Tag> literalTags) {
        this.nbt = nbt;
        this.gradient = gradient;
        this.chunkX = chunkX;
        this.chunkZ = chunkZ;
        this.sections = sections;
        this.minY = minY;
        this.literalTags = literalTags;
        this.literals = 0;
        this.recentCount = 0;
        this.recent[0] = 0;
        if (sections * ChunkParts.CELLS > cell.length) {
            cell = new char[sections * ChunkParts.CELLS];
            view = new char[(sections * 16 + 2) * LAYER];
            rows = new char[(sections * 16 + 1) * 18];
        }
    }

    /** How many elements of {@link #cell} belong to the chunk. */
    int cellCount() {
        return sections * ChunkParts.CELLS;
    }

    private static int viewIndex(int y, int z, int x) {
        return (y + 2) * LAYER + (z + 2) * ROW + x + 2;
    }

    private static int rowIndex(int y, int z) {
        return (y + 1) * 18 + z + 1;
    }

    void code() throws StrataFormatException {
        int below = 0;
        boolean belowUniform = false;
        for (int s = 0; s < sections; s++) {
            int start = s * ChunkParts.CELLS;
            boolean uniform = !cm.decoding() && isUniform(start);
            int height = (minY >> 4) + s;
            cm.base[0] = Logistic.hash(below, belowUniform ? 301 : 302);
            cm.base[1] = Logistic.hash(height, belowUniform ? 303 : 304);
            cm.base[2] = Logistic.hash(below, height << 1 | (belowUniform ? 1 : 0));
            uniform = cm.flag(uniform, SET_SECTION, 3);
            if (uniform) {
                int state = cell[start];
                cm.base[0] = Logistic.hash(below, belowUniform ? 305 : 306);
                cm.base[1] = Logistic.hash(height, 307);
                cm.base[2] = Logistic.hash(below, height);
                if (cm.flag(state == below, SET_SECTION + 1, 3)) {
                    state = below;
                } else {
                    state = state(state, below, below, height);
                    remember(state);
                }
                fill(s, state);
                below = state;
            } else {
                for (int y = s * 16; y < s * 16 + 16; y++) {
                    layer(y);
                }
                below = cell[start + ChunkParts.CELLS - 1];
            }
            belowUniform = uniform;
        }
    }

    private boolean isUniform(int start) {
        for (int i = start + 1; i < start + ChunkParts.CELLS; i++) {
            if (cell[i] != cell[start]) {
                return false;
            }
        }
        return true;
    }

    private void fill(int section, int state) {
        int start = section * ChunkParts.CELLS;
        Arrays.fill(cell, start, start + ChunkParts.CELLS, (char) state);
        for (int y = section * 16; y < section * 16 + 16; y++) {
            for (int z = 0; z < 16; z++) {
                int at = viewIndex(y, z, 0);
                Arrays.fill(view, at, at + 16, (char) state);
                rows[rowIndex(y, z)] = (char) state;
            }
        }
    }

    private void layer(int y) throws StrataFormatException {
        int height = minY + y;
        boolean mixed = gradient.deepslateLayer(height);
        boolean dithered = gradient.bedrockLayer(height, minY);
        if (height > 0 && !mixed && gradient.deepslateLayer(height - 1)) {
            replace(y - 2, deepslate, stone);
            replace(y - 1, deepslate, stone);
        }
        for (int z = 0; z < 16; z++) {
            boolean broken = false;
            brokenUntil = 0;
            if (!dithered) {
                int d = rows[rowIndex(y - 1, z)];
                if (d != 0
                        && (z == 0 || d == rows[rowIndex(y, z - 1)] && d == rows[rowIndex(y - 1, z - 1)])
                        && (z == 15 || d == rows[rowIndex(y - 1, z + 1)])) {
                    if (row(y, z, d, height, mixed)) {
                        continue;
                    }
                    broken = true;
                }
            }
            for (int x = 0; x < 16; ) {
                x = cell(y, z, x, height, mixed, dithered, broken);
            }
            int at = viewIndex(y, z, 0);
            int first = view[at];
            for (int x = 1; x < 16 && first != 0; x++) {
                if (view[at + x] != first) {
                    first = 0;
                }
            }
            rows[rowIndex(y, z)] = (char) first;
        }
    }

    private void replace(int y, int from, int to) {
        if (y < 0) {
            return;
        }
        for (int z = 0; z < 16; z++) {
            int at = viewIndex(y, z, 0);
            for (int x = 0; x < 16; x++) {
                if (view[at + x] == from) {
                    view[at + x] = (char) to;
                }
            }
            if (rows[rowIndex(y, z)] == from) {
                rows[rowIndex(y, z)] = (char) to;
            }
        }
    }

    /** Codes whether the whole row is what its neighbours are. */
    private boolean row(int y, int z, int state, int height, boolean mixed) {
        int start = y << 8 | z << 4;
        boolean same = !cm.decoding();
        for (int x = 0; x < 16 && same; x++) {
            same = cell[start + x] == (mixed && state == deepslate ? expected(x, height, z) : state);
        }
        int more = (y > 1 && rows[rowIndex(y - 2, z)] == state ? 1 : 0)
                | (z > 1 && rows[rowIndex(y, z - 2)] == state ? 2 : 0)
                | (z == 0 ? 4 : 0)
                | (z == 15 ? 8 : 0);
        cm.base[0] = Logistic.hash(state, height | 0x10000);
        cm.base[1] = Logistic.hash(state, more | 0x20000);
        cm.base[2] = Logistic.hash(state, height >> 3 << 4 | more | 0x40000);
        if (!cm.flag(same, SET_ROW, 3)) {
            return false;
        }
        for (int x = 0; x < 16; x++) {
            cell[start + x] = (char) (mixed && state == deepslate ? expected(x, height, z) : state);
        }
        int at = viewIndex(y, z, 0);
        Arrays.fill(view, at, at + 16, (char) state);
        rows[rowIndex(y, z)] = (char) state;
        return true;
    }

    private int expected(int x, int height, int z) {
        return gradient.deepslate(chunkX * 16 + x, height, chunkZ * 16 + z) ? deepslate : stone;
    }

    /** Codes the cell at {@code x}, and with it those after it that are as predictable; returns the next one. */
    private int cell(int y, int z, int x, int height, boolean mixed, boolean dithered, boolean broken)
            throws StrataFormatException {
        int index = y << 8 | z << 4 | x;
        int at = viewIndex(y, z, x);
        char[] view = this.view;
        int w = view[at - 1];
        int n = view[at - ROW];
        int d = view[at - LAYER];
        int nw = view[at - ROW - 1];
        int ne = view[at - ROW + 1];
        int dw = view[at - LAYER - 1];
        int dn = view[at - LAYER - ROW];
        int de = view[at - LAYER + 1];
        int ds = view[at - LAYER + ROW];
        int edge = (x == 0 ? 1 : 0) | (z == 0 ? 2 : 0) | (x == 15 ? 4 : 0) | (z == 15 ? 8 : 0);

        if (!dithered && agree(d, w, n, nw, ne, dw, dn, de, ds)) {
            if (x >= brokenUntil) {
                int length = 1;
                while (x + length < 16 && continues(at + length, d, z)) {
                    length++;
                }
                if (run(index, at, length, x, z, height, d, mixed, broken)) {
                    return x + length;
                }
                brokenUntil = x + length;
            }
            int state = mixed && d == deepslate ? expected(x, height, z) : d;
            int more = (view[at - 2] == d ? 1 : 0)
                    | (view[at - 2 * ROW] == d ? 2 : 0)
                    | (view[at - 2 * LAYER] == d ? 4 : 0);
            int left = brokenUntil - x;
            cm.base[0] = Logistic.hash(d, height << 1 | 0x80000);
            cm.base[1] = Logistic.hash(d, edge << 4 | more | 0x100000);
            cm.base[2] = Logistic.hash(d, left | 0x200000);
            if (cm.flag(cell[index] == state, SET_EASY, 3)) {
                set(index, at, state, d, false);
                if (left == 1) {
                    brokenUntil = 0;
                }
                return x + 1;
            }
            brokenUntil = 0;
            candidates[0] = d;
            state = other(cell[index], 1, mixed, state, d, d, height);
            set(index, at, state, mixed && state == stone ? deepslate : state, false);
            return x + 1;
        }
        hard(index, at, x, z, height, mixed, dithered, edge, w, n, d, nw, ne, dw, dn, de, ds);
        return x + 1;
    }

    /** The end of a run that is known not to be uniform; its cells are coded one by one. */
    private int brokenUntil;

    /** Whether a cell would be as predictable as the one before it, if that one is what its neighbours are. */
    private boolean continues(int at, int state, int z) {
        char[] view = this.view;
        int x = at + 1;
        return (z == 0 || view[at - LAYER - ROW] == state && (view[x - ROW] == state || view[x - ROW] == 0))
                && (z == 15 || view[at - LAYER + ROW] == state)
                && (view[x - LAYER] == state || view[x - LAYER] == 0);
    }

    /** Codes whether all cells of a run are what their neighbours are. */
    private boolean run(
            int index, int at, int length, int x, int z, int height, int state, boolean mixed, boolean broken) {
        boolean same = !cm.decoding();
        boolean rock = mixed && state == deepslate;
        for (int k = 0; k < length && same; k++) {
            same = cell[index + k] == (rock ? expected(x + k, height, z) : state);
        }
        char[] view = this.view;
        int more = (view[at - 2] == state ? 1 : 0)
                | (view[at - 2 * ROW] == state ? 2 : 0)
                | (view[at - 2 * LAYER] == state ? 4 : 0)
                | (broken ? 8 : 0)
                | (x == 0 ? 16 : 0)
                | (z == 0 || z == 15 ? 32 : 0);
        cm.base[0] = Logistic.hash(state, height << 5 | length | 0x1000000);
        cm.base[1] = Logistic.hash(state, more << 5 | length | 0x2000000);
        cm.base[2] = Logistic.hash(state, height >> 3 << 4 | more & 15 | 0x3000000);
        if (!cm.flag(same, SET_EASY + 1, 3)) {
            return false;
        }
        for (int k = 0; k < length; k++) {
            cell[index + k] = (char) (rock ? expected(x + k, height, z) : state);
            view[at + k] = (char) state;
        }
        remember(cell[index + length - 1]);
        return true;
    }

    private void hard(
            int index, int at, int x, int z, int height, boolean mixed, boolean dithered, int edge,
            int w, int n, int d, int nw, int ne, int dw, int dn, int de, int ds)
            throws StrataFormatException {
        int actual = cell[index];
        int zone = 0;
        int rock = deepslate;
        if (dithered) {
            zone = gradient.bedrock(chunkX * 16 + x, height, chunkZ * 16 + z, minY) ? 1 : 2;
        } else if (mixed) {
            rock = expected(x, height, z);
            zone = rock == deepslate ? 3 : 4;
        }
        int guess = guess(w, n, d, nw, dw, dn);
        int[] c = candidates;
        int count = 0;
        if (zone == 1) {
            c[count++] = bedrock;
        }
        if (guess != 0) {
            c[count++] = guess;
        }
        int next = 0;
        for (int k = 0; ; k++) {
            while (k == count && next < 7) {
                count = add(c, count, switch (next++) {
                    case 0 -> w;
                    case 1 -> n;
                    case 2 -> d;
                    case 3 -> de;
                    case 4 -> ds;
                    case 5 -> ne;
                    default -> nw;
                });
            }
            if (k == count || k == 5) {
                break;
            }
            int candidate = c[k];
            int state = zone > 2 && candidate == deepslate ? rock : candidate;
            contexts(k, zone, candidate, at, height, edge, w, n, d, nw, ne, dw, dn, de, ds);
            int kind = Math.min(k, 2);
            int material = materials[Math.min(candidate, states.size())] & 0xFF;
            if (cells.bit(
                            actual == state ? 1 : 0,
                            (kind * 6 + zone) * 20 + shape,
                            (k == 0 ? 0 : 256) + material)
                    != 0) {
                set(index, at, state, candidate, dithered);
                return;
            }
        }
        int state = other(actual, count, mixed, rock, guess, d, height);
        set(index, at, state, mixed && state == stone ? deepslate : state, dithered);
    }

    private void set(int index, int at, int state, int seen, boolean dithered) {
        cell[index] = (char) state;
        view[at] = (char) (dithered && state == bedrock ? 0 : seen);
        remember(state);
    }

    /** The likeliest neighbour: along the axis in which the edge between two materials seems to run. */
    private static int guess(int w, int n, int d, int nw, int dw, int dn) {
        if (w == 0 && n == 0) {
            return d;
        }
        if (w == 0) {
            return d == dn && d != 0 ? n : d == 0 ? n : d;
        }
        if (n == 0) {
            return d == dw && d != 0 ? w : d == 0 ? w : d;
        }
        if (w == n) {
            return w;
        }
        if (d == w || d == n) {
            return d;
        }
        if (nw == n) {
            return w;
        }
        if (nw == w) {
            return n;
        }
        return d != 0 ? d : w;
    }

    /** Whether all neighbours that exist are the same as {@code g}, the one below. */
    private static boolean agree(int g, int w, int n, int nw, int ne, int dw, int dn, int de, int ds) {
        return g != 0
                && (w == g || w == 0)
                && (n == g || n == 0)
                && (nw == g || nw == 0)
                && (ne == g || ne == 0)
                && (dw == g || dw == 0)
                && (dn == g || dn == 0)
                && (de == g || de == 0)
                && (ds == g || ds == 0);
    }

    private static int add(int[] c, int count, int state) {
        if (state == 0) {
            return count;
        }
        for (int i = 0; i < count; i++) {
            if (c[i] == state) {
                return count;
            }
        }
        c[count] = state;
        return count + 1;
    }

    private int shape;

    private void contexts(
            int k, int zone, int c, int at, int height, int edge,
            int w, int n, int d, int nw, int ne, int dw, int dn, int de, int ds) {
        char[] view = this.view;
        int near = (d == c ? 1 : 0) | (w == c ? 2 : 0) | (n == c ? 4 : 0) | (nw == c ? 8 : 0) | (dw == c ? 16 : 0)
                | (dn == c ? 32 : 0) | (de == c ? 64 : 0) | (ds == c ? 128 : 0) | (ne == c ? 256 : 0);
        int dd = view[at - 2 * LAYER];
        int far = (view[at - 2] == c ? 1 : 0)
                | (view[at - 2 * ROW] == c ? 2 : 0)
                | (dd == c ? 4 : 0)
                | (view[at - LAYER + ROW + 1] == c ? 8 : 0)
                | (view[at - LAYER - ROW - 1] == c ? 16 : 0)
                | (view[at - LAYER - ROW + 1] == c ? 32 : 0)
                | (view[at - LAYER + ROW - 1] == c ? 64 : 0);
        int other = d != c && d != 0 ? d
                : w != c && w != 0 ? w
                : n != c && n != 0 ? n
                : nw != c && nw != 0 ? nw
                : de != c && de != 0 ? de
                : ds != c ? ds : 0;
        int salt = (k * 8 + zone + 1) * 0x2C1B3C6D;
        int hc = c * 0x297A2D39 + salt;
        int hd = d * 0x7F4A7C15;
        int hwn = w * 0x3C6EF372 + n * 0x1B873593;
        int hnear = near * 0x5851F42D;
        int hall = hnear + far * 0x14057B7F;
        cells.frozen0 = mix(hall + salt + edge * 0x2545F491);
        cells.frozen1 = mix(hall + hc + 0x11111111);
        cells.frozen2 = mix(hc + hd + hwn + de * 0x4C957F2D + ds * 0x6A09E667 + 0x22222222);
        cells.frozen3 = mix(hnear + hc + other * 0x1B56C4E9 + dd * 0x4C957F2D + 0x33333333);
        cells.adaptive0 = mix(hc + hd + hwn + 0x44444444);
        cells.adaptive1 = mix((near & 7) * 0x5851F42D + hc + 0x55555555);
        shape = Integer.bitCount(near) * 2 + (edge != 0 ? 1 : 0);
    }

    private static int mix(int x) {
        x ^= x >>> 15;
        x *= 0x85EBCA6B;
        return x ^ x >>> 13;
    }

    /** Codes a state that none of the neighbours has. */
    private int other(int actual, int count, boolean mixed, int rock, int guess, int d, int height)
            throws StrataFormatException {
        int tried = 0;
        next:
        for (int k = 0; k < recentCount && tried < RECENT_TRIES; k++) {
            int state = recent[k];
            for (int i = 0; i < count; i++) {
                if (state == (mixed && candidates[i] == deepslate ? rock : candidates[i])) {
                    continue next;
                }
            }
            cm.base[0] = Logistic.hash(state, guess << 1 | 0x1000001);
            cm.base[1] = Logistic.hash(state, tried | 0x2000000);
            cm.base[2] = Logistic.hash(state, height >> 2 | 0x4000000);
            cm.base[3] = Logistic.hash(state, d << 1 | 0x8000001);
            if (cm.flag(actual == state, SET_RECENT + Math.min(tried / 2, 5), 4)) {
                return state;
            }
            tried++;
        }
        return state(actual, guess, d, height >> 4);
    }

    private void remember(int state) {
        char[] recent = this.recent;
        if (recent[0] == state) {
            return;
        }
        int k = 1;
        while (k < recentCount && recent[k] != state) {
            k++;
        }
        if (k >= recentCount) {
            recentCount = Math.min(recentCount + 1, RECENT);
            k = recentCount - 1;
        }
        System.arraycopy(recent, 0, recent, 1, k);
        recent[0] = (char) state;
    }

    /** Names a state: its number in the table, or a palette entry that the table does not have. */
    private int state(int state, int guess, int d, int height) throws StrataFormatException {
        int known = state <= states.size() ? state : 0;
        cm.base[0] = 310;
        cm.base[1] = Logistic.hash(guess, 311);
        cm.base[2] = Logistic.hash(d, 312);
        cm.base[3] = Logistic.hash(height, 313);
        known = cm.tree(known, 16, SET_STATE, 4);
        if (known > states.size()) {
            throw new StrataFormatException("Damaged dense chunk: no such block state");
        }
        if (known != 0) {
            return known;
        }
        cm.base[0] = 314;
        int index = (int) cm.number(state - states.size() - 1, SET_LITERAL, 1);
        if (index < 0 || index > literals || states.size() + 1 + index > Character.MAX_VALUE) {
            throw new StrataFormatException("Damaged dense chunk: no such palette entry");
        }
        if (index == literals) {
            if (literals == literalBytes.length) {
                literalBytes = Arrays.copyOf(literalBytes, literals * 2);
                literalTypes = Arrays.copyOf(literalTypes, literals * 2);
            }
            Tag tag = literalTags == null ? null : literalTags.get(index);
            int type = nbt.type(tag == null ? 0 : tag.typeId(), 315);
            NbtOut out = new NbtOut(1 << 20);
            nbt.literal(type, tag, out);
            literalTypes[index] = type;
            literalBytes[index] = Arrays.copyOf(out.buffer(), out.size());
            literals++;
        }
        return states.size() + 1 + index;
    }

    /**
     * Codes the order of a section's palette; the states in it are known by now. Minecraft lists them in the order of
     * their first appearance.
     */
    int[] palette(int section, int @Nullable [] actual) throws StrataFormatException {
        int[] natural = new int[64];
        int count = 0;
        boolean[] seen = paletteSeen;
        int start = section * ChunkParts.CELLS;
        int previous = -1;
        for (int i = start; i < start + ChunkParts.CELLS; i++) {
            int state = cell[i];
            if (state != previous && !seen[state]) {
                seen[state] = true;
                if (count == natural.length) {
                    natural = Arrays.copyOf(natural, count * 2);
                }
                natural[count++] = state;
            }
            previous = state;
        }
        natural = Arrays.copyOf(natural, count);
        for (int state : natural) {
            seen[state] = false;
        }
        cm.base[0] = 320;
        cm.base[1] = Logistic.hash(count == 1 ? 1 : 0, 321);
        if (cm.flag(actual != null && Arrays.equals(actual, natural), SET_PALETTE, 2)) {
            return natural;
        }
        cm.base[0] = 322;
        cm.base[1] = Logistic.hash(count, 323);
        long size = count + cm.number(actual == null ? 0 : actual.length - count, SET_PALETTE + 1, 2);
        if (size < count || size > ChunkParts.CELLS) {
            throw new StrataFormatException("Damaged dense chunk: palette of " + size + " entries");
        }
        int[] order = new int[(int) size];
        int left = count;
        for (int i = 0; i < order.length; i++) {
            int position = 0;
            while (actual != null && position < left && natural[position] != actual[i]) {
                position++;
            }
            position = PaletteOrder.next(cm, position == left ? -1 : position, left, SET_PALETTE + 2, 324);
            if (position < 0) {
                order[i] = state(actual == null ? 0 : actual[i], 0, 0, 0);
            } else {
                order[i] = natural[position];
                System.arraycopy(natural, position + 1, natural, position, left - position - 1);
                left--;
            }
        }
        if (left != 0) {
            throw new StrataFormatException("Damaged dense chunk: the palette lacks a state");
        }
        return order;
    }

    /** Codes the notation of a section's palette; mostly that of the section before. */
    int form(int form, int previous) throws StrataFormatException {
        cm.base[0] = Logistic.hash(previous, 326);
        cm.base[1] = 327;
        form = cm.tree(form, 2, SET_PALETTE + 1, 2);
        if (form >= StateTable.FORMS) {
            throw new StrataFormatException("Damaged dense chunk: no such palette notation");
        }
        return form;
    }

    /** Writes a section's {@code data} field: the cells as indexes into the palette. */
    void pack(NbtOut out, int section, int[] palette) throws StrataFormatException {
        char[] index = paletteIndex;
        for (int i = 0; i < palette.length; i++) {
            index[palette[i]] = (char) i;
        }
        int bits = ChunkParts.bits(palette.length, 4);
        int perLong = 64 / bits;
        out.u8(Tag.TYPE_LONG_ARRAY);
        out.string("data");
        out.number((ChunkParts.CELLS + perLong - 1) / perLong, 4);
        int start = section * ChunkParts.CELLS;
        int end = start + ChunkParts.CELLS;
        for (int i = start; i < end; i += perLong) {
            long word = 0;
            int n = Math.min(perLong, end - i);
            for (int k = 0; k < n; k++) {
                word |= (long) index[cell[i + k]] << k * bits;
            }
            out.number(word, 8);
        }
    }

    private final char[] paletteIndex = new char[1 << 16];
    private final boolean[] paletteSeen = new boolean[1 << 16];

    boolean isPlain(int state, int form) {
        return state <= states.size() ? states.plain(state, form) : literalTypes[state - states.size() - 1] == Tag.TYPE_STRING;
    }

    byte[] entry(int state, int form) throws StrataFormatException {
        return state <= states.size() ? states.entry(state, form) : literalBytes[state - states.size() - 1];
    }
}
