package org.alex_melan.strata.format.container;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.zip.CRC32C;
import org.alex_melan.strata.format.StrataFormatException;
import org.jspecify.annotations.Nullable;

/**
 * Byte layout of a region file, format version 1: the 64-byte file header and the 28-byte record header, with their
 * CRC32C checksums. Big-endian throughout. Pure functions over arrays; all I/O is in {@link RegionContainer}.
 *
 * <pre>
 * File header, 64 bytes at offset 0:
 *   [0..8)   magic "STRATA\r\n"
 *   [8..10)  u16 formatVersion = 1        [10..12) u16 flags = 0
 *   [12..16) i32 regionX                  [16..20) i32 regionZ
 *   [20..28) u64 checkpointOffset (0 = no checkpoint)
 *   [28..60) zeros (reserved)             [60..64) u32 crc32c(bytes 0..60)
 *
 * Records follow from offset 64, back to back, unaligned. Record header, 28 bytes:
 *   [0..4)   u32 magic 0x53524331 ("SRC1")
 *   [4]      u8 type (1 = CHUNK, 2 = TOMBSTONE, 3 = CHECKPOINT)
 *   [5]      u8 codec
 *   [6..8)   u16 index (0..1023; 0xFFFF for CHECKPOINT)
 *   [8..12)  u32 dictId                   [12..16) u32 timestamp
 *   [16..20) u32 rawLength                [20..24) u32 bodyLength
 *   [24..28) u32 crc32c(header bytes 0..24, then the body)
 * followed by the body (bodyLength bytes).
 * </pre>
 */
final class RecordCodec {

    static final int FORMAT_VERSION = 1;
    static final int FILE_HEADER_BYTES = 64;
    static final int RECORD_HEADER_BYTES = 28;
    static final int RECORD_MAGIC = 0x53524331;
    /** Chunk slots in a region: 32 × 32. */
    static final int CHUNKS = 1024;
    /** The index field of a CHECKPOINT record, which belongs to no chunk. */
    static final int CHECKPOINT_INDEX = 0xFFFF;
    /** Largest body a record may have: it must fit a Java array. Larger lengths are treated as garbage. */
    static final long MAX_BODY_BYTES = Integer.MAX_VALUE - 64;

    private static final byte[] FILE_MAGIC = "STRATA\r\n".getBytes(StandardCharsets.US_ASCII);
    private static final int FILE_CRC_OFFSET = 60;
    private static final int RECORD_CRC_OFFSET = 24;

    private RecordCodec() {}

    enum RecordType {
        CHUNK(1),
        TOMBSTONE(2),
        /** Reserved for checkpoints of the chunk table; a full scan steps over them. */
        CHECKPOINT(3);

        final int id;

        RecordType(int id) {
            this.id = id;
        }

        static @Nullable RecordType of(int id) {
            for (RecordType type : values()) {
                if (type.id == id) {
                    return type;
                }
            }
            return null;
        }
    }

    /** The decoded fields of a file header that passed every check of {@link #decodeFileHeader}. */
    record FileHeader(int regionX, int regionZ, long checkpointOffset) {}

    /**
     * A record header whose structure is plausible: valid magic, a known type and an index that fits the type. Its
     * checksum has not been verified yet, so none of the fields can be trusted until it is.
     *
     * @param codec the raw codec byte, unvalidated
     * @param bodyLength u32 body length, 0..{@link #MAX_BODY_BYTES}
     * @param crc the stored checksum
     */
    record RecordHeader(
            RecordType type, int codec, int index, int dictId, int timestamp, int rawLength, long bodyLength, int crc) {

        long recordBytes() {
            return RECORD_HEADER_BYTES + bodyLength;
        }
    }

    static byte[] encodeFileHeader(int regionX, int regionZ, long checkpointOffset) {
        ByteBuffer header = ByteBuffer.allocate(FILE_HEADER_BYTES);
        header.put(FILE_MAGIC)
                .putShort((short) FORMAT_VERSION)
                .putShort((short) 0)
                .putInt(regionX)
                .putInt(regionZ)
                .putLong(checkpointOffset);
        header.putInt(FILE_CRC_OFFSET, crc(header.array(), FILE_CRC_OFFSET));
        return header.array();
    }

