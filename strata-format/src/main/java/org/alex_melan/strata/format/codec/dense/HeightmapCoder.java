package org.alex_melan.strata.format.codec.dense;

import java.util.Arrays;
import java.util.List;
import org.alex_melan.strata.format.StrataFormatException;
import org.jspecify.annotations.Nullable;

/** Codes height maps as what differs from the heights that the blocks imply: nothing, in a finished chunk. */
final class HeightmapCoder {

    private static final int SET_RULES = 60;
    private static final int SET_EXACT = 61;
    private static final int SET_CELL = 62;
    private static final int SET_DIFFERENCE = 63; // and 64
    private static final int MAX = (1 << ChunkParts.HEIGHTMAP_BITS) - 1;

    private static final int SURFACE = 0;
    private static final int FLOOR = 1;
    private static final int MOTION = 2;
    private static final int NO_LEAVES = 3;

    private final Contexts cm;
    private final StateTable states;
    private final char[] cell;
    private final int cells;

    HeightmapCoder(Contexts cm, StateTable states, char[] cell, int cells) {
        this.cm = cm;
        this.states = states;
        this.cell = cell;
        this.cells = cells;
    }

    /** Codes the maps with the given names, 256 values each. */
    int[][] code(List<String> names, int @Nullable [][] actual) throws StrataFormatException {
        int[][] result = new int[names.size()][];
        if (result.length == 0) {
            return result;
        }
        boolean old = false;
        int[][] heights = null;
        if (actual != null) {
            heights = heights(false);
            int[][] other = heights(true);
            old = differences(names, actual, other) < differences(names, actual, heights);
        }
        cm.base[0] = 501;
        boolean rules = cm.flag(old, SET_RULES, 1);
        if (heights == null || rules) {
            heights = heights(rules);
        }
        for (int m = 0; m < result.length; m++) {
            result[m] = map(names.get(m), heights[kind(names.get(m))], actual == null ? null : actual[m]);
        }
        return result;
    }

    private static int differences(List<String> names, int[][] actual, int[][] heights) {
        int n = 0;
        for (int m = 0; m < actual.length; m++) {
            int[] expected = heights[kind(names.get(m))];
            for (int i = 0; i < 256; i++) {
                n += actual[m][i] == expected[i] ? 0 : 1;
            }
        }
        return n;
    }

    private static int kind(String name) {
        return switch (name) {
            case "OCEAN_FLOOR", "OCEAN_FLOOR_WG" -> FLOOR;
            case "MOTION_BLOCKING" -> MOTION;
            case "MOTION_BLOCKING_NO_LEAVES" -> NO_LEAVES;
            default -> SURFACE;
        };
    }

    private int[] map(String name, int[] expected, int @Nullable [] actual) throws StrataFormatException {
        int kind = name.hashCode();
        cm.base[0] = Logistic.hash(kind, 502);
        cm.base[1] = 503;
        if (cm.flag(actual != null && Arrays.equals(expected, actual), SET_EXACT, 2)) {
            return expected;
        }
        int[] map = new int[256];
        for (int i = 0; i < 256; i++) {
            int w = (i & 15) == 0 ? 0 : map[i - 1] - expected[i - 1];
            int n = i < 16 ? 0 : map[i - 16] - expected[i - 16];
            cm.base[0] = Logistic.hash(kind, (w == 0 ? 0 : 1) | (n == 0 ? 0 : 2) | 0x1000);
            cm.base[1] = Logistic.hash(kind, Logistic.hash(w, n));
            cm.base[2] = Logistic.hash(504, (w == 0 ? 0 : 1) | (n == 0 ? 0 : 2));
            if (cm.flag(actual != null && actual[i] == expected[i], SET_CELL, 3)) {
                map[i] = expected[i];
            } else {
                map[i] = expected[i] + (int) cm.signed(actual == null ? 0 : actual[i] - expected[i], SET_DIFFERENCE, 3);
                if (map[i] < 0 || map[i] > MAX) {
                    throw new StrataFormatException("Damaged dense chunk: height " + map[i]);
                }
            }
        }
        return map;
    }

    /** The four kinds of heights: one more than the highest cell with the property, counted from the lowest cell. */
    private int[][] heights(boolean old) {
        int[][] heights = new int[4][256];
        int top = cells >> 8;
        while (top > 0 && isLayerOf(top - 1, cell[(top << 8) - 1]) && isAir(cell[(top << 8) - 1])) {
            top--;
        }
        for (int column = 0; column < 256; column++) {
            int missing = 15;
            for (int y = top - 1; y >= 0 && missing != 0; y--) {
                int flags = states.flags(cell[y << 8 | column]);
                boolean changed = old && (flags & StateTable.MOTION_CHANGED) != 0;
                boolean solid = (flags & StateTable.BLOCKS_MOTION) != 0 ^ changed;
                boolean stops = solid || (flags & StateTable.FLUID) != 0;
                int found = missing
                        & (((flags & StateTable.AIR) == 0 ? 1 << SURFACE : 0)
                                | (solid ? 1 << FLOOR : 0)
                                | (stops ? 1 << MOTION : 0)
                                | (stops && (flags & StateTable.LEAVES) == 0 ? 1 << NO_LEAVES : 0));
                missing &= ~found;
                while (found != 0) {
                    int kind = Integer.numberOfTrailingZeros(found);
                    heights[kind][column] = Math.min(y + 1, MAX);
                    found &= found - 1;
                }
            }
        }
        return heights;
    }

    private boolean isAir(int state) {
        return (states.flags(state) & StateTable.AIR) != 0;
    }

    private boolean isLayerOf(int y, int state) {
        for (int i = y << 8; i < (y + 1) << 8; i++) {
            if (cell[i] != state) {
                return false;
            }
        }
        return true;
    }

    static int[] unpack(long[] map) {
        int[] values = new int[256];
        for (int i = 0; i < 256; i++) {
            values[i] = (int) (map[i / 7] >>> i % 7 * ChunkParts.HEIGHTMAP_BITS) & MAX;
        }
        return values;
    }

    static long[] pack(int[] values) {
        long[] map = new long[ChunkParts.HEIGHTMAP_LONGS];
        for (int i = 0; i < 256; i++) {
            map[i / 7] |= (long) values[i] << i % 7 * ChunkParts.HEIGHTMAP_BITS;
        }
        return map;
    }
}
