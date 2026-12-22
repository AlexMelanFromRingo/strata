package org.alex_melan.strata.format.codec.dense;

import java.util.Arrays;

/**
 * A binary arithmetic coder with 64-bit bounds and 16-bit probabilities. One class encodes and decodes: the modelling
 * code calls {@link #code} with the bit to write (encoder) or with anything (decoder), and continues with the bit that
 * is returned. The two directions therefore share every line of the model and cannot drift apart.
 *
 * <p>Integer arithmetic only. Decoding garbage yields arbitrary bits, never an exception or an endless loop: past the
 * end of its input the decoder reads zeros.
 */
final class RangeCoder {

    /** Probabilities are in units of 1/65536 and must lie strictly between 0 and 65536. */
    static final int ONE = 1 << 16;

    private final boolean decoding;
    private byte[] buf;
    private int pos;
    private final int end;
    private long lo;
    private long hi = -1L;
    private long x;

    private RangeCoder(boolean decoding, byte[] buf, int pos, int end) {
        this.decoding = decoding;
        this.buf = buf;
        this.pos = pos;
        this.end = end;
    }

    static RangeCoder encoder() {
        return new RangeCoder(false, new byte[1024], 0, 0);
    }

    static RangeCoder decoder(byte[] in, int offset, int length) {
        RangeCoder c = new RangeCoder(true, in, offset, offset + length);
        for (int i = 0; i < 8; i++) {
            c.x = c.x << 8 | c.nextByte();
        }
        return c;
    }

    boolean decoding() {
        return decoding;
    }

    /**
     * Encodes {@code bit}, or decodes and returns a bit.
     *
     * @param p1 the probability of a 1, in (0, 65536)
     */
    int code(int bit, int p1) {
        long range = hi - lo;
        long mid = lo + (range >>> 16) * p1 + ((range & 0xFFFF) * p1 >>> 16);
        int result;
        if (decoding) {
            result = Long.compareUnsigned(x, mid) <= 0 ? 1 : 0;
        } else {
            result = bit;
        }
        if (result != 0) {
            hi = mid;
        } else {
            lo = mid + 1;
        }
        while ((lo ^ hi) >>> 56 == 0) {
            shift();
        }
        return result;
    }

    private void shift() {
        if (decoding) {
            x = x << 8 | nextByte();
        } else {
            if (pos == buf.length) {
                buf = Arrays.copyOf(buf, buf.length * 2);
            }
            buf[pos++] = (byte) (hi >>> 56);
        }
        lo <<= 8;
        hi = hi << 8 | 0xFF;
    }

    private int nextByte() {
        return pos < end ? buf[pos++] & 0xFF : 0;
    }

    /** Ends an encoding: the shortest byte string that decodes to the bits given (the decoder reads zeros after it). */
    byte[] finish() {
        byte[] out = Arrays.copyOf(buf, pos + 8);
        int length = pos;
        for (int n = 0; n <= 8; n++) {
            long value = n == 0 ? 0 : n == 8 ? hi : hi >>> 64 - 8 * n << 64 - 8 * n;
            if (Long.compareUnsigned(value, lo) >= 0) {
                for (int i = 0; i < n; i++) {
                    out[length++] = (byte) (value >>> 56 - 8 * i);
                }
                break;
            }
        }
        while (length > 0 && out[length - 1] == 0) {
            length--;
        }
        return Arrays.copyOf(out, length);
    }

    /** The information written so far, in bits (for measurements). */
    double bitsWritten() {
        double range = (double) (hi - lo >>> 1) * 2 + 1;
        return pos * 8.0 + 64 - Math.log(range) / Math.log(2);
    }
}
