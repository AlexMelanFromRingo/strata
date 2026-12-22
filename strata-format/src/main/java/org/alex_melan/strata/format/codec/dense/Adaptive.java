package org.alex_melan.strata.format.codec.dense;

/**
 * A probability that adapts to the bits seen in a context within one chunk, packed into an int: the opinion for the
 * mixer (bits 20-31, the logit times the trust in it), the probability itself (bits 5-19) and the number of bits seen
 * (bits 0-4). The first bits move the probability a lot, later ones less and less.
 */
final class Adaptive {

    /** Nothing seen yet: no opinion. */
    static final int UNSEEN = 1 << 19;

    private static final int LIMIT = 30;
    private static final int[] RATE = new int[LIMIT + 1];
    private static final int[] TRUST = new int[LIMIT + 1];

    static {
        for (int n = 0; n <= LIMIT; n++) {
            RATE[n] = 655360 / (10 * n + 16);
            TRUST[n] = Math.min(256, 256 * (n + 1) / 7);
        }
    }

    private Adaptive() {}

    static int opinion(int packed) {
        return packed >> 20;
    }

    static int update(int packed, int bit) {
        int n = packed & 31;
        int p = packed >>> 5 & 0x7FFF;
        p += ((-bit & 0x7FFF) - p) * RATE[n] >> 16;
        if (n < LIMIT) {
            n++;
        }
        return (Logistic.stretch(p << 1) * TRUST[n] >> 8) << 20 | p << 5 | n;
    }
}
