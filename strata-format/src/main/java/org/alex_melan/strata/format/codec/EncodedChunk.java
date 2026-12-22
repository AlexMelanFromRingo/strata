package org.alex_melan.strata.format.codec;

import java.util.Arrays;
import java.util.Objects;

/**
 * One encoded chunk payload.
 *
 * <p>{@code dictId == 0} means no dictionary; {@link CodecId#DENSE} always names its model. {@code rawLength} is the length of the original bytes, so a decoder can
 * allocate once and detect a body that does not decode to exactly that many bytes.
 *
 * <p>The record holds the {@code body} array itself (no defensive copies) and compares, hashes and prints it by
 * content. Treat it as immutable.
 *
 * @param codec the codec that produced {@code body}
 * @param dictId id of the zstd dictionary, or of the dense model, that was used; 0 for none
 * @param rawLength length in bytes of the uncompressed payload, never negative
 * @param body the encoded bytes
 */
public record EncodedChunk(CodecId codec, int dictId, int rawLength, byte[] body) {

    public EncodedChunk {
        Objects.requireNonNull(codec, "codec");
        Objects.requireNonNull(body, "body");
        if (rawLength < 0) {
            throw new IllegalArgumentException("rawLength must not be negative: " + rawLength);
        }
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof EncodedChunk other
                && codec == other.codec
                && dictId == other.dictId
                && rawLength == other.rawLength
                && Arrays.equals(body, other.body);
    }

    @Override
    public int hashCode() {
        return 31 * Objects.hash(codec, dictId, rawLength) + Arrays.hashCode(body);
    }

    @Override
    public String toString() {
        return "EncodedChunk[codec=%s, dictId=0x%08x, rawLength=%d, body=%d bytes (hash 0x%08x)]"
                .formatted(codec, dictId, rawLength, body.length, Arrays.hashCode(body));
    }
}
