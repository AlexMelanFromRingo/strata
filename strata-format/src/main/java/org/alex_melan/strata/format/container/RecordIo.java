package org.alex_melan.strata.format.container;

import static java.nio.file.StandardOpenOption.READ;
import static org.alex_melan.strata.format.container.RecordCodec.RECORD_HEADER_BYTES;

import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.CRC32C;
import org.alex_melan.strata.format.codec.CodecId;
import org.alex_melan.strata.format.container.RecordCodec.RecordHeader;
import org.alex_melan.strata.format.container.RecordCodec.RecordType;
import org.jspecify.annotations.Nullable;

/**
 * File I/O helpers for {@link RegionContainer} and its helpers: positional whole-buffer reads and writes, checks of
 * records on disk, directory sync.
 */
final class RecordIo {

    static final int BUFFER_BYTES = 64 * 1024;
    private static final int SEARCH_BYTES = 8 * 1024;

    private RecordIo() {}

    static void readFully(FileChannel ch, byte[] dst, long position) throws IOException {
        readFully(ch, ByteBuffer.wrap(dst), position);
    }

    static void readFully(FileChannel ch, ByteBuffer dst, long position) throws IOException {
        long pos = position;
        while (dst.hasRemaining()) {
            int n = ch.read(dst, pos);
            if (n < 0) {
                throw new EOFException("unexpected end of file at offset " + pos);
            }
            pos += n;
        }
    }

    static void writeFully(FileChannel ch, byte[] src, long position) throws IOException {
        writeFully(ch, ByteBuffer.wrap(src), position);
    }

    static void writeFully(FileChannel ch, ByteBuffer src, long position) throws IOException {
        long pos = position;
        while (src.hasRemaining()) {
            pos += ch.write(src, pos);
        }
    }

    /**
     * The header at {@code pos} if all of it is in the file and it is valid in the file with this nonce, else null.
     * Fills {@code dst}.
     */
    static @Nullable RecordHeader readValidHeader(FileChannel ch, long pos, long size, byte[] dst, long nonce)
            throws IOException {
        if (size - pos < RECORD_HEADER_BYTES) {
            return null;
        }
        readFully(ch, dst, pos);
        return RecordCodec.decodeRecordHeader(dst, nonce);
    }

    /** Streams the body of the record at {@code pos}, which must lie in the file, through {@code bodyCrc}. */
    static boolean bodyMatches(FileChannel ch, long pos, RecordHeader h, byte[] buffer, long nonce)
            throws IOException {
        CRC32C crc = RecordCodec.crcFor(nonce);
        long bodyPos = pos + RECORD_HEADER_BYTES;
        long remaining = h.bodyLength();
        while (remaining > 0) {
            int n = (int) Math.min(buffer.length, remaining);
            readFully(ch, ByteBuffer.wrap(buffer, 0, n), bodyPos);
            crc.update(buffer, 0, n);
            bodyPos += n;
            remaining -= n;
        }
        return (int) crc.getValue() == h.bodyCrc();
    }

    /**
     * Why {@code header}, read where the index places the latest record of slot {@code index}, is not that record
     * (described by {@code e} and the {@code bodyCrc} its header carries), or null if it is. Not for corrupted entries.
     */
    static @Nullable String headerMismatch(int index, ChunkEntry e, int bodyCrc, byte[] header, long nonce) {
        RecordHeader h = RecordCodec.decodeRecordHeader(header, nonce);
        if (h == null) {
            return "header checksum mismatch";
        }
        boolean same = h.index() == index
                && h.bodyLength() == e.bodyLength()
                && h.bodyCrc() == bodyCrc
                && h.timestamp() == e.timestamp();
        if (e.tombstone()) {
            same &= h.type() == RecordType.TOMBSTONE;
        } else {
            CodecId codec = e.codec();
            same &= h.type() == RecordType.CHUNK
                    && codec != null
                    && h.codec() == codec.id()
                    && h.dictId() == e.dictId()
                    && h.rawLength() == e.rawLength();
        }
        return same ? null : "the record on disk is not the one the region's index points to";
    }

    /**
     * Offset of the first record starting at or after {@code from} that is intact in the file with this nonce, or -1.
     * Slow; only for damage. A record image of another file never counts: its checksums are seeded with another nonce.
     */
    static long findIntactRecord(FileChannel ch, long from, long size, byte[] buffer, long nonce)
            throws IOException {
        byte[] header = new byte[RECORD_HEADER_BYTES];
        long pos = from;
        while ((pos = findRecordMagic(ch, pos, size)) >= 0) {
            RecordHeader h = readValidHeader(ch, pos, size, header, nonce);
            if (h != null && h.recordBytes() <= size - pos && bodyMatches(ch, pos, h, buffer, nonce)) {
                return pos;
            }
            pos++;
        }
        return -1;
    }

    /**
     * Offset of the first record magic number at or after {@code from} that leaves room for a record header, or -1.
     * What follows it need not be a record.
     */
    static long findRecordMagic(FileChannel ch, long from, long size) throws IOException {
        byte[] window = new byte[SEARCH_BYTES];
        byte m0 = (byte) (RecordCodec.RECORD_MAGIC >>> 24);
        long base = from;
        int length = RECORD_HEADER_BYTES; // most searches start at a record: look there before reading any further
        while (size - base >= RECORD_HEADER_BYTES) {
            int n = (int) Math.min(length, size - base);
            readFully(ch, ByteBuffer.wrap(window, 0, n), base);
            for (int i = 0; i + 4 <= n; i++) {
                if (window[i] == m0 && ByteBuffer.wrap(window, i, 4).getInt() == RecordCodec.RECORD_MAGIC) {
                    return size - base - i >= RECORD_HEADER_BYTES ? base + i : -1;
                }
            }
            length = window.length;
            base += n - 3; // a magic number may straddle two windows
        }
        return -1;
    }

    /**
     * Makes a change to the directory holding {@code file} (a new file, a rename, a deletion) durable. Best effort:
     * some platforms (Windows) cannot open a directory as a channel, and a failure here must not fail the caller.
     */
    static void syncDirectory(Path file) {
        Path dir = file.toAbsolutePath().getParent();
        if (dir == null) {
            return;
        }
        try (FileChannel d = FileChannel.open(dir, READ)) {
            d.force(true);
        } catch (IOException | UnsupportedOperationException e) {
            // Not supported here; the file data itself is already forced.
        }
    }

    /** Closes {@code ch}, recording a failure on {@code primary} instead of throwing it. */
    static void closeQuietly(@Nullable FileChannel ch, Throwable primary) {
        if (ch == null) {
            return;
        }
        try {
            ch.close();
        } catch (IOException e) {
            primary.addSuppressed(e);
        }
    }

    /** Deletes {@code file} if it exists, recording a failure on {@code primary} instead of throwing it. */
    static void deleteQuietly(Path file, Throwable primary) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            primary.addSuppressed(e);
        }
    }
}
