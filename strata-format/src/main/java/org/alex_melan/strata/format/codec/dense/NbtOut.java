package org.alex_melan.strata.format.codec.dense;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.Arrays;
import org.alex_melan.strata.format.StrataFormatException;

/**
 * Collects serialised NBT with holes: places whose content is only known after the rest of the tree. A limit on the
 * size keeps damaged input from filling the memory.
 */
final class NbtOut {

    private final int limit;
    private byte[] buf = new byte[4096];
    private int size;
    private int[] holes = new int[64];
    private int holeCount;

    NbtOut(int limit) {
        this.limit = limit;
    }

    int size() {
        return size;
    }

    byte[] toByteArray() {
        return Arrays.copyOf(buf, size);
    }

    byte[] buffer() {
        return buf;
    }

    int holeCount() {
        return holeCount;
    }

    /** How many bytes come before the hole. */
    int holePosition(int index) {
        return holes[2 * index];
    }

    int holeTag(int index) {
        return holes[2 * index + 1];
    }

    void hole(int tag) {
        if (2 * holeCount == holes.length) {
            holes = Arrays.copyOf(holes, holes.length * 2);
        }
        holes[2 * holeCount] = size;
        holes[2 * holeCount + 1] = tag;
        holeCount++;
    }

    private void reserve(int more) throws StrataFormatException {
        if (more > limit - size) {
            throw new StrataFormatException("Dense chunk decodes to more than the " + limit + " bytes it declares");
        }
        if (size + more > buf.length) {
            buf = Arrays.copyOf(buf, Math.max(size + more, buf.length * 2));
        }
    }

    void u8(int value) throws StrataFormatException {
        reserve(1);
        buf[size++] = (byte) value;
    }

    /** Appends the {@code width} low bytes of {@code value}, big-endian. */
    void number(long value, int width) throws StrataFormatException {
        reserve(width);
        for (int shift = 8 * width - 8; shift >= 0; shift -= 8) {
            buf[size++] = (byte) (value >>> shift);
        }
    }

    void bytes(byte[] value, int offset, int length) throws StrataFormatException {
        reserve(length);
        System.arraycopy(value, offset, buf, size, length);
        size += length;
    }

    /** Appends a string as NBT stores it: a 16-bit length and modified UTF-8. */
    void string(String value) throws StrataFormatException {
        int length = value.length();
        reserve(2 + length);
        int at = size + 2;
        for (int i = 0; i < length; i++) {
            char c = value.charAt(i);
            if (c == 0 || c > 0x7F) {
                slowString(value);
                return;
            }
            buf[at++] = (byte) c;
        }
        if (length > 0xFFFF) {
            throw new StrataFormatException("NBT string of " + length + " bytes");
        }
        buf[size] = (byte) (length >> 8);
        buf[size + 1] = (byte) length;
        size = at;
    }

    private void slowString(String value) throws StrataFormatException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try {
            new DataOutputStream(bytes).writeUTF(value);
        } catch (IOException e) {
            throw new StrataFormatException("NBT string too long", e);
        }
        bytes(bytes.toByteArray(), 0, bytes.size());
    }
}
