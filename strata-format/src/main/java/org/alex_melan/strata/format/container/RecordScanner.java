package org.alex_melan.strata.format.container;

import static org.alex_melan.strata.format.container.RecordCodec.RECORD_HEADER_BYTES;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import org.alex_melan.strata.format.StrataFormatException;
import org.alex_melan.strata.format.container.RecordCodec.RecordHeader;

/**
 * Scans the records of a region file from a given position by the rules stated in the class description of
 * {@link RegionContainer} ("Recovery on open"): rules (a), (b) and (c) of controller ruling R6 for damage among records
 * that are known to have been forced to disk (bit rot), and ruling R23 for damage among the others (crash damage:
 * skipped, so that the slots it touched keep their previous versions). Reads only; what to do with the records is the
 * {@link Visitor}'s business.
 */
final class RecordScanner {

    /** Receives the records the scan accepts, in file order. */
    interface Visitor {

        /** An intact record. */
        void intact(RecordHeader h, long offset);

        /**
         * A record outside the crash zone with a valid header and a body that fails its checksum, and which is not the
         * append that a crash interrupted (rule (c)).
         */
        void corrupt(RecordHeader h, long offset);

        /**
         * Damaged bytes in the crash zone, followed by an intact record: a record whose body fails its checksum (its
         * header is valid), or a run of bytes from an untrusted header up to the next intact record. They belong to
         * no slot from now on.
         */
        void skipped(long offset, long bytes);
    }

    /**
     * The outcome of a scan.
     *
     * @param end where the accepted records end: the start of the tail, or the end of the file
     * @param tail whether the bytes from {@code end} to the end of the file are a tail to cut off
     * @param intact intact records of any type
     */
    record Result(long end, boolean tail, long intact) {}

    private final Path file;
    private final FileChannel ch;
    private final long size;
    private final long crashFrom;
    private final long nonce;
    private final Visitor visitor;
    private final byte[] header = new byte[RECORD_HEADER_BYTES];
    private final byte[] buffer = new byte[RecordIo.BUFFER_BYTES];

    /**
     * Where the run of damaged records begins that is not judged yet (rule (c)): records with valid headers whose
     * bodies fail their checksums, back to back up to the current position; -1 if there is none. Only the position is
     * kept, not the records: a forged file could hold any number of them, and judging them reads their headers again.
     */
    private long pendingFrom = -1;
    /** The last record of that run. */
    private long pendingLast = -1;

    private RecordScanner(Path file, FileChannel ch, long size, long crashFrom, long nonce, Visitor visitor) {
        this.file = file;
        this.ch = ch;
        this.size = size;
        this.crashFrom = crashFrom;
        this.nonce = nonce;
        this.visitor = visitor;
    }

    /**
     * Scans {@code [start, size)}.
     *
     * @param crashFrom damage that starts at or after this offset is crash damage (ruling R23): records that were not
     *     forced to disk one by one, which a crash may have left with holes; damage before it is bit rot (rules (a)
     *     and (c) of R6), except that the last append of the file may always be torn. {@link Long#MAX_VALUE}: every
     *     record was forced
     * @param nonce the file's nonce: records are intact only with it
     * @param file for messages only
     * @throws StrataFormatException under rule (a) before {@code crashFrom}, when an untrusted header is followed by
     *     an intact record
     */
    static Result scan(Path file, FileChannel ch, long start, long size, long crashFrom, long nonce, Visitor visitor)
            throws IOException {
        return new RecordScanner(file, ch, size, crashFrom, nonce, visitor).scan(start);
    }

    private Result scan(long start) throws IOException {
        long intact = 0;
        long pos = start;
        while (pos < size) {
            RecordHeader h = RecordIo.readValidHeader(ch, pos, size, header, nonce);
            if (h == null) { // (a): untrusted header
                long next = RecordIo.findIntactRecord(ch, pos + 1, size, buffer, nonce);
                if (next < 0) {
                    return tail(pos, intact);
                }
                if (pos < crashFrom) {
                    throw refusal(pos, next);
                }
                settle(pos); // followed by the intact record at next
                visitor.skipped(pos, next - pos);
                pos = next;
                continue;
            }
            long next = pos + h.recordBytes();
            if (next > size) { // (b): torn append
                return tail(pos, intact);
            }
            if (RecordIo.bodyMatches(ch, pos, h, buffer, nonce)) {
                settle(pos);
                visitor.intact(h, pos);
                intact++;
            } else { // (c), judged later
                pendingFrom = pendingFrom < 0 ? pos : pendingFrom;
                pendingLast = pos;
            }
            pos = next;
        }
        return pendingFrom < 0 ? new Result(pos, false, intact) : tail(pos, intact);
    }

    /**
     * The scan ends at {@code pos}, where the bytes up to the end of the file (if any) are no record. The tail starts
     * at the first pending record of the crash zone. Outside it every append was forced before the next one, so at most
     * one can have been interrupted: what starts at {@code pos} or, at the end of the file, the last pending record.
     * The pending records before that one are corrupt.
     */
    private Result tail(long pos, long intact) throws IOException {
        long end = pos;
        if (pendingFrom >= 0) {
            long interrupted = pos < size ? pos : pendingLast;
            end = settleUpTo(interrupted);
            pendingFrom = -1;
        }
        return new Result(end, true, intact);
    }

    /** Reports the pending records outside the crash zone before {@code limit}; returns where the rest begins. */
    private long settleUpTo(long limit) throws IOException {
        long pos = pendingFrom;
        while (pos < limit && pos < crashFrom) {
            RecordHeader h = damagedAgain(pos);
            visitor.corrupt(h, pos);
            pos += h.recordBytes();
        }
        return pos;
    }

    /**
     * An intact record follows the pending ones, which end at {@code to}: they are corrupt in the middle (rule (c)) if
     * they lie outside the crash zone, skipped if in it.
     */
    private void settle(long to) throws IOException {
        if (pendingFrom < 0) {
            return;
        }
        long pos = settleUpTo(to);
        while (pos < to) {
            long bytes = damagedAgain(pos).recordBytes();
            visitor.skipped(pos, bytes);
            pos += bytes;
        }
        pendingFrom = -1;
    }

    /** The valid header of a pending record, read once more. */
    private RecordHeader damagedAgain(long pos) throws IOException {
        RecordHeader h = RecordIo.readValidHeader(ch, pos, size, header, nonce);
        if (h == null) {
            throw new IOException(file + ": the record header at offset " + pos + " changed while the file was read");
        }
        return h;
    }

    /** Rule (a): an intact record after an untrusted header means corruption in front of real data, not a tail. */
    private StrataFormatException refusal(long pos, long intact) {
        return refusal(file, "damaged record header at offset " + pos + " is followed by an intact record at offset "
                + intact + "; the records there");
    }

    /**
     * The error for a file whose damage may hide the loss of chunks, so that it must not open.
     *
     * @param damage what was found; the last words name the records that are gone
     */
    static StrataFormatException refusal(Path file, String damage) {
        return new StrataFormatException(file + ": " + damage + " had been forced to disk, so the damage is not from a"
                + " crash, and chunks may be missing: the file does not open (it was not modified). 'strata-cli"
                + " salvage' copies every intact record of such a file into a new one");
    }
}
