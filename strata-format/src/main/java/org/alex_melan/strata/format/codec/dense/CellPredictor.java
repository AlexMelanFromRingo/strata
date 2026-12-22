package org.alex_melan.strata.format.codec.dense;

import java.util.Arrays;

/**
 * Predicts one yes-or-no question about a block whose neighbours differ, the hard part of a chunk: "is it the same as
 * this neighbour?". Three frozen opinions and one that adapts within the chunk are weighed by the sum of two weight
 * sets: one chosen by the shape of the neighbourhood, one by the block in question.
 *
 * <p>Most of the decoding time is spent here, so the code is written out instead of looping, and has few opinions: each
 * more would save about 1 % of the size and cost 5 % of the time.
 */
class CellPredictor {

    static final int FROZEN = 3;
    /** Weights per set: one per opinion, and a bias. */
    static final int WIDTH = 5;

    static final int SHAPES = 3 * 6 * 20;
    static final int MATERIALS = 2 * 256;
    static final int SETS = SHAPES + MATERIALS;

    private static final int ADAPTIVE_SIZE = 1 << 12;

    private RangeCoder coder = RangeCoder.encoder();
    private final byte[] frozen;
    private final int[] weights;
    private final int[] adaptive = new int[ADAPTIVE_SIZE];

    /**
     * @param frozen the trained table; its length is a power of two
     * @param weights the trained weights
     */
    CellPredictor(byte[] frozen, int[] weights) {
        this.frozen = frozen;
        this.weights = weights;
    }

    /** Forgets everything about the last chunk. */
    void start(RangeCoder coder) {
        this.coder = coder;
        Arrays.fill(adaptive, Adaptive.UNSEEN);
    }

    void scramble() {
        Arrays.fill(adaptive, 0x5A5A5A5A);
    }

    /** The first weight of a neighbourhood's set. */
    static int shapeSet(int shape) {
        return shape * WIDTH;
    }

    /** The first weight of a block's set. */
    static int materialSet(int material) {
        return (SHAPES + material) * WIDTH;
    }

    /** Codes a bit in the hashed contexts f0 to f2 (frozen) and a0 (adaptive). */
    int bit(int bit, int shape, int material, int f0, int f1, int f2, int a0) {
        byte[] table = frozen;
        int[] w = weights;
        int[] a = adaptive;
        int s = shapeSet(shape);
        int m = materialSet(material);
        int slot = a0 & a.length - 1;
        int seen = a[slot];
        long dot = (long) (table[f0 & table.length - 1] << 4) * (w[s] + w[m])
                + (long) (table[f1 & table.length - 1] << 4) * (w[s + 1] + w[m + 1])
                + (long) (table[f2 & table.length - 1] << 4) * (w[s + 2] + w[m + 2])
                + (long) Adaptive.opinion(seen) * (w[s + 3] + w[m + 3])
                + ((long) (w[s + 4] + w[m + 4]) << 8);
        int result = coder.code(bit, Logistic.squash((int) (dot >> Contexts.WEIGHT_SHIFT)));
        a[slot] = Adaptive.update(seen, result);
        return result;
    }

    /** What the mixer sees in these contexts, for the trainer. */
    void inputs(int[] in, int f0, int f1, int f2, int a0) {
        in[0] = frozen[f0 & frozen.length - 1] << 4;
        in[1] = frozen[f1 & frozen.length - 1] << 4;
        in[2] = frozen[f2 & frozen.length - 1] << 4;
        in[3] = Adaptive.opinion(adaptive[a0 & ADAPTIVE_SIZE - 1]);
        in[4] = 256;
    }
}
