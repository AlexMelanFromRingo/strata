package org.alex_melan.strata.format.container;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.zip.CRC32C;
import org.alex_melan.strata.format.NewerFormatException;
import org.alex_melan.strata.format.StrataFormatException;
import org.jspecify.annotations.Nullable;

/**
 * Byte layout of a region file, format version 1: the 64-byte file header and the 32-byte record header, with their
 * CRC32C checksums. Big-endian throughout. Pure functions over arrays; all I/O is in {@link RegionContainer}.
 *
 * <pre>
 * File header, 64 bytes at offset 0:
 *   [0..8)   magic "STRATA\r\n"
 *   [8..10)  u16 formatVersion = 1        [10..12) u16 flags: bit 0 = appends forced; others 0
 *   [12..16) i32 regionX                  [16..20) i32 regionZ
 *   [20..28) u64 checkpointOffset (0 = no checkpoint)
 *   [28..36) u64 nonce: random, never 0, drawn when the file is created (controller ruling R33)
 *   [36..60) zeros (reserved)             [60..64) u32 crc32c(bytes 0..60)
 *
 * Records follow from offset 64, back to back, unaligned. Record header, 32 bytes:
 *   [0..4)   u32 magic 0x53524331 ("SRC1")
 *   [4]      u8 type (1 = CHUNK, 2 = TOMBSTONE, 3 = CHECKPOINT)
 *   [5]      u8 codec
 *   [6..8)   u16 index (0..1023; 0xFFFF for CHECKPOINT)
 *   [8..12)  u32 dictId                   [12..16) u32 timestamp
 *   [16..20) u32 rawLength                [20..24) u32 bodyLength
 *   [24..28) u32 headerCrc = crc32c(nonce, header bytes 0..24)
 *   [28..32) u32 bodyCrc = crc32c(nonce, body)
 * followed by the body (bodyLength bytes). crc32c(nonce, x) is the CRC32C of the file's 8 nonce bytes (big-endian)
 * followed by x.
 * </pre>
 *
 * <p>The nonce binds every record to its file: a record image from another region file, or from this region's file as
 * it was before a compaction (which writes a new file with a new nonce), never verifies here, so recovery cannot take
 * stale or foreign bytes for a record. (All the checksums see of the nonce is its own CRC32C, so two files are told
 * apart by 32 bits; {@link NonceRecovery} makes use of that.) A header with nonce 0 was written by a pre-release build
 * and is refused.
 *
 * <p>The flag "appends forced" says that every record appended since the checkpoint the header points to (since the
 * file was created, if it points to none) was forced to disk before the next one was appended. A crash cannot leave a
 * hole in front of an intact record of such a file, so damage there is bit rot; {@link RegionContainer} describes when
 * the flag is set and cleared.
 *
 * <p>The record header has its own checksum so that a damaged {@code bodyLength} or {@code index} is detected before it
 * is used: with one checksum over header and body, a corrupt record's length and slot could not be trusted.
 *
 * <p>The body of a CHECKPOINT record is described in {@link CheckpointCodec}.
 *
 * <p>Compatibility rule for later format versions: the magic, the {@code formatVersion} field and the checksum at
 * bytes 60..64 over bytes 0..60 keep their places, so that this build recognises a newer file (valid checksum,
 * higher version) and refuses it instead of mistaking it for a damaged header.
 */
final class RecordCodec {

    static final int FORMAT_VERSION = 1;
    static final int FILE_HEADER_BYTES = 64;
    static final int RECORD_HEADER_BYTES = 32;
    static final int RECORD_MAGIC = 0x53524331;
    /** Chunk slots in a region: 32 × 32. */
    static final int CHUNKS = 1024;
    /** The index field of a CHECKPOINT record, which belongs to no chunk. */
    static final int CHECKPOINT_INDEX = 0xFFFF;
    /** Largest body a record may have: it must fit a Java array. Larger lengths are treated as garbage. */
    static final long MAX_BODY_BYTES = Integer.MAX_VALUE - 64;

    private static final byte[] FILE_MAGIC = "STRATA\r\n".getBytes(StandardCharsets.US_ASCII);
    private static final int FLAGS_OFFSET = 10;
    private static final int FLAG_APPENDS_FORCED = 1;
    private static final int NONCE_OFFSET = 28;
    private static final int FILE_CRC_OFFSET = 60;
    private static final SecureRandom NONCES = new SecureRandom();
    private static final int HEADER_CRC_OFFSET = 24;
    private static final int BODY_CRC_OFFSET = 28;

