package org.alex_melan.strata.format.codec.dense;

import java.util.Arrays;
import org.jspecify.annotations.Nullable;

/**
 * Codes light. What the chunk's own blocks emit, and what comes from the sky, follows from the blocks; only the light
 * that enters from the neighbouring chunks does not, and it shows in the outermost cells. So those are coded, and the
 * inside is computed by spreading the light like the game does. Where the game's light is not what the blocks imply
 * (it never is in a chunk that the game has just saved) the differences are coded.
 *
 * <p>The volume reaches one section above and one below the blocks.
 */
final class LightCoder {

    private static final int SET_LINE = 70; // and 71
    private static final int SET_EDGE = 72; // and 73
    private static final int SET_EXACT = 74;
    private static final int SET_CELL = 75;
    private static final int SET_VALUE = 76;

    private static final int OPACITY = 15;
    /** The six directions in the order of the bits in the state table: down, up, north, south, west, east. */
    private static final int[] STEP = {-256, 256, -16, 16, -1, 1};

    private final Contexts cm;
    private final StateTable states;
    private final int[][] queue = new int[16][256];
    /** All 0 between two uses. */
    private final int[] queued = new int[16];
    private byte[] level = new byte[0];
    private char[] cell = new char[0];
    private int cells;
    private int size;

    LightCoder(Contexts cm, StateTable states) {
        this.cm = cm;
        this.states = states;
    }

    /** Prepares for a chunk with the first {@code cells} of the given blocks. */
    void start(char[] cell, int cells) {
        this.cell = cell;
        this.cells = cells;
        this.size = cells + 2 * ChunkParts.CELLS;
        if (size > level.length) {
            level = new byte[size];
        }
    }

    void scramble() {
        for (int[] q : queue) {
            Arrays.fill(q, -1);
        }
        Arrays.fill(level, (byte) 0x5A);
        Arrays.fill(differs, true);
    }

    private int light(int index) {
        int i = index - ChunkParts.CELLS;
        return i >= 0 && i < cells ? states.light(cell[i]) : 0;
    }

    /**
     * Codes one kind of light.
     *
     * @param present which sections of the volume store light; the others are only passed through
     * @param actual the light of those sections, two cells a byte; null when decoding
     */
    byte[][] code(boolean sky, boolean[] present, byte @Nullable [][] actual) {
        byte[] level = this.level;
        Arrays.fill(level, 0, size, (byte) 0);
        if (sky) {
            fromSky(level);
        } else {
            fromBlocks(level);
        }
        spread(level, null);
        Arrays.fill(differs, false);
        for (int section = present.length - 1; section >= 0; section--) {
            if (present[section]) {
                edges(sky, section, level, actual == null ? null : actual[section]);
            }
        }
        spread(level, present);
        byte[][] result = new byte[present.length][];
        for (int section = 0; section < present.length; section++) {
            if (present[section]) {
                result[section] = section(sky, section, level, actual == null ? null : actual[section]);
            }
        }
        return result;
    }

    private void push(int index, int level) {
        int[] q = queue[level];
        int n = queued[level];
        if (n == q.length) {
            queue[level] = q = Arrays.copyOf(q, n * 2);
        }
        q[n] = index;
        queued[level] = n + 1;
    }

    private void fromBlocks(byte[] level) {
        int previous = -1;
        int emission = 0;
        for (int i = 0; i < cells; i++) {
            if (cell[i] != previous) {
                previous = cell[i];
                emission = states.light(previous) >> 4 & 15;
            }
            if (emission > 0) {
                level[i + ChunkParts.CELLS] = (byte) emission;
                push(i + ChunkParts.CELLS, emission);
            }
        }
    }

    private void fromSky(byte[] level) {
        int[] depth = new int[256];
        for (int column = 0; column < 256; column++) {
            int above = 0;
            int i = size - 256 + column;
            for (; i >= 0; i -= 256) {
                int light = light(i);
                if ((light & OPACITY) != 0 || (light & 2 << 8) != 0 || (above & 1 << 8) != 0) {
                    break;
                }
                level[i] = 15;
                above = light;
            }
            depth[column] = i >> 8;
        }
        // Only cells beside a column that is dark at that height, and the lowest ones, have something to light.
        for (int column = 0; column < 256; column++) {
            int x = column & 15;
            int z = column >> 4;
            int highest = depth[column] + 1;
            highest = Math.max(highest, x > 0 ? depth[column - 1] : 0);
            highest = Math.max(highest, x < 15 ? depth[column + 1] : 0);
            highest = Math.max(highest, z > 0 ? depth[column - 16] : 0);
            highest = Math.max(highest, z < 15 ? depth[column + 16] : 0);
            for (int y = depth[column] + 1; y <= highest && y < size >> 8; y++) {
                push(y << 8 | column, 15);
            }
        }
    }

    /**
     * Spreads the queued light.
     *
     * @param known the sections whose outermost cells are known already and must not change; null if there are none
     */
    private void spread(byte[] level, boolean @Nullable [] known) {
        for (int v = 15; v > 1; v--) {
            for (int q = 0; q < queued[v]; q++) {
                int i = queue[v][q];
                if (level[i] != v) {
                    continue;
                }
                int x = i & 15;
                int z = i >> 4 & 15;
                int faces = light(i) >> 8;
                for (int direction = 0; direction < 6; direction++) {
                    int j = i + STEP[direction];
                    boolean outside = switch (direction) {
                        case 0 -> j < 0;
                        case 1 -> j >= size;
                        case 2 -> z == 0;
                        case 3 -> z == 15;
                        case 4 -> x == 0;
                        default -> x == 15;
                    };
                    if (outside || level[j] >= v - 1) {
                        continue;
                    }
                    int light = light(j);
                    int next = v - Math.max(1, light & OPACITY);
                    if (next <= level[j]
                            || (faces >> direction & 1) != 0
                            || (light >> 8 >> (direction ^ 1) & 1) != 0
                            || known != null && isEdge(j) && known[j >> 12]) {
                        continue;
                    }
                    level[j] = (byte) next;
                    push(j, next);
                }
            }
        }
        Arrays.fill(queued, 0);
    }

