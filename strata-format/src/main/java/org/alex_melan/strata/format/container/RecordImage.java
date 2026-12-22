package org.alex_melan.strata.format.container;

import static org.alex_melan.strata.format.container.RecordCodec.RECORD_HEADER_BYTES;

import com.github.luben.zstd.Zstd;
import java.util.Arrays;
import org.alex_melan.strata.format.StrataFormatException;
import org.alex_melan.strata.format.codec.ChunkCodec;
import org.alex_melan.strata.format.codec.CodecId;
import org.alex_melan.strata.format.codec.EncodedChunk;
import org.alex_melan.strata.format.container.RecordCodec.RecordHeader;
import org.alex_melan.strata.format.container.RecordCodec.RecordType;
import org.jspecify.annotations.Nullable;

/**
 * A chunk record outside its region file, as the plugin copies it to {@code strata/quarantine/*.rec}: the 32-byte
 * record header and the body, byte for byte as they were on disk, whole or not.
 *
 * <p>A record's checksums are seeded with the nonce of its file, which a copy does not name and compaction replaces.
 * It is not needed: the header checksum tells what the nonce did to it ({@link NonceRecovery}), and the body checksum,
 * which must fit the same nonce, then proves both parts.
 *
 * @param index the slot, {@code localZ * 32 + localX}; -1 if the header is damaged
 * @param timestamp when the chunk was written, epoch seconds; 0 if the header is damaged
 * @param chunk the encoded chunk
 * @param verified whether the checksums of the record prove all of the above. If not, the header is damaged and
 *     {@code chunk} is a whole zstd frame with a checksum of its own content, so that decoding it proves the chunk
 */
public record RecordImage(int index, int timestamp, EncodedChunk chunk, boolean verified) {

    private static final int ZSTD_MAGIC = 0xFD2FB528;
    /** In the byte after the magic number: the frame ends with a checksum of the content. */
    private static final int ZSTD_CHECKSUM_FLAG = 0x04;

    /**
     * Takes a record apart.
     *
     * @throws StrataFormatException if it is not the record of a chunk, or neither it nor its body can be proven
     */
    public static RecordImage parse(byte[] image) throws StrataFormatException {
        if (image.length < RECORD_HEADER_BYTES) {
            throw new StrataFormatException("the record is cut short: it has only " + image.length + " bytes");
        }
        byte[] body = Arrays.copyOfRange(image, RECORD_HEADER_BYTES, image.length);
        long nonce = NonceRecovery.nonceFor(NonceRecovery.checksumOfNonce(image));
        RecordHeader h = RecordCodec.decodeRecordHeader(image, nonce);
        if (h != null && h.bodyLength() == body.length
                && h.bodyCrc() == RecordCodec.bodyCrc(nonce, body, 0, body.length)) {
            if (h.type() != RecordType.CHUNK || h.rawLength() < 0) {
                throw new StrataFormatException("the record holds no chunk (" + h.type() + ")");
            }
            return new RecordImage(h.index(), h.timestamp(),
                    new EncodedChunk(CodecId.of(h.codec()), h.dictId(), h.rawLength(), body), true);
        }
        EncodedChunk frame = zstdFrame(body);
        if (frame == null) {
            throw new StrataFormatException("the record fails its checksums"
                    + (h != null && h.bodyLength() > body.length ? " (it may be cut short: it has " + body.length
                            + " of " + h.bodyLength() + " bytes)" : ""));
        }
        return new RecordImage(-1, 0, frame, false);
    }

    /** What the body says about itself, if it is a zstd frame that ends with a checksum; it may still be damaged. */
    private static @Nullable EncodedChunk zstdFrame(byte[] body) {
        if (body.length < 6 || littleEndianInt(body) != ZSTD_MAGIC || (body[4] & ZSTD_CHECKSUM_FLAG) == 0) {
            return null;
        }
        long rawLength = Zstd.getFrameContentSize(body, 0, body.length);
        long dictId = Zstd.getDictIdFromFrame(body);
        return rawLength < 0 || rawLength > ChunkCodec.MAX_RAW_LENGTH ? null
                : new EncodedChunk(CodecId.ZSTD, (int) dictId, (int) rawLength, body);
    }

    private static int littleEndianInt(byte[] b) {
        return b[0] & 0xFF | (b[1] & 0xFF) << 8 | (b[2] & 0xFF) << 16 | (b[3] & 0xFF) << 24;
    }
}
