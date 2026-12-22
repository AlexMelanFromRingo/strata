package org.alex_melan.strata.format.codec.dense;

import java.util.Arrays;

/**
 * Predicts one yes-or-no question about a block whose neighbours differ, the hard part of a chunk: "is it the same as
 * this neighbour?". Four frozen opinions and two that adapt within the chunk are weighed by the sum of two weight sets:
 * one chosen by the shape of the neighbourhood, one by the block in question.
 *
 * <p>Most of the decoding time is spent here, so the code is written out instead of looping.
 */
class CellPredictor {

    static final int FROZEN = 4;
    static final int ADAPTIVE = 2;
    /** Weights per set: one per opinion, and a bias. */
    static final int WIDTH = 8;

    static final int SHAPES = 3 * 6 * 20;
    static final int MATERIALS = 2 * 256;
    static final int SETS = SHAPES + MATERIALS;

    private static final int ADAPTIVE_BITS = 13;

    /** The hashed contexts of the next question. */
    int frozen0;

    int frozen1;
    int frozen2;
    int frozen3;
    int adaptive0;
    int adaptive1;

    private RangeCoder coder = RangeCoder.encoder();
    private final byte[] frozen;
    private final int frozenShift;
    private final int[] weights;
    private final int[] adaptive = new int[ADAPTIVE << ADAPTIVE_BITS];

    /**
     * @param frozen the trained table; its length is a power of two
     * @param weights the trained weights
     */
    CellPredictor(byte[] frozen, int[] weights) {
        this.frozen = frozen;
        this.frozenShift = 32 - Integer.numberOfTrailingZeros(frozen.length);
        this.weights = weights;
    }

    /** Forgets everything about the last chunk. */
    void start(RangeCoder coder) {
        this.coder = coder;
        Arrays.fill(adaptive, Adaptive.UNSEEN);
    }

    /** The first weight of a neighbourhood's set. */
    static int shapeSet(int shape) {
        return shape * WIDTH;
    }

    /** The first weight of a block's set. */
    static int materialSet(int material) {
        return (SHAPES + material) * WIDTH;
    }

    int bit(int bit, int shape, int material) {
        byte[] table = frozen;
        int[] w = weights;
        int[] a = adaptive;
        int s = shapeSet(shape);
        int m = materialSet(material);
        int i0 = adaptive0 >>> 32 - ADAPTIVE_BITS;
        int i1 = (1 << ADAPTIVE_BITS) + (adaptive1 >>> 32 - ADAPTIVE_BITS);
        int a0 = a[i0];
        int a1 = a[i1];
        long dot = (long) (table[frozen0 >>> frozenShift] << 4) * (w[s] + w[m])
                + (long) (table[frozen1 >>> frozenShift] << 4) * (w[s + 1] + w[m + 1])
                + (long) (table[frozen2 >>> frozenShift] << 4) * (w[s + 2] + w[m + 2])
                + (long) (table[frozen3 >>> frozenShift] << 4) * (w[s + 3] + w[m + 3])
                + (long) Adaptive.opinion(a0) * (w[s + 4] + w[m + 4])
                + (long) Adaptive.opinion(a1) * (w[s + 5] + w[m + 5])
                + ((long) (w[s + 6] + w[m + 6]) << 8);
        int result = coder.code(bit, Logistic.squash((int) (dot >> Contexts.WEIGHT_SHIFT)));
        a[i0] = Adaptive.update(a0, result);
        a[i1] = Adaptive.update(a1, result);
        return result;
    }

    /** What the mixer sees next, for the trainer. */
    void inputs(int[] in) {
        in[0] = frozen[frozen0 >>> frozenShift] << 4;
        in[1] = frozen[frozen1 >>> frozenShift] << 4;
        in[2] = frozen[frozen2 >>> frozenShift] << 4;
        in[3] = frozen[frozen3 >>> frozenShift] << 4;
        in[4] = Adaptive.opinion(adaptive[adaptive0 >>> 32 - ADAPTIVE_BITS]);
        in[5] = Adaptive.opinion(adaptive[(1 << ADAPTIVE_BITS) + (adaptive1 >>> 32 - ADAPTIVE_BITS)]);
        in[6] = 256;
    }
}