    private RecordCodec() {}

    enum RecordType {
        CHUNK(1),
        TOMBSTONE(2),
        /** A snapshot of the chunk table ({@link CheckpointCodec}); a scan of the records steps over it. */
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

    /**
     * The decoded fields of a file header that passed every check of {@link #decodeFileHeader}.
     *
     * @param appendsForced every record appended since the checkpoint was forced to disk before the next append
     */
    record FileHeader(int regionX, int regionZ, long checkpointOffset, long nonce, boolean appendsForced) {}

    /**
     * A valid record header: its header checksum matches, the magic is right, the type is known, the index fits the
     * type and the body length is at most {@link #MAX_BODY_BYTES}. Its fields can be trusted; the body is not checked.
     *
     * @param codec the raw codec byte, unvalidated
     * @param bodyLength u32 body length, 0..{@link #MAX_BODY_BYTES}
     * @param headerCrc the stored checksum of the nonce and header bytes 0..24
     * @param bodyCrc the stored checksum of the nonce and the body (bytes 28..32 are not covered by {@code headerCrc})
     */
    record RecordHeader(
            RecordType type,
            int codec,
            int index,
            int dictId,
            int timestamp,
            int rawLength,
            long bodyLength,
            int headerCrc,
            int bodyCrc) {

        long recordBytes() {
            return RECORD_HEADER_BYTES + bodyLength;
        }
    }

    /** A random file nonce, never 0. */
    static long newNonce() {
        long nonce;
        do {
            nonce = NONCES.nextLong();
        } while (nonce == 0);
        return nonce;
    }

    static byte[] encodeFileHeader(int regionX, int regionZ, long checkpointOffset, long nonce,
            boolean appendsForced) {
        if (nonce == 0) {
            throw new IllegalArgumentException("a file nonce is never 0");
        }
        ByteBuffer header = ByteBuffer.allocate(FILE_HEADER_BYTES);
        header.put(FILE_MAGIC)
                .putShort((short) FORMAT_VERSION)
                .putShort((short) (appendsForced ? FLAG_APPENDS_FORCED : 0))
                .putInt(regionX)
                .putInt(regionZ)
                .putLong(checkpointOffset)
                .putLong(nonce);
        header.putInt(FILE_CRC_OFFSET, crc(header.array(), FILE_CRC_OFFSET));
        return header.array();
    }

    /**
     * The nonce bytes of a file header, without any check: for a header whose checksum fails (torn by a crash while
     * it was rewritten: every rewrite keeps the nonce, so those bytes are the same in the old and the new header).
     */
    static long fileNonce(byte[] header) {
        return ByteBuffer.wrap(header).getLong(NONCE_OFFSET);
    }

    /**
     * Decodes a file header. The checksum is checked first: if it fails, no field can be trusted, not even the format
     * version (a damaged version byte must not pass for a newer format), and the result is null. Only a header whose
     * checksum matches is then checked for magic, format version, and flags.
     *
     * @param header the first 64 bytes of the file
     * @return the header, or null if its checksum fails (a header torn by a crash while it was rewritten, or damaged)
     * @throws StrataFormatException if the checksum matches but the header is not one this build reads: another
     *     file type, a newer format version ("unsupported format version"), unknown flags, or no nonce (a file of a
     *     pre-release build, whose records this build cannot verify)
     */
    static @Nullable FileHeader decodeFileHeader(byte[] header) throws StrataFormatException {
        if (header.length != FILE_HEADER_BYTES) {
            throw new IllegalArgumentException("file header must be 64 bytes");
        }
        ByteBuffer in = ByteBuffer.wrap(header);
        if (in.getInt(FILE_CRC_OFFSET) != crc(header, FILE_CRC_OFFSET)) {
            return null;
        }
        if (!Arrays.equals(header, 0, FILE_MAGIC.length, FILE_MAGIC, 0, FILE_MAGIC.length)) {
            throw new StrataFormatException("not a Strata region file (bad magic)");
        }
        int version = Short.toUnsignedInt(in.getShort(8));
        if (version > FORMAT_VERSION) {
            throw new NewerFormatException("unsupported format version " + version + " (this build reads version "
                    + FORMAT_VERSION + "; update Strata)");
        }
        if (version < FORMAT_VERSION) {
            throw new StrataFormatException("corrupt header: invalid format version " + version);
        }
        int flags = Short.toUnsignedInt(in.getShort(FLAGS_OFFSET));
        if ((flags & ~FLAG_APPENDS_FORCED) != 0) {
            throw new NewerFormatException("unsupported header flags 0x" + Integer.toHexString(flags)
                    + "; update Strata");
        }
        long nonce = in.getLong(NONCE_OFFSET);
        if (nonce == 0) {
            throw new StrataFormatException("written by a pre-release build of Strata (the header has no file nonce),"
                    + " whose records this build cannot verify; export it with the build that wrote it");
        }
        return new FileHeader(in.getInt(12), in.getInt(16), in.getLong(20), nonce, (flags & FLAG_APPENDS_FORCED) != 0);
    }

