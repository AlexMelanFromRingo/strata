package org.alex_melan.strata.format.codec.dense;

import java.util.Arrays;

/**
 * Predicts and codes everything but the hard block cells: NBT structure, numbers, names, biomes, light, height maps. A
 * bit is predicted from up to {@link #MAX_INPUTS} contexts, which the caller puts into {@link #base}. Each gives two
 * opinions: a frozen one, trained on many worlds, and one that adapts within the chunk. The trained weights that
 * combine them are chosen by the caller's {@code set}.
 */
class Contexts {

    static final int MAX_INPUTS = 5;
    static final int SETS = 80;
    /** Weights per set: a frozen and an adaptive input per context, and a bias. */
    static final int WIDTH = 2 * MAX_INPUTS + 1;
    /** Weights are fixed-point numbers with this many fractional bits. */
    static final int WEIGHT_SHIFT = 20;

    /** Small enough for the first-level cache; a chunk uses a few thousand contexts. */
    private static final int ADAPTIVE_SIZE = 1 << 13;

    /** The contexts of the next symbol. */
    final int[] base = new int[MAX_INPUTS];

    private RangeCoder coder = RangeCoder.encoder();
    private final byte[] frozen;
    private final int[] weights;
    private final int[] adaptive = new int[ADAPTIVE_SIZE];
    /** How many bits have been coded: the measure of the time that decoding takes. */
    long decisions;

    /**
     * @param frozen the trained table; its length is a power of two
     * @param weights the trained weights
     */
    Contexts(byte[] frozen, int[] weights) {
        this.frozen = frozen;
        this.weights = weights;
    }

    /** Forgets everything about the last chunk. */
    void start(RangeCoder coder) {
        this.coder = coder;
        this.decisions = 0;
        Arrays.fill(adaptive, Adaptive.UNSEEN);
    }

    void scramble() {
        Arrays.fill(base, 0x5A5A5A5A);
        Arrays.fill(adaptive, 0x5A5A5A5A);
    }

    boolean decoding() {
        return coder.decoding();
    }

    final int context(int input, int node) {
        return Logistic.hash(base[input] + input * 0x1F35, node);
    }

    private static int slot(int context) {
        return context >>> 32 - 13;
    }

    /** Codes one bit in the contexts {@code base[0..inputs)}; {@code node} tells apart the bits of one symbol. */
    int bit(int bit, int set, int inputs, int node) {
        if (inputs == 3) {
            return bit3(bit, set, node);
        }
        int w = set * WIDTH;
        long dot = (long) weights[w + WIDTH - 1] << 8;
        for (int i = 0; i < inputs; i++) {
            int h = context(i, node);
            dot += (long) (frozen[h & frozen.length - 1] << 4) * weights[w + 2 * i]
                    + (long) Adaptive.opinion(adaptive[slot(h)]) * weights[w + 2 * i + 1];
        }
        int result = coder.code(bit, Logistic.squash((int) (dot >> WEIGHT_SHIFT)));
        decisions++;
        for (int i = 0; i < inputs; i++) {
            int s = slot(context(i, node));
            adaptive[s] = Adaptive.update(adaptive[s], result);
        }
        return result;
    }

    /** The same for three contexts, the usual number, written out. */
    private int bit3(int bit, int set, int node) {
        byte[] table = frozen;
        int[] a = adaptive;
        int[] weights = this.weights;
        int w = set * WIDTH;
        int h0 = context(0, node);
        int h1 = context(1, node);
        int h2 = context(2, node);
        int s0 = slot(h0);
        int s1 = slot(h1);
        int s2 = slot(h2);
        int a0 = a[s0];
        int a1 = a[s1];
        int a2 = a[s2];
        long dot = ((long) weights[w + WIDTH - 1] << 8)
                + (long) (table[h0 & table.length - 1] << 4) * weights[w]
                + (long) Adaptive.opinion(a0) * weights[w + 1]
                + (long) (table[h1 & table.length - 1] << 4) * weights[w + 2]
                + (long) Adaptive.opinion(a1) * weights[w + 3]
                + (long) (table[h2 & table.length - 1] << 4) * weights[w + 4]
                + (long) Adaptive.opinion(a2) * weights[w + 5];
        int result = coder.code(bit, Logistic.squash((int) (dot >> WEIGHT_SHIFT)));
        decisions++;
        a[s0] = Adaptive.update(a0, result);
        a[s1] = Adaptive.update(a1, result);
        a[s2] = Adaptive.update(a2, result);
        return result;
    }

    /** What the mixer sees next, for the trainer. */
    void inputs(int[] in, int inputs, int node) {
        for (int i = 0; i < inputs; i++) {
            int h = context(i, node);
            in[2 * i] = frozen[h & frozen.length - 1] << 4;
            in[2 * i + 1] = Adaptive.opinion(adaptive[slot(h)]);
        }
    }

    boolean flag(boolean value, int set, int inputs) {
        return bit(value ? 1 : 0, set, inputs, 1) != 0;
    }

    /** Codes a number of {@code bits} bits, most significant first. */
    int tree(int value, int bits, int set, int inputs) {
        int node = 1;
        for (int i = bits - 1; i >= 0; i--) {
            node = node << 1 | bit(value >>> i & 1, set, inputs, node);
        }
        return node - (1 << bits);
    }

    /** Codes any 64-bit number; small ones are cheap. Uses the mixers {@code set} and {@code set + 1}. */
    long number(long value, int set, int inputs) {
        int length = 64 - Long.numberOfLeadingZeros(value);
        int coded = tree(Math.min(length, 15), 4, set, inputs);
        if (coded == 15) {
            coded += tree(length - 15, 6, set, inputs);
            if (coded > 64) {
                coded = 64;
            }
        }
        if (coded == 0) {
            return 0;
        }
        long result = 1;
        for (int i = coded - 2; i >= 0; i--) {
            int node = Logistic.hash((int) result ^ (int) (result >>> 32), coded + 1000);
            result = result << 1 | bit((int) (value >>> i) & 1, set + 1, inputs, node);
        }
        return result;
    }

    /** Codes any 64-bit number; numbers near zero, on both sides, are cheap. */
    long signed(long value, int set, int inputs) {
        long z = number(value << 1 ^ value >> 63, set, inputs);
        return z >>> 1 ^ -(z & 1);
    }
}
