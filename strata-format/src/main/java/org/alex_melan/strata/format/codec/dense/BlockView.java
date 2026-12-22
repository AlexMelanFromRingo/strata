package org.alex_melan.strata.format.codec.dense;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;

/**
 * The blocks of a chunk as the predictions see them, 16 bits each, with a margin of zeros around the chunk. Because the
 * neighbours of a block are compared with each other all the time, they are read and compared four at a time: a long
 * holds the states at x-1, x, x+1 and x+2 in its four lanes, from the low one up.
 *
 * <p>Nothing is ever read here that has not been written for the same chunk, except the margins, which are never
 * written. So the array needs no clearing.
 */
final class BlockView {

    /** Distances in bytes: to the next cell, row and layer. */
    static final int CELL = 2;

    static final int ROW = 20 * CELL;
    static final int LAYER = 19 * ROW;

    private static final VarHandle LONGS = MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);
    private static final VarHandle CHARS = MethodHandles.byteArrayViewVarHandle(char[].class, ByteOrder.LITTLE_ENDIAN);
    private static final long EACH = 0x0001000100010001L;
    private static final long LOW = 0x7FFF7FFF7FFF7FFFL;

    private byte[] bytes = new byte[0];

    /** Makes room for so many layers. */
    void reserve(int layers) {
        int size = (layers + 2) * LAYER + ROW;
        if (size > bytes.length) {
            bytes = new byte[size];
        }
    }

    /** Fills everything but the margins with garbage. */
    void scramble() {
        for (int at = at(0, 0, 0); at < bytes.length; at += LAYER) {
            for (int z = 0; z < 16; z++) {
                fill(at + z * ROW, 16, 0x5A5A);
            }
        }
    }

    static int at(int y, int z, int x) {
        return (y + 2) * LAYER + (z + 2) * ROW + (x + 2) * CELL;
    }

    int get(int at) {
        return (char) CHARS.get(bytes, at);
    }

    void set(int at, int state) {
        CHARS.set(bytes, at, (char) state);
    }

    /** Sets {@code length} cells from {@code at} on. */
    void fill(int at, int length, int state) {
        long four = lanes(state);
        for (; length >= 4; length -= 4, at += 4 * CELL) {
            LONGS.set(bytes, at, four);
        }
        for (; length > 0; length--, at += CELL) {
            CHARS.set(bytes, at, (char) state);
        }
    }

    /** The four cells from {@code at} on. */
    long four(int at) {
        return (long) LONGS.get(bytes, at);
    }

    /** Four times the same state. */
    static long lanes(int state) {
        return state * EACH;
    }

    /** The highest bit of every lane that is zero. */
    static long zeroLanes(long v) {
        return ~((v & LOW) + LOW | v | LOW);
    }

    /** Bit i for a set highest bit of lane i. */
    private static int gather(long lanes) {
        return (int) ((lanes >>> 15) * 0x0001000200040008L >>> 48) & 15;
    }

    /**
     * For each cell of a row, whether all its neighbours that are known in advance are the same: those in the row to
     * the north and in the three rows of the layer below. Neighbours outside the chunk do not count.
     */
    int uniformNeighbours(int y, int z) {
        int row = at(y, z, 0);
        int below = row - LAYER;
        int north = z == 0 ? below : row - ROW;
        int belowNorth = z == 0 ? below : below - ROW;
        int belowSouth = z == 15 ? below : below + ROW;
        int likeNorth = 0;
        int likeSides = 0;
        int likeNext = 0;
        for (int i = 0; i < 4; i++) {
            int offset = i * 4 * CELL;
            long d = four(below + offset);
            likeNorth |= gather(zeroLanes(d ^ four(north + offset))) << 4 * i;
            likeSides |= gather(zeroLanes(d ^ four(belowNorth + offset) | d ^ four(belowSouth + offset))) << 4 * i;
            likeNext |= gather(zeroLanes(d ^ four(below + offset + CELL))) << 4 * i;
        }
        return likeNorth
                & (likeNorth << 1 | 1)
                & (likeNorth >> 1 | 0x8000)
                & likeSides
                & (likeNext | 0x8000)
                & (likeNext << 1 | 1);
    }
}
