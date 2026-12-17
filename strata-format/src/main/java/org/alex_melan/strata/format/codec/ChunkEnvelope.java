package org.alex_melan.strata.format.codec;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.alex_melan.strata.format.StrataFormatException;

/**
 * Self-describing byte form of an {@link EncodedChunk}, used wherever a chunk travels without a container record
 * around it.
 *
 * <p>Layout, big-endian: {@code u8 magic (0x5A)}, {@code u8 codec}, {@code u32 dictId}, {@code u32 rawLength}, then the
 * body up to the end of the buffer.
 */
public final class ChunkEnvelope {

    static final int MAGIC = 0x5A;
    static final int HEADER_SIZE = 1 + 1 + 4 + 4;

    private ChunkEnvelope() {}

    public static byte[] wrap(EncodedChunk chunk) {
        byte[] body = chunk.body();
        return ByteBuffer.allocate(HEADER_SIZE + body.length)
                .put((byte) MAGIC)
                .put((byte) chunk.codec().id())
                .putInt(chunk.dictId())
                .putInt(chunk.rawLength())
                .put(body)
                .array();
    }

    /**
     * Reads an envelope from the buffer's position to its limit, independent of the buffer's byte order. On success
     * the position is moved to the limit; on failure the buffer is left untouched.
     *
     * @throws StrataFormatException if the bytes are not a well-formed envelope
     */
    public static EncodedChunk unwrap(ByteBuffer buf) throws StrataFormatException {
        ByteBuffer in = buf.slice().order(ByteOrder.BIG_ENDIAN);
        if (in.remaining() < HEADER_SIZE) {
            throw new StrataFormatException(
                    "Chunk envelope too short: " + in.remaining() + " bytes, header needs " + HEADER_SIZE);
        }
        int magic = in.get() & 0xFF;
        if (magic != MAGIC) {
            throw new StrataFormatException(
                    "Bad chunk envelope magic 0x" + Integer.toHexString(magic) + ", expected 0x5a");
        }
        CodecId codec = CodecId.of(in.get() & 0xFF);
        int dictId = in.getInt();
        int rawLength = in.getInt();
        if (rawLength < 0) {
            throw new StrataFormatException(
                    "Chunk envelope rawLength " + Integer.toUnsignedString(rawLength) + " is too large");
        }
        byte[] body = new byte[in.remaining()];
        in.get(body);
        buf.position(buf.limit());
        return new EncodedChunk(codec, dictId, rawLength, body);
    }
}
