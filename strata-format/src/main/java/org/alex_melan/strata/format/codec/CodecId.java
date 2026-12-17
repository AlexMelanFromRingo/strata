package org.alex_melan.strata.format.codec;

import org.alex_melan.strata.format.StrataFormatException;

/** How a chunk payload is stored. The numeric ids are part of the on-disk format; id 2 is reserved for the dense codec. */
public enum CodecId {
    /** Stored verbatim. */
    RAW(0),
    /** A single zstd frame, optionally compressed with a dictionary. */
    ZSTD(1);

    private final int id;

    CodecId(int id) {
        this.id = id;
    }

    public int id() {
        return id;
    }

    /** The codec with the given on-disk id; unknown or reserved ids are an error, not a guess. */
    public static CodecId of(int id) throws StrataFormatException {
        for (CodecId codec : values()) {
            if (codec.id == id) {
                return codec;
            }
        }
        throw new StrataFormatException("Unknown chunk codec id " + id);
    }
}
