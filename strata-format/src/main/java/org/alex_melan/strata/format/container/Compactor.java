package org.alex_melan.strata.format.container;

import static java.nio.file.StandardOpenOption.CREATE_NEW;
import static java.nio.file.StandardOpenOption.READ;
import static java.nio.file.StandardOpenOption.WRITE;
import static org.alex_melan.strata.format.container.RecordCodec.CHUNKS;
import static org.alex_melan.strata.format.container.RecordCodec.FILE_HEADER_BYTES;
import static org.alex_melan.strata.format.container.RecordCodec.RECORD_HEADER_BYTES;
import static org.alex_melan.strata.format.container.RecordIo.readFully;
import static org.alex_melan.strata.format.container.RecordIo.writeFully;

import java.io.EOFException;
import java.io.IOException;
import java.io.Serial;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.zip.CRC32C;
import org.alex_melan.strata.format.container.RecordCodec.RecordType;
import org.alex_melan.strata.format.container.RegionContainer.ChannelFactory;

/**
 * Writes the compacted copy of a region file for {@link RegionContainer#compact}: the given records, each checked
 * against the index on the way, then a checkpoint of them and a header pointing to it, all forced to disk. It reads
 * the region file and writes only the copy; replacing the region file with it is the caller's step.
 *
 * <p>The copy is a new file with a new nonce (ruling R33): every record's checksums are verified with the old nonce
 * and computed anew with the new one while it is copied, so no block of the old file can ever pass for a record of
 * the new one (after a crash, the disk may show freed blocks of the old file inside the new one).
 */
final class Compactor {

    /** A record to copy: the latest record of slot {@code index}, as the index describes it (old nonce). */
    record Source(int index, ChunkEntry entry, int bodyCrc) {}

    /**
     * The finished copy: its checkpoint's table (decoded as opening the copy would decode it), position and size, and
     * the copy's nonce.
     */
    record Copy(CheckpointCodec.Table table, long checkpointOffset, long checkpointBytes, long nonce) {}

    /** A record to copy is damaged, or is not the record the index describes. The copy has been deleted. */
    static final class DamagedRecord extends IOException {

        @Serial
        private static final long serialVersionUID = 1L;

        private final int index;
        private final String damage;

        DamagedRecord(int index, String damage) {
            super("record of slot " + index + ": " + damage);
            this.index = index;
            this.damage = damage;
        }

        int index() {
            return index;
        }

        String damage() {
            return damage;
        }
    }

    private static final byte[] NO_BODY = new byte[0];

    private Compactor() {}

    /**
     * Writes {@code sources}, in the given order, to a new file {@code tmp} (deleting a leftover one first), with a
     * checkpoint after them; forces and closes it. On any failure the copy is deleted.
     *
     * @param appendsForced the header flag of the copy: whether the session that goes on writing to it forces every
     *     append
     * @throws DamagedRecord if a source record fails its checks
     */
    static Copy write(ChannelFactory channels, Path tmp, FileChannel src, long srcNonce, int regionX, int regionZ,
            boolean appendsForced, List<Source> sources) throws IOException {
        Files.deleteIfExists(tmp);
        FileChannel out = null;
        long nonce = newNonce(srcNonce);
        try {
            out = channels.open(tmp, CREATE_NEW, READ, WRITE);
            ChunkEntry[] entries = new ChunkEntry[CHUNKS];
            int[] bodyCrcs = new int[CHUNKS];
            byte[] buffer = new byte[RecordIo.BUFFER_BYTES];
            long pos = FILE_HEADER_BYTES;
            for (Source s : sources) {
                ChunkEntry e = s.entry();
                if (e.tombstone()) {
                    // The index knows all that a tombstone says: a fresh one does not depend on the old one's bytes.
                    byte[] tombstone = RecordCodec.encodeRecordHeader(nonce, RecordType.TOMBSTONE, 0, s.index(), 0,
                            e.timestamp(), 0, NO_BODY);
                    writeFully(out, tombstone, pos);
                    bodyCrcs[s.index()] = RecordCodec.bodyCrc(nonce, NO_BODY, 0, 0);
                    entries[s.index()] = new ChunkEntry(s.index(), true, null, 0, 0, pos, 0, e.timestamp(), false);
                    pos += RECORD_HEADER_BYTES;
                    continue;
                }
                bodyCrcs[s.index()] = copyRecord(src, srcNonce, out, nonce, s, pos, buffer);
                entries[s.index()] = new ChunkEntry(s.index(), false, e.codec(), e.dictId(), e.rawLength(), pos,
                        e.bodyLength(), e.timestamp(), false);
                pos += RECORD_HEADER_BYTES + e.bodyLength();
            }
            byte[] body = CheckpointCodec.encode(entries, bodyCrcs, 0);
            byte[] header = CheckpointCodec.recordHeader(body, nonce);
            writeFully(out, header, pos);
            writeFully(out, body, pos + RECORD_HEADER_BYTES);
            // Written once, last: until the rename nobody but this method ever looks at the copy.
            writeFully(out, RecordCodec.encodeFileHeader(regionX, regionZ, pos, nonce, appendsForced), 0);
            CheckpointCodec.Table table = CheckpointCodec.decode(Objects.requireNonNull(
                    RecordCodec.decodeRecordHeader(header, nonce), "own header is valid"), body, pos);
            out.force(true);
            out.close();
            return new Copy(table, pos, header.length + body.length, nonce);
        } catch (Throwable t) {
            RecordIo.closeQuietly(out, t);
            RecordIo.deleteQuietly(tmp, t);
            throw t;
        }
    }

