package org.alex_melan.strata.format.container;

import static org.alex_melan.strata.format.container.RecordCodec.CHUNKS;
import static org.alex_melan.strata.format.container.RecordCodec.FILE_HEADER_BYTES;
import static org.alex_melan.strata.format.container.RecordCodec.RECORD_HEADER_BYTES;

import com.github.luben.zstd.Zstd;
import java.nio.ByteBuffer;
import org.alex_melan.strata.format.StrataFormatException;
import org.alex_melan.strata.format.codec.CodecId;
import org.alex_melan.strata.format.container.RecordCodec.RecordHeader;
import org.alex_melan.strata.format.container.RecordCodec.RecordType;
import org.jspecify.annotations.Nullable;

/**
 * The body of a CHECKPOINT record, format version 1: a snapshot of a region's chunk table, so that opening a file reads
 * this one record and the records after it instead of every record. Big-endian; pure functions, no I/O.
 *
 * <pre>
 * Record header: type CHECKPOINT, index 0xFFFF, codec 1 (zstd), rawLength 30 728, dictId 0, timestamp 0.
 * Body: one zstd frame (level 3) of a 30 728-byte table:
 *   1024 entries of 30 bytes, entry i for slot i (index = localZ * 32 + localX):
 *     [0..8)   u64 offset of the slot's latest record
 *     [8..12)  u32 bodyLength            [12..16) u32 rawLength
 *     [16..20) u32 dictId                [20..24) u32 timestamp
 *     [24]     u8 codec                  [25]     u8 state: 0 none, 1 chunk, 2 tombstone, 3 corrupted
 *     [26..30) u32 bodyCrc stored in that record's header (seeded with the file nonce)
 *   then u64 garbageBytes: superseded bytes before this checkpoint, the checkpoint the file header pointed to until
 *   now included (this checkpoint, which the header points to next, is not garbage).
 * </pre>
 *
 * <p>Only the fields that {@link ChunkEntry} defines for a state are stored; the others are 0, and so is every byte of
 * an entry in state 0. The record's own header checksum is not stored: it is a function of the fields above.
 *
 * <p>{@link #decode} checks every field on its own: a table with a value that {@link #encode} never writes for a file
 * in which the checkpoint starts at the given offset is rejected, and the caller then falls back to a full scan. It
 * does not check that the records it lists exist or are distinct: the record's checksums vouch for the table as a
 * whole, and every read checks the record it finds.
 */
final class CheckpointCodec {

    static final int ENTRY_BYTES = 30;
    /** Length of the uncompressed table: 1024 entries and the garbage counter. */
    static final int TABLE_BYTES = CHUNKS * ENTRY_BYTES + Long.BYTES;
    /** No valid checkpoint body is longer: the worst case of compressing {@link #TABLE_BYTES}. */
    static final long MAX_BODY_BYTES = Zstd.compressBound(TABLE_BYTES);

    private static final int LEVEL = 3;
    private static final int STATE_NONE = 0;
    private static final int STATE_CHUNK = 1;
    private static final int STATE_TOMBSTONE = 2;
    private static final int STATE_CORRUPTED = 3;

    private CheckpointCodec() {}

    /**
     * A decoded table.
     *
     * @param entries the latest record of each slot (null where none), offsets as in the file
     * @param bodyCrcs the {@code bodyCrc} of each of those records (0 where there is none)
     * @param garbageBytes see the class description
     */
    record Table(@Nullable ChunkEntry[] entries, int[] bodyCrcs, long garbageBytes) {}

    /** The compressed body for a table. */
    static byte[] encode(@Nullable ChunkEntry[] entries, int[] bodyCrcs, long garbageBytes) {
        if (entries.length != CHUNKS || bodyCrcs.length != CHUNKS) {
            throw new IllegalArgumentException("a checkpoint table has 1024 entries");
        }
        ByteBuffer table = ByteBuffer.allocate(TABLE_BYTES);
        for (int i = 0; i < CHUNKS; i++) {
            ChunkEntry e = entries[i];
            if (e == null) {
                table.position(table.position() + ENTRY_BYTES); // all zeros
                continue;
            }
            CodecId codec = e.codec();
            int state = e.tombstone() ? STATE_TOMBSTONE : e.corrupted() ? STATE_CORRUPTED : STATE_CHUNK;
            table.putLong(e.offset())
                    .putInt(e.bodyLength())
                    .putInt(e.rawLength())
                    .putInt(e.dictId())
                    .putInt(e.timestamp())
                    .put((byte) (codec == null ? 0 : codec.id()))
                    .put((byte) state)
                    .putInt(bodyCrcs[i]);
        }
        table.putLong(garbageBytes);
        return Zstd.compress(table.array(), LEVEL);
    }

