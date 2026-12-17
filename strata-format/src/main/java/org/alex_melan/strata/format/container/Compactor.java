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
import org.alex_melan.strata.format.container.RegionContainer.ChannelFactory;

/**
 * Writes the compacted copy of a region file for {@link RegionContainer#compact}: the given records, each checked
 * against the index on the way, then a checkpoint of them and a header pointing to it, all forced to disk. It reads
 * the region file and writes only the copy; replacing the region file with it is the caller's step.
 */
final class Compactor {

    /** A record to copy: the latest record of slot {@code index}, as the index describes it. */
    record Source(int index, ChunkEntry entry, int bodyCrc) {}

    /** The finished copy: its checkpoint's table (decoded as opening the copy would decode it), position and size. */
    record Copy(CheckpointCodec.Table table, long checkpointOffset, long checkpointBytes) {}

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

    private Compactor() {}

    /**
     * Writes {@code sources}, in the given order, to a new file {@code tmp} (deleting a leftover one first), with a
     * checkpoint after them; forces and closes it. On any failure the copy is deleted.
     *
     * @throws DamagedRecord if a source record fails its checks
     */
    static Copy write(ChannelFactory channels, Path tmp, FileChannel src, int regionX, int regionZ,
            List<Source> sources) throws IOException {
        Files.deleteIfExists(tmp);
        FileChannel out = null;
        try {
            out = channels.open(tmp, CREATE_NEW, READ, WRITE);
            writeFully(out, RecordCodec.encodeFileHeader(regionX, regionZ, 0), 0);
            ChunkEntry[] entries = new ChunkEntry[CHUNKS];
            int[] bodyCrcs = new int[CHUNKS];
            byte[] buffer = new byte[RecordIo.BUFFER_BYTES];
            long pos = FILE_HEADER_BYTES;
            for (Source s : sources) {
                copyRecord(src, out, s, pos, buffer);
                ChunkEntry e = s.entry();
                entries[s.index()] = new ChunkEntry(s.index(), e.tombstone(), e.codec(), e.dictId(), e.rawLength(),
                        pos, e.bodyLength(), e.timestamp(), false);
                bodyCrcs[s.index()] = s.bodyCrc();
                pos += RECORD_HEADER_BYTES + e.bodyLength();
            }
            byte[] body = CheckpointCodec.encode(entries, bodyCrcs, 0);
            byte[] header = CheckpointCodec.recordHeader(body);
            writeFully(out, header, pos);
            writeFully(out, body, pos + RECORD_HEADER_BYTES);
            writeFully(out, RecordCodec.encodeFileHeader(regionX, regionZ, pos), 0);
            CheckpointCodec.Table table = CheckpointCodec.decode(
                    Objects.requireNonNull(RecordCodec.decodeRecordHeader(header), "own header is valid"), body, pos);
            out.force(true);
            out.close();
            return new Copy(table, pos, header.length + body.length);
        } catch (Throwable t) {
            RecordIo.closeQuietly(out, t);
            RecordIo.deleteQuietly(tmp, t);
            throw t;
        }
    }

    /** Copies one record from {@code src} to {@code dst} in {@code out}, checking it against the index on the way. */
    private static void copyRecord(FileChannel src, FileChannel out, Source s, long dst, byte[] buffer)
            throws IOException {
        ChunkEntry e = s.entry();
        byte[] header = new byte[RECORD_HEADER_BYTES];
        CRC32C crc = new CRC32C();
        try {
            readFully(src, header, e.offset());
            String damage = RecordIo.headerMismatch(s.index(), e, s.bodyCrc(), header);
            if (damage != null) {
                throw new DamagedRecord(s.index(), damage);
            }
            writeFully(out, header, dst);
            long from = e.offset() + RECORD_HEADER_BYTES;
            long to = dst + RECORD_HEADER_BYTES;
            long remaining = e.bodyLength();
            while (remaining > 0) {
                int n = (int) Math.min(buffer.length, remaining);
                readFully(src, ByteBuffer.wrap(buffer, 0, n), from);
                crc.update(buffer, 0, n);
                writeFully(out, ByteBuffer.wrap(buffer, 0, n), to);
                from += n;
                to += n;
                remaining -= n;
            }
        } catch (EOFException x) {
            throw new DamagedRecord(s.index(), "the record extends past the end of the file");
        }
        if ((int) crc.getValue() != s.bodyCrc()) {
            throw new DamagedRecord(s.index(), "body checksum mismatch");
        }
    }
}
