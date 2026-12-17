package org.alex_melan.strata.format.container;

import org.alex_melan.strata.format.codec.CodecId;
import org.jspecify.annotations.Nullable;

/**
 * What a {@link RegionContainer} knows about the current (latest) record of one chunk slot. An entry is in exactly one
 * of three states:
 *
 * <ul>
 *   <li><b>chunk</b> ({@code !tombstone && !corrupted}): a readable chunk; every field is meaningful;
 *   <li><b>tombstone</b>: the chunk was deleted; {@code codec} is null, {@code dictId} and {@code rawLength} are 0,
 *       {@code bodyLength} is 0 (as written by {@link RegionContainer}), {@code timestamp} is the deletion time;
 *   <li><b>corrupted</b>: the latest record of this slot exists, with a valid header, but its body fails its checksum
 *       (or the record names an unknown codec), or a read or a compaction found the record damaged on disk. Only
 *       {@code index}, {@code offset} and {@code bodyLength} are reported; {@code codec} is null and {@code dictId},
 *       {@code rawLength} and {@code timestamp} are 0. Reading it throws
 *       {@link org.alex_melan.strata.format.StrataFormatException}; it is never "no chunk" and counts as present.
 *       A later write or delete of the slot replaces it.
 * </ul>
 *
 * @param index slot in the region, {@code localZ * 32 + localX}, 0..1023
 * @param tombstone whether the latest record deletes the chunk
 * @param codec the codec of the stored body; null for tombstones and corrupted entries
 * @param dictId the zstd dictionary id (0 for none)
 * @param rawLength length of the decoded payload in bytes
 * @param offset position of the record (its 32-byte header) from the start of the file
 * @param bodyLength length of the stored body in bytes
 * @param timestamp seconds since the epoch, as given to {@code write}/{@code delete}
 * @param corrupted whether the latest record is unreadable (see above)
 */
public record ChunkEntry(
        int index,
        boolean tombstone,
        @Nullable CodecId codec,
        int dictId,
        int rawLength,
        long offset,
        int bodyLength,
        int timestamp,
        boolean corrupted) {

    public ChunkEntry {
        if (index < 0 || index >= RecordCodec.CHUNKS) {
            throw new IllegalArgumentException("index must be in 0..1023: " + index);
        }
        if (tombstone && corrupted) {
            throw new IllegalArgumentException("an entry cannot be both a tombstone and corrupted");
        }
        if ((codec == null) != (tombstone || corrupted)) {
            throw new IllegalArgumentException("codec must be set exactly for readable chunks");
        }
        if (offset < 0 || bodyLength < 0 || rawLength < 0) {
            throw new IllegalArgumentException("negative offset or length");
        }
    }
}
