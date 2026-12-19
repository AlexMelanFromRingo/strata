package org.alex_melan.strata.format.nbt;

import java.util.Objects;

/**
 * A string tag. On the wire strings are Java's modified UTF-8 with a 16-bit length, so at most 65535 encoded bytes;
 * longer strings are accepted here and rejected when written.
 */
public record StringTag(String value) implements Tag {

    public StringTag {
        Objects.requireNonNull(value, "value");
    }

    @Override
    public int typeId() {
        return TYPE_STRING;
    }
}
