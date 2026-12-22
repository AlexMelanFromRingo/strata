package org.alex_melan.strata.format.codec.dense;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * The positional noise with which the vanilla generator dithers the bedrock floor and roof and the transition from
 * stone to deepslate: a pure function of the world seed and the block position. The dense codec uses it as a prediction
 * only, so a world that was generated differently (another generator, a changed seed) costs bytes, never data.
 *
 * <p>This is a frozen part of the format: a later Minecraft version that changes its noise does not change this class.
 */
final class Gradient {

    /** No prediction. */
    static final int NONE = 0;
    /** The overworld: bedrock at the lowest 5 layers, stone turns into deepslate from y=8 down to y=0. */
    static final int OVERWORLD = 1;
    /** The nether: bedrock at the lowest 5 layers and from y=123 to y=127. */
    static final int NETHER = 2;

    private static final long GOLDEN = 0x9E3779B97F4A7C15L;
    private static final long SILVER = 0x6A09E667F3BCC909L;
    private static final long LCG = 25214903917L;
    private static final long MASK48 = (1L << 48) - 1;

    private static final String[] NAMES = {"minecraft:bedrock_floor", "minecraft:bedrock_roof", "minecraft:deepslate"};
    private static final long[][] NAME_HASHES = new long[NAMES.length][];

    static {
        try {
            for (int i = 0; i < NAMES.length; i++) {
                byte[] digest = MessageDigest.getInstance("MD5").digest(NAMES[i].getBytes(StandardCharsets.UTF_8));
                NAME_HASHES[i] = new long[] {bigEndian(digest, 0), bigEndian(digest, 8)};
            }
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError("every Java platform has MD5", e);
        }
    }

    private final int profile;
    private final long seed;
    private final long[] lo = new long[NAMES.length];
    private final long[] hi = new long[NAMES.length];

    Gradient(int profile, long seed) {
        this.profile = profile;
        this.seed = seed;
        if (profile == NETHER) {
            long factory = legacyLong(seed);
            for (int i = 0; i < NAMES.length; i++) {
                lo[i] = legacyLong(NAMES[i].hashCode() ^ factory);
            }
        } else if (profile == OVERWORLD) {
            long low = seed ^ SILVER;
            long[] factory = twoLongs(mix(low), mix(low + GOLDEN));
            for (int i = 0; i < NAMES.length; i++) {
                long[] state = twoLongs(NAME_HASHES[i][0] ^ factory[0], NAME_HASHES[i][1] ^ factory[1]);
                lo[i] = state[0];
                hi[i] = state[1];
            }
        }
    }

    int profile() {
        return profile;
    }

    long seed() {
        return seed;
    }

    /** Whether the layer {@code y} is dithered with bedrock: every cell of it has a {@link #bedrock} prediction. */
    boolean bedrockLayer(int y, int minY) {
        return profile != NONE && y >= minY && y < minY + 5 || profile == NETHER && y >= 123 && y <= 127;
    }

    /** Whether bedrock is predicted at this position of a {@link #bedrockLayer}. */
    boolean bedrock(int x, int y, int z, int minY) {
        if (y < minY + 5) {
            int k = y - minY;
            return k == 0 || noise(0, x, y, z) < threshold(5 - k, 5);
        }
        int k = y - 122;
        return k == 5 || noise(1, x, y, z) >= threshold(5 - k, 5);
    }

    /** Whether the layer {@code y} mixes stone and deepslate. */
    boolean deepslateLayer(int y) {
        return profile == OVERWORLD && y > 0 && y < 8;
    }

    /** Whether deepslate rather than stone is predicted at this position of a {@link #deepslateLayer}. */
    boolean deepslate(int x, int y, int z) {
        return noise(2, x, y, z) < threshold(8 - y, 8);
    }

    /** The least 24-bit noise value that is not below {@code numerator / denominator}. */
    private static int threshold(int numerator, int denominator) {
        return ((numerator << 24) + denominator - 1) / denominator;
    }

    /** 24 uniformly distributed bits for a position. */
    private int noise(int which, int x, int y, int z) {
        long s = (long) (x * 3129871) ^ z * 116129781L ^ y;
        s = s * s * 42317861L + s * 11L;
        s >>= 16;
        if (profile == NETHER) {
            long q = (s ^ lo[which] ^ LCG) & MASK48;
            return (int) ((q * LCG + 11 & MASK48) >> 24);
        }
        long a = s ^ lo[which];
        return (int) (Long.rotateLeft(a + hi[which], 17) + a >>> 40);
    }

    private static long mix(long z) {
        z = (z ^ z >>> 30) * 0xBF58476D1CE4E5B9L;
        z = (z ^ z >>> 27) * 0x94D049BB133111EBL;
        return z ^ z >>> 31;
    }

    /** The first two outputs of xoroshiro128++ from the given state. */
    private static long[] twoLongs(long a, long b) {
        if ((a | b) == 0) {
            a = GOLDEN;
            b = SILVER;
        }
        long[] out = new long[2];
        for (int i = 0; i < 2; i++) {
            out[i] = Long.rotateLeft(a + b, 17) + a;
            b ^= a;
            a = Long.rotateLeft(a, 49) ^ b ^ b << 21;
            b = Long.rotateLeft(b, 28);
        }
        return out;
    }

    /** The first long of the 48-bit linear congruential generator that java.util.Random made popular. */
    private static long legacyLong(long seed) {
        long s = (seed ^ LCG) & MASK48;
        s = s * LCG + 11 & MASK48;
        int high = (int) (s >> 16);
        s = s * LCG + 11 & MASK48;
        return ((long) high << 32) + (int) (s >> 16);
    }

    private static long bigEndian(byte[] b, int offset) {
        long value = 0;
        for (int i = 0; i < 8; i++) {
            value = value << 8 | b[offset + i] & 0xFF;
        }
        return value;
    }
}
