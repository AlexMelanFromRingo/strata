package org.alex_melan.strata.format.nbt;

/**
 * The six numeric tags as immutable records. {@link FloatTag} and {@link DoubleTag} compare by their raw bits, so a NaN
 * keeps its payload and {@code 0.0} differs from {@code -0.0}: the NBT bytes are what is preserved, not IEEE equality.
 */
public final class NumericTags {

    private NumericTags() {}

    public record ByteTag(byte value) implements Tag {
        @Override
        public int typeId() {
            return TYPE_BYTE;
        }
    }

    public record ShortTag(short value) implements Tag {
        @Override
        public int typeId() {
            return TYPE_SHORT;
        }
    }

    public record IntTag(int value) implements Tag {
        @Override
        public int typeId() {
            return TYPE_INT;
        }
    }

    public record LongTag(long value) implements Tag {
        @Override
        public int typeId() {
            return TYPE_LONG;
        }
    }

    public record FloatTag(float value) implements Tag {
        @Override
        public int typeId() {
            return TYPE_FLOAT;
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof FloatTag other && rawBits() == other.rawBits();
        }

        @Override
        public int hashCode() {
            return Integer.hashCode(rawBits());
        }

        /** The bits that are written to the wire. */
        public int rawBits() {
            return Float.floatToRawIntBits(value);
        }
    }

    public record DoubleTag(double value) implements Tag {
        @Override
        public int typeId() {
            return TYPE_DOUBLE;
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof DoubleTag other && rawBits() == other.rawBits();
        }

        @Override
        public int hashCode() {
            return Long.hashCode(rawBits());
        }

        /** The bits that are written to the wire. */
        public long rawBits() {
            return Double.doubleToRawLongBits(value);
        }
    }
}