    private static boolean isEdge(int index) {
        int x = index & 15;
        int z = index >> 4 & 15;
        return x == 0 || x == 15 || z == 0 || z == 15;
    }

    private static int get(byte[] packed, int index) {
        return packed[index >> 1] >> ((index & 1) << 2) & 15;
    }

    private void edges(boolean sky, int section, byte[] level, byte @Nullable [] actual) {
        int kind = sky ? 1 : 0;
        for (int y = 15; y >= 0; y--) {
            for (int side = 0; side < 4; side++) {
                int start = section << 12 | y << 8 | (side == 1 ? 15 << 4 : side == 3 ? 15 : 0) | (side >= 2 ? 16 : 0);
                int step = side < 2 ? 1 : 16;
                int length = side < 2 ? 16 : 14;
                line(kind, start, step, length, level, actual);
            }
        }
    }

    private void line(int kind, int start, int step, int length, byte[] level, byte @Nullable [] actual) {
        boolean same = true;
        int open = 0;
        int brightest = 0;
        int unexplained = 0;
        for (int k = 0; k < length; k++) {
            int i = start + k * step;
            if ((light(i) & OPACITY) == 15) {
                continue;
            }
            open++;
            brightest = Math.max(brightest, level[i]);
            if (i + 256 < size && differs[i + 256 & 0xFFF]) {
                unexplained++;
            }
            if (actual != null && get(actual, i & 0xFFF) != level[i]) {
                same = false;
            }
        }
        if (open == 0) {
            for (int k = 0; k < length; k++) {
                differs[start + k * step & 0xFFF] = false;
            }
            return;
        }
        cm.base[0] = Logistic.hash(kind | Math.min(unexplained, 3) << 1 | (open * 3 / length) << 3, 601);
        cm.base[1] = Logistic.hash(kind | brightest << 1 | (unexplained == 0 ? 0 : 1) << 5, 602);
        cm.base[2] = Logistic.hash(kind | unexplained << 1, 603);
        same = cm.flag(same, SET_LINE + kind, 3);
        int before = 16;
        for (int k = 0; k < length; k++) {
            int i = start + k * step;
            int light = light(i);
            int expected = level[i];
            int value = expected;
            if (!same && (light & OPACITY) != 15) {
                int above = i + 256 < size ? level[i + 256] : 15;
                int aboveNext = i + 256 < size && k + 1 < length ? level[i + 256 + step] : 16;
                int opacity = Math.min(light & OPACITY, 2);
                boolean unlit = i + 256 < size && differs[i + 256 & 0xFFF];
                cm.base[0] = Logistic.hash(kind | expected << 1 | before << 6 | above << 12 | opacity << 18, 604);
                cm.base[1] = Logistic.hash(kind | before << 1 | above << 7 | aboveNext << 13 | opacity << 18, 605);
                cm.base[2] = Logistic.hash(kind | before << 1 | above << 7 | (unlit ? 1 << 13 : 0), 606);
                cm.base[3] = Logistic.hash(kind | expected << 1 | before << 6 | (unlit ? 1 << 13 : 0), 607);
                value = cm.tree(actual == null ? 0 : get(actual, i & 0xFFF), 4, SET_EDGE + kind, 4);
            }
            differs[i & 0xFFF] = value != expected;
            if (value != expected) {
                level[i] = (byte) value;
                push(i, value);
            }
            before = value;
        }
    }

    /** For the outermost cells of one layer above: whether the light there came from a neighbouring chunk. */
    private final boolean[] differs = new boolean[ChunkParts.CELLS];

    private byte[] section(boolean sky, int section, byte[] level, byte @Nullable [] actual) {
        int kind = sky ? 1 : 0;
        int start = section << 12;
        byte[] packed = new byte[ChunkParts.LIGHT_BYTES];
        for (int i = 0; i < packed.length; i++) {
            packed[i] = (byte) (level[start + 2 * i] | level[start + 2 * i + 1] << 4);
        }
        cm.base[0] = Logistic.hash(kind, 608);
        if (cm.flag(actual != null && Arrays.equals(packed, actual), SET_EXACT, 1)) {
            return packed;
        }
        int same = 0xFF;
        for (int i = 0; i < ChunkParts.CELLS; i++) {
            int expected = get(packed, i);
            int value = actual == null ? 0 : get(actual, i);
            int above = i >= 256 ? get(packed, i - 256) : 0;
            int west = (i & 15) != 0 ? get(packed, i - 1) : 0;
            int north = (i & 0xF0) != 0 ? get(packed, i - 16) : 0;
            cm.base[0] = Logistic.hash(kind | (same & 0xFF) << 1, 609);
            cm.base[1] = Logistic.hash(kind | expected << 1 | west << 5 | (same & 1) << 9, 610);
            if (cm.flag(value == expected, SET_CELL, 2)) {
                value = expected;
                same = same << 1 | 1;
            } else {
                cm.base[0] = Logistic.hash(west | north << 4 | above << 8, 611);
                cm.base[1] = Logistic.hash(expected | west << 4, 612);
                value = cm.tree(value, 4, SET_VALUE, 2);
                same = same << 1;
            }
            packed[i >> 1] = (byte) ((i & 1) == 0 ? packed[i >> 1] & 0xF0 | value : packed[i >> 1] & 0x0F | value << 4);
        }
        return packed;
    }
}
