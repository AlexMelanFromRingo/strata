package org.alex_melan.strata.format.codec.dense;

import java.util.Arrays;

/**
 * Predicts one yes-or-no question about a block whose neighbours differ, the hard part of a chunk: "is it the same as
 * this neighbour?". Like {@link Contexts}, but with more opinions, and mixed with the sum of three weight sets: one
 * chosen by the shape of the neighbourhood, one by its wider surroundings and one by the block in question.
 */
class CellPredictor {

    static final int STATIC = 9;
    static final int ADAPTIVE = 4;
    /** Weights per set, the bias included. */
    static final int WIDTH = STATIC + ADAPTIVE + 1;

    static final int SHAPES = 3 * 6 * 20;
    static final int SURROUNDINGS = 3 * 64;
    static final int MATERIALS = 2 * 256;
    static final int SETS = SHAPES + SURROUNDINGS + MATERIALS;

    private static final int ADAPTIVE_BITS = 13;
    private static final int COUNT_LIMIT = 30;
    private static final int[] RATE = new int[COUNT_LIMIT + 1];
    private static final int[] TRUST = new int[COUNT_LIMIT + 1];

    static {
        for (int n = 0; n <= COUNT_LIMIT; n++) {
            RATE[n] = 655360 / (10 * n + 16);
            TRUST[n] = Math.min(n + 1, 6) * 37;
        }
        TRUST[0] = 0;
    }

    /** The hashed contexts of the next question. */
    final int[] frozenContext = new int[STATIC];

    final int[] adaptiveContext = new int[ADAPTIVE];

    private final RangeCoder coder;
    private final byte[] frozen;
    private final int frozenShift;
    private final int[] weights;
    private final int learnShift;
    private final char[] p = new char[ADAPTIVE << ADAPTIVE_BITS];
    private final byte[] n = new byte[ADAPTIVE << ADAPTIVE_BITS];
    private final int[] in = new int[WIDTH];
    private final int[] slot = new int[ADAPTIVE];
    long decisions;

    CellPredictor(RangeCoder coder, byte[] frozen, int[] weights, int learnShift) {
        this.coder = coder;
        this.frozen = frozen;
        this.frozenShift = 32 - Integer.numberOfTrailingZeros(frozen.length);
        this.weights = weights;
        this.learnShift = learnShift;
        this.in[WIDTH - 1] = 256;
        Arrays.fill(p, (char) 0x8000);
    }

    int bit(int bit, int shape, int surroundings, int material) {
        int[] in = this.in;
        int[] w = weights;
        for (int i = 0; i < STATIC; i++) {
            in[i] = frozen[frozenContext[i] >>> frozenShift] << 4;
        }
        for (int i = 0; i < ADAPTIVE; i++) {
            int s = (i << ADAPTIVE_BITS) + (adaptiveContext[i] >>> 32 - ADAPTIVE_BITS);
            slot[i] = s;
            in[STATIC + i] = Logistic.stretch(p[s]) * TRUST[n[s]] >> 8;
        }
        int w1 = shape * WIDTH;
        int w2 = (SHAPES + surroundings) * WIDTH;
        int w3 = (SHAPES + SURROUNDINGS + material) * WIDTH;
        long dot = 0;
        for (int i = 0; i < WIDTH; i++) {
            dot += (long) in[i] * (w[w1 + i] + w[w2 + i] + w[w3 + i]);
        }
        int p1 = Logistic.squash((int) (dot >> Contexts.WEIGHT_SHIFT));
        int result = coder.code(bit, p1);
        decisions++;
        int error = (result << 16) - p1;
        if (Math.abs(error) > 256) {
            for (int i = 0; i < WIDTH; i++) {
                int change = in[i] * error >> learnShift;
                w[w1 + i] += change;
                w[w2 + i] += change;
                w[w3 + i] += change;
            }
        }
        int target = result == 0 ? 0 : 65535;
        for (int i = 0; i < ADAPTIVE; i++) {
            int s = slot[i];
            int count = n[s];
            p[s] += (char) ((target - p[s]) * (long) RATE[count] >> 16);
            if (count < COUNT_LIMIT) {
                n[s] = (byte) (count + 1);
            }
        }
        return result;
    }
}