    /**
     * The 32-byte header of a record of the file with this nonce, with the given fields and body, both checksums
     * included.
     *
     * @throws IllegalArgumentException if a field does not fit its slot
     */
    static byte[] encodeRecordHeader(long nonce,
            RecordType type, int codec, int index, int dictId, int timestamp, int rawLength, byte[] body) {
        return encodeRecordHeader(nonce, type, codec, index, dictId, timestamp, rawLength, body.length,
                bodyCrc(nonce, body, 0, body.length));
    }

    /** Like the other one, for a body whose checksum (with this nonce) is already known. */
    static byte[] encodeRecordHeader(long nonce, RecordType type, int codec, int index, int dictId, int timestamp,
            int rawLength, long bodyLength, int bodyCrc) {
        if (codec < 0 || codec > 0xFF) {
            throw new IllegalArgumentException("codec id does not fit a byte: " + codec);
        }
        if (type == RecordType.CHECKPOINT ? index != CHECKPOINT_INDEX : index < 0 || index >= CHUNKS) {
            throw new IllegalArgumentException("index " + index + " is invalid for a " + type + " record");
        }
        if (bodyLength > MAX_BODY_BYTES) {
            throw new IllegalArgumentException("record body too large: " + bodyLength + " bytes");
        }
        ByteBuffer header = ByteBuffer.allocate(RECORD_HEADER_BYTES);
        header.putInt(RECORD_MAGIC)
                .put((byte) type.id)
                .put((byte) codec)
                .putShort((short) index)
                .putInt(dictId)
                .putInt(timestamp)
                .putInt(rawLength)
                .putInt((int) bodyLength);
        header.putInt(seeded(nonce, header.array(), 0, HEADER_CRC_OFFSET));
        header.putInt(bodyCrc);
        return header.array();
    }

    /** A CRC32C that has already taken in the file nonce: update it with a body to get the body checksum. */
    static CRC32C crcFor(long nonce) {
        CRC32C crc = new CRC32C();
        crc.update(ByteBuffer.allocate(Long.BYTES).putLong(0, nonce).array());
        return crc;
    }

    /** {@code crc32c(nonce, bytes[off, off + len))}: the checksum a body of the file with this nonce must have. */
    static int bodyCrc(long nonce, byte[] bytes, int off, int len) {
        return seeded(nonce, bytes, off, len);
    }

    private static int seeded(long nonce, byte[] bytes, int off, int len) {
        CRC32C crc = crcFor(nonce);
        crc.update(bytes, off, len);
        return (int) crc.getValue();
    }

    /**
     * Decodes a record header if it is valid in the file with this nonce, else returns null: wrong magic, header
     * checksum mismatch (also: a record of another file), unknown type, an index outside 0..1023 (or other than 0xFFFF
     * for CHECKPOINT), or a body length over {@link #MAX_BODY_BYTES}. Whether the body fits the file, and whether it
     * matches {@code bodyCrc}, is for the caller to check.
     *
     * @param header 32 bytes
     */
    static @Nullable RecordHeader decodeRecordHeader(byte[] header, long nonce) {
        ByteBuffer in = ByteBuffer.wrap(header, 0, RECORD_HEADER_BYTES);
        if (in.getInt(0) != RECORD_MAGIC
                || in.getInt(HEADER_CRC_OFFSET) != seeded(nonce, header, 0, HEADER_CRC_OFFSET)) {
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
                in.getInt(HEADER_CRC_OFFSET),
                in.getInt(BODY_CRC_OFFSET));
    }

    private static int crc(byte[] bytes, int length) {
        CRC32C crc = new CRC32C();
        crc.update(bytes, 0, length);
        return (int) crc.getValue();
    }
}
