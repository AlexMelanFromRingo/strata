package org.alex_melan.strata.format.codec.dense;

import java.util.Arrays;

/**
 * Predicts and codes everything but the hard block cells: NBT structure, numbers, names, biomes, light, height maps. A
 * bit is predicted from up to {@link #MAX_INPUTS} contexts, which the caller puts into {@link #base}. Each gives two
 * opinions: a frozen one, trained on many worlds, and one that adapts within the chunk. A small logistic mixer, chosen
 * by the caller's {@code set}, weighs them and learns within the chunk.
 */
class Contexts {

    static final int MAX_INPUTS = 5;
    static final int SETS = 128;
    /** Weights per set: a frozen and an adaptive input per context, and a bias. */
    static final int WIDTH = 2 * MAX_INPUTS + 1;
    /** Weights are fixed-point numbers with this many fractional bits. */
    static final int WEIGHT_SHIFT = 20;

    private static final int ADAPTIVE_BITS = 15;
    private static final int COUNT_LIMIT = 30;
    private static final int[] RATE = new int[COUNT_LIMIT + 1];
    /** How far an adaptive opinion is trusted after n observations, of 256. */
    private static final int[] TRUST = new int[COUNT_LIMIT + 1];

    static {
        for (int n = 0; n <= COUNT_LIMIT; n++) {
            RATE[n] = 655360 / (10 * n + 16);
            TRUST[n] = n == 0 ? 0 : Math.min(256, 256 * (n + 1) / 7);
        }
    }

    /** The contexts of the next symbol. */
    final int[] base = new int[MAX_INPUTS];

    private final RangeCoder coder;
    private final byte[] frozen;
    private final int frozenShift;
    private final int[] weights;
    private final int learnShift;
    private final char[] p = new char[1 << ADAPTIVE_BITS];
    private final byte[] n = new byte[1 << ADAPTIVE_BITS];
    private final int[] in = new int[WIDTH];
    private final int[] slot = new int[MAX_INPUTS];
    /** How many bits have been coded: the measure of the time that decoding takes. */
    long decisions;

    /**
     * @param frozen the trained table; its length is a power of two
     * @param weights the mixers' weights, which this object changes
     */
    Contexts(RangeCoder coder, byte[] frozen, int[] weights, int learnShift) {
        this.coder = coder;
        this.frozen = frozen;
        this.frozenShift = 32 - Integer.numberOfTrailingZeros(frozen.length);
        this.weights = weights;
        this.learnShift = learnShift;
        Arrays.fill(p, (char) 0x8000);
    }

    boolean decoding() {
        return coder.decoding();
    }

    final int context(int input, int node) {
        return Logistic.hash(base[input] + input * 0x1F35, node);
    }

    /** Codes one bit in the contexts {@code base[0..inputs)}; {@code node} tells apart the bits of one symbol. */
    int bit(int bit, int set, int inputs, int node) {
        int w = set * WIDTH;
        long dot = (long) weights[w + WIDTH - 1] << 8;
        for (int i = 0; i < inputs; i++) {
            int h = context(i, node);
            int a = frozen[h >>> frozenShift] << 4;
            int s = h * 0x9E3779B1 >>> 32 - ADAPTIVE_BITS;
            int b = Logistic.stretch(p[s]) * TRUST[n[s]] >> 8;
            slot[i] = s;
            in[2 * i] = a;
            in[2 * i + 1] = b;
            dot += (long) a * weights[w + 2 * i] + (long) b * weights[w + 2 * i + 1];
        }
        int p1 = Logistic.squash((int) (dot >> WEIGHT_SHIFT));
        int result = coder.code(bit, p1);
        decisions++;
        int error = (result << 16) - p1;
        if (Math.abs(error) > 256) {
            for (int i = 0; i < 2 * inputs; i++) {
                weights[w + i] += in[i] * error >> learnShift;
            }
            weights[w + WIDTH - 1] += error << 8 >> learnShift;
        }
        int target = result == 0 ? 0 : 65535;
        for (int i = 0; i < inputs; i++) {
            int s = slot[i];
            int count = n[s];
            p[s] += (char) ((target - p[s]) * (long) RATE[count] >> 16);
            if (count < COUNT_LIMIT) {
                n[s] = (byte) (count + 1);
            }
        }
        return result;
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