    /** The 32-byte record header for a checkpoint with this body, in the file with this nonce. */
    static byte[] recordHeader(byte[] body, long nonce) {
        return RecordCodec.encodeRecordHeader(nonce,
                RecordType.CHECKPOINT, CodecId.ZSTD.id(), RecordCodec.CHECKPOINT_INDEX, 0, 0, TABLE_BYTES, body);
    }

    /**
     * Decodes and validates the table of the checkpoint record at {@code checkpointOffset}, whose header {@code h} is
     * valid and whose {@code body} matches its checksum.
     *
     * @throws StrataFormatException if an entry or the garbage counter is impossible for that position
     */
    static Table decode(RecordHeader h, byte[] body, long checkpointOffset) throws StrataFormatException {
        if (h.type() != RecordType.CHECKPOINT || h.codec() != CodecId.ZSTD.id() || h.rawLength() != TABLE_BYTES) {
            throw new StrataFormatException("not a version 1 checkpoint record");
        }
        if (body.length == 0) { // zstd-jni answers an empty input with an index exception, not an error code
            throw new StrataFormatException("checkpoint table is empty");
        }
        byte[] raw = new byte[TABLE_BYTES];
        long length;
        try {
            length = Zstd.decompressByteArray(raw, 0, raw.length, body, 0, body.length);
        } catch (RuntimeException e) { // ZstdException, or whatever else the native binding throws on bad input
            throw new StrataFormatException("checkpoint table does not decompress: " + e.getMessage(), e);
        }
        if (length != TABLE_BYTES) {
            throw new StrataFormatException("checkpoint table has " + length + " bytes, expected " + TABLE_BYTES);
        }
        ByteBuffer in = ByteBuffer.wrap(raw);
        ChunkEntry[] entries = new ChunkEntry[CHUNKS];
        int[] bodyCrcs = new int[CHUNKS];
        for (int i = 0; i < CHUNKS; i++) {
            entries[i] = entry(in, i, checkpointOffset);
            bodyCrcs[i] = in.getInt(i * ENTRY_BYTES + 26);
        }
        long garbage = in.getLong(CHUNKS * ENTRY_BYTES);
        if (garbage < 0 || garbage > checkpointOffset - FILE_HEADER_BYTES) {
            throw new StrataFormatException("checkpoint garbage counter out of range: " + garbage);
        }
        return new Table(entries, bodyCrcs, garbage);
    }

    private static @Nullable ChunkEntry entry(ByteBuffer in, int index, long checkpointOffset)
            throws StrataFormatException {
        int at = index * ENTRY_BYTES;
        long offset = in.getLong(at);
        long bodyLength = Integer.toUnsignedLong(in.getInt(at + 8));
        int rawLength = in.getInt(at + 12);
        int dictId = in.getInt(at + 16);
        int timestamp = in.getInt(at + 20);
        int codec = Byte.toUnsignedInt(in.get(at + 24));
        int state = Byte.toUnsignedInt(in.get(at + 25));
        int bodyCrc = in.getInt(at + 26);
        if (state == STATE_NONE) {
            if (offset != 0 || bodyLength != 0 || rawLength != 0 || dictId != 0 || timestamp != 0 || codec != 0
                    || bodyCrc != 0) {
                throw invalid(index, "an empty slot with data");
            }
            return null;
        }
        if (offset < FILE_HEADER_BYTES
                || bodyLength > RecordCodec.MAX_BODY_BYTES
                || offset > checkpointOffset - RECORD_HEADER_BYTES - bodyLength) {
            throw invalid(index, "a record outside the file before the checkpoint");
        }
        return switch (state) {
            case STATE_CHUNK -> {
                if (rawLength < 0) {
                    throw invalid(index, "a raw length over 2^31");
                }
                CodecId id;
                try {
                    id = CodecId.of(codec);
                } catch (StrataFormatException e) {
                    throw invalid(index, "unknown codec " + codec);
                }
                yield new ChunkEntry(index, false, id, dictId, rawLength, offset, (int) bodyLength, timestamp, false);
            }
            case STATE_TOMBSTONE -> {
                if (rawLength != 0 || dictId != 0 || codec != 0) {
                    throw invalid(index, "a tombstone with chunk fields");
                }
                yield new ChunkEntry(index, true, null, 0, 0, offset, (int) bodyLength, timestamp, false);
            }
            case STATE_CORRUPTED -> {
                if (rawLength != 0 || dictId != 0 || timestamp != 0 || codec != 0) {
                    throw invalid(index, "a corrupted entry with chunk fields");
                }
                yield new ChunkEntry(index, false, null, 0, 0, offset, (int) bodyLength, 0, true);
            }
            default -> throw invalid(index, "unknown state " + state);
        };
    }

    private static StrataFormatException invalid(int index, String what) {
        return new StrataFormatException("checkpoint entry " + index + " holds " + what);
    }
}
