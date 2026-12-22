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
    private static final int SET_RUN = 33; // and 34
    private static final int SET_RECENT = 35; // to 40
    private static final int SET_STATE = 41;
    private static final int SET_LITERAL = 42; // and 43
    private static final int SET_PALETTE = 44;
    private static final int SET_PALETTE_SIZE = 45; // and 46
    private static final int SET_PALETTE_ENTRY = 47; // and 48
    private static final int SET_FORM = 49;

    /**
     * The neighbours of a cell as bits of a mask, in the order in which they are candidates when the mask is rotated by
     * {@link #ROTATE}: w, n, d, d-s, d-n, n-e, d-e, n-w, d-w (d is down). Bits 0 to 15 stand for x-1, 16 to 31 for x
     * and 32 to 47 for x+1.
     */
    private static final int ROTATE = 16;

    private static final long WEST = 1L << 16;
    private static final long NORTH = 1L << 17;
    private static final long BELOW = 1L << 18;
    private static final long NEAR = WEST | NORTH | BELOW | 3L << 19 | 3L << 33 | 3L << 1;
    /** In addition to the near ones: w-w, n-n, d-d and the other corners of the layer below. */
    private static final int WEST_2 = 0;

    private static final int NORTH_2 = 21;
    private static final int BELOW_2 = 22;
    private static final long LANES = 0x0000FFFFFFFFFFFFL;
    /** For each bit of a rotated mask the distance to that neighbour. */
    private static final int[] DISTANCE = new int[64];

    /** For each x and z of a cell the sides of the chunk at which it lies. */
    private static final byte[] EDGES = new byte[256];
    /** For each pattern of equal neighbours the one that is likeliest right: 0 west, 1 north, 2 below. */
    private static final byte[] GUESS = new byte[1 << 10];

    static {
        for (int i = 0; i < 256; i++) {
            int x = i & 15;
            int z = i >> 4;
            EDGES[i] = (byte) ((x == 0 ? 1 : 0) | (z == 0 ? 2 : 0) | (x == 15 ? 4 : 0) | (z == 15 ? 8 : 0));
        }
        for (int i = 0; i < GUESS.length; i++) {
            GUESS[i] = (byte) guess(i);
        }
        for (int lane = 0; lane < 3; lane++) {
            int x = (lane - 1) * BlockView.CELL;
            int bit = lane * 16 - ROTATE & 63;
            DISTANCE[bit + 1] = x - BlockView.ROW;
            DISTANCE[bit + 2] = x - BlockView.LAYER;
            DISTANCE[bit + 3] = x - BlockView.LAYER + BlockView.ROW;
            DISTANCE[bit + 4] = x - BlockView.LAYER - BlockView.ROW;
        }
        DISTANCE[0] = -BlockView.CELL;
    }

    /** The edge between two materials mostly runs along an axis, and the likeliest neighbour lies along it. */
    private static int guess(int pattern) {
        boolean noW = (pattern & 1) != 0;
        boolean noN = (pattern & 2) != 0;
        boolean noD = (pattern & 4) != 0;
        boolean wIsN = (pattern & 8) != 0;
        boolean dIsW = (pattern & 16) != 0;
        boolean dIsN = (pattern & 32) != 0;
        boolean nwIsN = (pattern & 64) != 0;
        boolean nwIsW = (pattern & 128) != 0;
        boolean dwIsD = (pattern & 256) != 0;
        boolean dnIsD = (pattern & 512) != 0;
        if (noW && noN) {
            return 2;
        }
        if (noW) {
            return dnIsD || noD ? 1 : 2;
        }
        if (noN) {
            return dwIsD || noD ? 0 : 2;
        }
        if (wIsN) {
            return 0;
        }
        if (dIsW || dIsN) {
            return 2;
        }
        if (nwIsN) {
            return 0;
        }
        if (nwIsW) {
            return 1;
        }
        return noD ? 0 : 2;
    }

    private static final int MAX_CANDIDATES = 5;
    private static final int RECENT = 48;
    private static final int RECENT_TRIES = 24;

    private final Contexts cm;
    private final CellPredictor cells;
    private final StateTable states;
    private final byte[] materials;
    private final int stone;
    private final int deepslate;
    private final int bedrock;
    private final int lastState;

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
     * The states as the predictions see them: bedrock that the noise explains is hidden, and
     * in the transition from stone to deepslate both count as deepslate.
     */
    private final BlockView view = new BlockView();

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
        this.lastState = states.size();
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
            view.reserve(sections * 16);
        }
    }

    void scramble() {
        Arrays.fill(cell, '\u5A5A');
        view.scramble();
        Arrays.fill(recent, '\u5A5A');
        Arrays.fill(candidates, 0x5A5A);
        Arrays.fill(literalBytes, new byte[] {90});
        Arrays.fill(literalTypes, 90);
        Arrays.fill(paletteIndex, '\u5A5A');
    }

    /** How many elements of {@link #cell} belong to the chunk. */
    int cellCount() {
        return sections * ChunkParts.CELLS;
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
                view.fill(BlockView.at(y, z, 0), 16, state);
            }
        }
    }

    private void layer(int y) throws StrataFormatException {
        int height = minY + y;
        boolean mixed = gradient.deepslateLayer(height);
        boolean dithered = gradient.bedrockLayer(height, minY);
        boolean gaps = y == 0 || dithered || gradient.bedrockLayer(height - 1, minY);
        if (height > 0 && !mixed && gradient.deepslateLayer(height - 1)) {
            replace(y - 2, deepslate, stone);
            replace(y - 1, deepslate, stone);
        }
        for (int z = 0; z < 16; z++) {
            int uniform = dithered || y == 0 ? 0 : view.uniformNeighbours(y, z);
            int row = BlockView.at(y, z, 0);
            for (int x = 0; x < 16; ) {
                int at = row + x * BlockView.CELL;
                if ((uniform >> x & 1) != 0) {
                    int state = view.get(at - BlockView.LAYER);
                    if (state != 0 && (x == 0 || state == view.get(at - BlockView.CELL))) {
                        x += run(y, z, x, at, Integer.numberOfTrailingZeros(~(uniform >> x)), state, height, mixed);
                        continue;
                    }
                }
                hard(y << 8 | z << 4 | x, at, x, z, height, mixed, dithered, gaps);
                x++;
            }
        }
    }

    private void replace(int y, int from, int to) {
        if (y < 0) {
            return;
        }
        for (int z = 0; z < 16; z++) {
            int at = BlockView.at(y, z, 0);
            for (int x = 0; x < 16; x++, at += BlockView.CELL) {
                if (view.get(at) == from) {
                    view.set(at, to);
                }
            }
        }
    }

    private int expected(int x, int height, int z) {
        return gradient.deepslate(chunkX * 16 + x, height, chunkZ * 16 + z) ? deepslate : stone;
    }

    /**
     * Codes a run of cells whose neighbours are all of one state: whether the cells are, too, and if not, the cells up
     * to the first that is not. Returns how many cells it has coded.
     */
    private int run(int y, int z, int x, int at, int length, int state, int height, boolean mixed)
            throws StrataFormatException {
        int index = y << 8 | z << 4 | x;
        boolean rock = mixed && state == deepslate;
        int same = 0;
        if (!cm.decoding()) {
            while (same < length && cell[index + same] == (rock ? expected(x + same, height, z) : state)) {
                same++;
            }
        }
        int more = equal(view.get(at - 2 * BlockView.CELL), state)
                | equal(view.get(at - 2 * BlockView.ROW), state) << 1
                | equal(view.get(at - 2 * BlockView.LAYER), state) << 2
                | (x == 0 ? 8 : 0)
                | (z == 0 || z == 15 ? 16 : 0);
        cm.base[0] = Logistic.hash(state, height << 5 | length | 0x1000000);
        cm.base[1] = Logistic.hash(state, more << 5 | length | 0x2000000);
        cm.base[2] = Logistic.hash(state, height >> 3 << 5 | more | 0x3000000);
        boolean all = cm.flag(same == length, SET_RUN, 3);
        if (all) {
            same = length;
        } else {
            int actual = same;
            same = 0;
            while (same < length - 1) {
                cm.base[0] = Logistic.hash(state, height << 1 | 0x80000);
                cm.base[1] = Logistic.hash(state, more << 1 | (same == 0 ? 0x100000 : 0x100001));
                cm.base[2] = Logistic.hash(state, length - same | 0x200000);
                if (!cm.flag(same < actual, SET_RUN + 1, 3)) {
                    break;
                }
                same++;
            }
        }
        if (rock) {
            for (int k = 0; k < same; k++) {
                cell[index + k] = (char) expected(x + k, height, z);
            }
        } else {
            Arrays.fill(cell, index, index + same, (char) state);
        }
        view.fill(at, same, state);
        if (same > 0) {
            remember(cell[index + same - 1]);
        }
        if (all) {
            return length;
        }
        index += same;
        candidates[0] = state;
        int expected = rock ? expected(x + same, height, z) : state;
        int other = other(cell[index], 1, mixed, expected, state, state, height);
        set(index, at + same * BlockView.CELL, other, mixed && other == stone ? deepslate : other, false);
        return same + 1;
    }

    /**
     * Codes a cell whose neighbours differ. Which of them is right is as good as random, so this code avoids
     * branches where it can: a mispredicted one takes longer than all that it could skip.
     *
     * @param gaps whether neighbours may be missing in this layer or the one below, other than at the chunk's sides
     */
    private void hard(
            int index, int at, int x, int z, int height, boolean mixed, boolean dithered, boolean gaps)
            throws StrataFormatException {
        BlockView view = this.view;
        int actual = cell[index];
        long north = view.four(at - BlockView.ROW - BlockView.CELL);
        long below = view.four(at - BlockView.LAYER - BlockView.CELL);
        long belowSouth = view.four(at - BlockView.LAYER + BlockView.ROW - BlockView.CELL);
        long belowNorth = view.four(at - BlockView.LAYER - BlockView.ROW - BlockView.CELL);
        int w = view.get(at - BlockView.CELL);
        int west2 = view.get(at - 2 * BlockView.CELL);
        int north2 = view.get(at - 2 * BlockView.ROW);
        int below2 = view.get(at - 2 * BlockView.LAYER);
        int n = (int) (north >>> 16) & 0xFFFF;
        int d = (int) (below >>> 16) & 0xFFFF;
        int nw = (int) north & 0xFFFF;
        int edge = EDGES[z << 4 | x];
        long missing =
                gaps || edge != 0 ? mask(0, north, below, belowSouth, belowNorth, w, west2, north2, below2) : 0;

        int zone = 0;
        int rock = deepslate;
        int k = 0;
        if (dithered) {
            zone = gradient.bedrock(chunkX * 16 + x, height, chunkZ * 16 + z, minY) ? 1 : 2;
        } else if (mixed) {
            rock = expected(x, height, z);
            zone = rock == deepslate ? 3 : 4;
        }
        int pattern = (int) (missing >>> 16) & 7
                | equal(w, n) << 3
                | equal(d, w) << 4
                | equal(d, n) << 5
                | equal(nw, n) << 6
                | equal(nw, w) << 7
                | equal((int) below & 0xFFFF, d) << 8
                | equal((int) (belowNorth >>> 16) & 0xFFFF, d) << 9;
        int guess = switch (GUESS[pattern]) {
            case 0 -> w;
            case 1 -> n;
            default -> d;
        };
        long tried = missing | ~NEAR;
        int candidate = zone == 1 ? bedrock : guess;
        while (candidate != 0) {
            long mask = mask(candidate, north, below, belowSouth, belowNorth, w, west2, north2, below2);
            long others = Long.rotateRight(~(mask | missing) & NEAR, ROTATE);
            int other = others == 0 ? 0 : view.get(at + DISTANCE[Long.numberOfTrailingZeros(others)]);
            int state = mixed && candidate == deepslate ? rock : candidate;

            int salt = (k * 8 + zone + 1) * 0x2C1B3C6D;
            int hc = candidate * 0x297A2D39 + salt;
            int all = (int) (mask * 0xD6E8FEB86659FD93L >>> 32);
            int column = hc + d * 0x7F4A7C15 + w * 0x3C6EF372 + n * 0x1B873593;
            int kind = Math.min(k, 2);
            int shape = (kind * 6 + zone) * 20 + Long.bitCount(mask & NEAR) * 2 + (edge + 15 >> 4);
            int material = (kind + 1 >> 1 << 8) + (materials[Math.min(candidate, lastState)] & 0xFF);
            candidates[k++] = candidate;
            int same = cells.bit(
                    actual == state ? 1 : 0,
                    shape,
                    material,
                    mix(all + hc + 0x11111111),
                    mix(column
                            + ((int) (below >>> 32) & 0xFFFF) * 0x4C957F2D
                            + ((int) (belowSouth >>> 16) & 0xFFFF) * 0x6A09E667
                            + 0x22222222),
                    mix(all + salt + other * 0x1B56C4E9 + below2 * 0x4C957F2D + edge * 0x2545F491 + 0x33333333),
                    mix(column + 0x44444444));
            if (same != 0) {
                set(index, at, state, candidate, dithered);
                return;
            }
            tried |= mask;
            if (zone == 1 && k == 1) {
                candidate = guess;
            } else if (tried == -1L || k == MAX_CANDIDATES) {
                break;
            } else {
                candidate = view.get(at + DISTANCE[Long.numberOfTrailingZeros(Long.rotateRight(~tried, ROTATE))]);
            }
        }
        int state = other(actual, k, mixed, rock, guess, d, height);
        set(index, at, state, mixed && state == stone ? deepslate : state, dithered);
    }

    /** Which neighbours have the given state. */
    private static long mask(
            int state, long north, long below, long belowSouth, long belowNorth, int w, int west2, int north2,
            int below2) {
        long four = BlockView.lanes(state);
        return (BlockView.zeroLanes(north ^ four) >>> 14
                                | BlockView.zeroLanes(below ^ four) >>> 13
                                | BlockView.zeroLanes(belowSouth ^ four) >>> 12
                                | BlockView.zeroLanes(belowNorth ^ four) >>> 11)
                        & LANES
                | (long) equal(w, state) << 16
                | equal(west2, state) << WEST_2
                | (long) equal(north2, state) << NORTH_2
                | (long) equal(below2, state) << BELOW_2;
    }

    /** 1 if two states are the same, otherwise 0. */
    private static int equal(int a, int b) {
        return (a ^ b) - 1 >>> 31;
    }

    private void set(int index, int at, int state, int seen, boolean dithered) {
        cell[index] = (char) state;
        view.set(at, dithered && state == bedrock ? 0 : seen);
        remember(state);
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
        long size = count + cm.number(actual == null ? 0 : actual.length - count, SET_PALETTE_SIZE, 2);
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
            position = PaletteOrder.next(cm, position == left ? -1 : position, left, SET_PALETTE_ENTRY, 324);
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
        form = cm.tree(form, 2, SET_FORM, 2);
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
    /** All false between two sections. */
    private final boolean[] paletteSeen = new boolean[1 << 16];

    boolean isPlain(int state, int form) {
        return state <= states.size()
                ? states.plain(state, form)
                : literalTypes[state - states.size() - 1] == Tag.TYPE_STRING;
    }

    byte[] entry(int state, int form) throws StrataFormatException {
        return state <= states.size() ? states.entry(state, form) : literalBytes[state - states.size() - 1];
    }
}
