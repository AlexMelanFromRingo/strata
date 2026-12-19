package org.alex_melan.strata.format.nbt;

import java.util.Arrays;
import java.util.Objects;

/**
 * The three array tags as immutable records: the constructor and {@code value()} copy, so no caller can change a tag
 * through an array it passed in or received. Equality is content equality.
 */
public final class ArrayTags {

    private ArrayTags() {}

    public record ByteArrayTag(byte[] value) implements Tag {

        public ByteArrayTag {
            value = Objects.requireNonNull(value, "value").clone();
        }

        @Override
        public byte[] value() {
            return value.clone();
        }

        public int length() {
            return value.length;
        }

        /** The backing array without a copy; callers in this package must not modify it. */
        byte[] raw() {
            return value;
        }

        @Override
        public int typeId() {
            return TYPE_BYTE_ARRAY;
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof ByteArrayTag other && Arrays.equals(value, other.value);
        }

        @Override
        public int hashCode() {
            return Arrays.hashCode(value);
        }

        @Override
        public String toString() {
            return "ByteArrayTag[length=" + value.length + "]";
        }
    }

    public record IntArrayTag(int[] value) implements Tag {

        public IntArrayTag {
            value = Objects.requireNonNull(value, "value").clone();
        }

        @Override
        public int[] value() {
            return value.clone();
        }

        public int length() {
            return value.length;
        }

        /** The backing array without a copy; callers in this package must not modify it. */
        int[] raw() {
            return value;
        }

        @Override
        public int typeId() {
            return TYPE_INT_ARRAY;
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof IntArrayTag other && Arrays.equals(value, other.value);
        }

        @Override
        public int hashCode() {
            return Arrays.hashCode(value);
        }

        @Override
        public String toString() {
            return "IntArrayTag[length=" + value.length + "]";
        }
    }

    public record LongArrayTag(long[] value) implements Tag {

        public LongArrayTag {
            value = Objects.requireNonNull(value, "value").clone();
        }

        @Override
        public long[] value() {
            return value.clone();
        }

        public int length() {
            return value.length;
        }

        /** The backing array without a copy; callers in this package must not modify it. */
        long[] raw() {
            return value;
        }

        @Override
        public int typeId() {
            return TYPE_LONG_ARRAY;
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof LongArrayTag other && Arrays.equals(value, other.value);
        }

        @Override
        public int hashCode() {
            return Arrays.hashCode(value);
        }

        @Override
        public String toString() {
            return "LongArrayTag[length=" + value.length + "]";
        }
    }
}
