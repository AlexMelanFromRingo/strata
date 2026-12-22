package org.alex_melan.strata.format.codec.dense;

/**
 * Fixed-point logistic functions and the hash of context values. The logistic domain has 256 units per nat and is
 * limited to ±2047.
 *
 * <p>The tables are part of the bitstream: a decoder must compute exactly the encoder's probabilities. They are built
 * with {@link StrictMath}, whose results are the same on every JVM and processor.
 */
final class Logistic {

    static final int MAX = 2047;
    /** No event gets a probability below this (of 65536), so no bit costs more than 12 bits. */
    static final int MIN_P = 16;

    private static final short[] STRETCH = new short[4096];
    private static final char[] SQUASH = new char[4096];

    static {
        for (int i = 0; i < 4096; i++) {
            double p = (i + 0.5) / 4096;
            STRETCH[i] = (short) Math.clamp((long) StrictMath.rint(StrictMath.log(p / (1 - p)) * 256), -MAX, MAX);
            double q = StrictMath.rint(65536 / (1 + StrictMath.exp(-(i - 2048) / 256.0)));
            SQUASH[i] = (char) Math.clamp((long) q, MIN_P, RangeCoder.ONE - MIN_P);
        }
    }

    private Logistic() {}

    /** The probability (of 65536) for a logit; out-of-range logits are limited. */
    static int squash(int x) {
        return SQUASH[Math.min(Math.max(x, -MAX), MAX) + 2048];
    }

    /** The logit of a 16-bit probability; its absolute value is at most {@link #MAX}. */
    static int stretch(int p16) {
        return STRETCH[p16 >>> 4];
    }

    /** Mixes two values into one 32-bit hash whose upper bits are well distributed. */
    static int hash(int a, int b) {
        int x = a * 0x2C1B3C6D + b * 0x297A2D39 + 0x3D4D51CB;
        x ^= x >>> 15;
        x *= 0x85EBCA6B;
        return x ^ x >>> 13;
    }
}