    /**
     * Checks, in this order: magic, format version (a newer version is reported as such even if its header layout no
     * longer matches this checksum), checksum, flags.
     *
     * @param header the first 64 bytes of the file
     */
    static FileHeader decodeFileHeader(byte[] header) throws StrataFormatException {
        if (header.length != FILE_HEADER_BYTES) {
            throw new IllegalArgumentException("file header must be 64 bytes");
        }
        if (!Arrays.equals(header, 0, FILE_MAGIC.length, FILE_MAGIC, 0, FILE_MAGIC.length)) {
            throw new StrataFormatException("not a Strata region file (bad magic)");
        }
        ByteBuffer in = ByteBuffer.wrap(header);
        int version = Short.toUnsignedInt(in.getShort(8));
        boolean crcOk = in.getInt(FILE_CRC_OFFSET) == crc(header, FILE_CRC_OFFSET);
        if (version > FORMAT_VERSION) {
            throw new StrataFormatException("unsupported format version " + version + " (this build reads version "
                    + FORMAT_VERSION + (crcOk ? "; update Strata" : "; the header checksum also fails") + ")");
        }
        if (!crcOk) {
            throw new StrataFormatException("corrupt header: checksum mismatch");
        }
        if (version < FORMAT_VERSION) {
            throw new StrataFormatException("corrupt header: invalid format version " + version);
        }
        int flags = Short.toUnsignedInt(in.getShort(10));
        if (flags != 0) {
            throw new StrataFormatException("unsupported header flags 0x" + Integer.toHexString(flags));
        }
        return new FileHeader(in.getInt(12), in.getInt(16), in.getLong(20));
    }

    /**
     * The 28-byte header of a record with the given fields and body, checksum included.
     *
     * @throws IllegalArgumentException if a field does not fit its slot
     */
    static byte[] encodeRecordHeader(
            RecordType type, int codec, int index, int dictId, int timestamp, int rawLength, byte[] body) {
        if (codec < 0 || codec > 0xFF) {
            throw new IllegalArgumentException("codec id does not fit a byte: " + codec);
        }
        if (type == RecordType.CHECKPOINT ? index != CHECKPOINT_INDEX : index < 0 || index >= CHUNKS) {
            throw new IllegalArgumentException("index " + index + " is invalid for a " + type + " record");
        }
        if (body.length > MAX_BODY_BYTES) {
            throw new IllegalArgumentException("record body too large: " + body.length + " bytes");
        }
        ByteBuffer header = ByteBuffer.allocate(RECORD_HEADER_BYTES);
        header.putInt(RECORD_MAGIC)
                .put((byte) type.id)
                .put((byte) codec)
                .putShort((short) index)
                .putInt(dictId)
                .putInt(timestamp)
                .putInt(rawLength)
                .putInt(body.length);
        CRC32C crc = newRecordCrc(header.array());
        crc.update(body);
        header.putInt(RECORD_CRC_OFFSET, (int) crc.getValue());
        return header.array();
    }

    /**
     * Decodes a record header if its structure is plausible, else returns null: wrong magic, unknown type, an index
     * outside 0..1023 (or other than 0xFFFF for CHECKPOINT), or a body length over {@link #MAX_BODY_BYTES}. Whether
     * the body fits the file is for the caller to check. The checksum is not verified here.
     *
     * @param header 28 bytes
     */
    static @Nullable RecordHeader decodeRecordHeader(byte[] header) {
        ByteBuffer in = ByteBuffer.wrap(header, 0, RECORD_HEADER_BYTES);
        if (in.getInt(0) != RECORD_MAGIC) {
            return null;
        }
        RecordType type = RecordType.of(Byte.toUnsignedInt(in.get(4)));
        if (type == null) {
            return null;
        }
        int index = Short.toUnsignedInt(in.getShort(6));
        if (type == RecordType.CHECKPOINT ? index != CHECKPOINT_INDEX : index >= CHUNKS) {
            return null;
        }
        long bodyLength = Integer.toUnsignedLong(in.getInt(20));
        if (bodyLength > MAX_BODY_BYTES) {
            return null;
        }
        return new RecordHeader(
                type,
                Byte.toUnsignedInt(in.get(5)),
                index,
                in.getInt(8),
                in.getInt(12),
                in.getInt(16),
                bodyLength,
                in.getInt(RECORD_CRC_OFFSET));
    }

    /** The checksum stored in an encoded record header. */
    static int storedCrc(byte[] header) {
        return ByteBuffer.wrap(header).getInt(RECORD_CRC_OFFSET);
    }

    /** A CRC32C primed with the checksummed part of a record header; feed it the body, then compare. */
    static CRC32C newRecordCrc(byte[] header) {
        CRC32C crc = new CRC32C();
        crc.update(header, 0, RECORD_CRC_OFFSET);
        return crc;
    }

    private static int crc(byte[] bytes, int length) {
        CRC32C crc = new CRC32C();
        crc.update(bytes, 0, length);
        return (int) crc.getValue();
    }
}