    /** A nonce for the copy that tells its records from the old file's: their checksums see only the nonce's own. */
    private static long newNonce(long old) {
        long nonce;
        do {
            nonce = RecordCodec.newNonce();
        } while (RecordCodec.bodyCrc(nonce, NO_BODY, 0, 0) == RecordCodec.bodyCrc(old, NO_BODY, 0, 0));
        return nonce;
    }

    /**
     * Copies one record from {@code src} (nonce {@code srcNonce}) to {@code dst} in {@code out} (nonce {@code nonce}),
     * checking it against the index on the way: its checksums are verified with the old nonce and computed with the
     * new one; the header is written after the body.
     *
     * @return the record's body checksum in the copy
     */
    private static int copyRecord(FileChannel src, long srcNonce, FileChannel out, long nonce, Source s, long dst,
            byte[] buffer) throws IOException {
        ChunkEntry e = s.entry();
        byte[] header = new byte[RECORD_HEADER_BYTES];
        CRC32C oldCrc = RecordCodec.crcFor(srcNonce);
        CRC32C newCrc = RecordCodec.crcFor(nonce);
        RecordCodec.RecordHeader h;
        try {
            readFully(src, header, e.offset());
            String damage = RecordIo.headerMismatch(s.index(), e, s.bodyCrc(), header, srcNonce);
            if (damage != null) {
                throw new DamagedRecord(s.index(), damage);
            }
            h = Objects.requireNonNull(RecordCodec.decodeRecordHeader(header, srcNonce), "checked above");
            long from = e.offset() + RECORD_HEADER_BYTES;
            long to = dst + RECORD_HEADER_BYTES;
            long remaining = e.bodyLength();
            while (remaining > 0) {
                int n = (int) Math.min(buffer.length, remaining);
                readFully(src, ByteBuffer.wrap(buffer, 0, n), from);
                oldCrc.update(buffer, 0, n);
                newCrc.update(buffer, 0, n);
                writeFully(out, ByteBuffer.wrap(buffer, 0, n), to);
                from += n;
                to += n;
                remaining -= n;
            }
        } catch (EOFException x) {
            throw new DamagedRecord(s.index(), "the record extends past the end of the file");
        }
        if ((int) oldCrc.getValue() != s.bodyCrc()) {
            throw new DamagedRecord(s.index(), "body checksum mismatch");
        }
        int bodyCrc = (int) newCrc.getValue();
        writeFully(out, RecordCodec.encodeRecordHeader(nonce, h.type(), h.codec(), h.index(), h.dictId(),
                h.timestamp(), h.rawLength(), h.bodyLength(), bodyCrc), dst);
        return bodyCrc;
    }
}
