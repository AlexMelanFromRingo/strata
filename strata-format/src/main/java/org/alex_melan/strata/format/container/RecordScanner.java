package org.alex_melan.strata.format.container;

import static org.alex_melan.strata.format.container.RecordCodec.RECORD_HEADER_BYTES;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.alex_melan.strata.format.StrataFormatException;
import org.alex_melan.strata.format.container.RecordCodec.RecordHeader;

/**
 * Scans the records of a region file from a given position by the rules stated in the class description of
 * {@link RegionContainer} ("Recovery on open"): rules (a), (b) and (c) of controller ruling R6 for damage that lies
 * before the checkpoint the file header points to (bit rot), and ruling R23 for damage after it (crash damage:
 * skipped, so that the slots it touched keep their previous versions). Reads only; what to do with the records is the
 * {@link Visitor}'s business.
 */
final class RecordScanner {

    /** Receives the records the scan accepts, in file order. */
    interface Visitor {

        /** An intact record. */
        void intact(RecordHeader h, long offset);

        /**
         * A record before the crash zone with a valid header and a body that fails its checksum, followed by an intact
         * record (rule (c)).
         */
        void corrupt(RecordHeader h, long offset);

        /**
         * Damaged bytes in the crash zone, followed by an intact record: a record whose body fails its checksum (its
         * header is valid), or a run of bytes from an untrusted header up to the next intact record. They belong to
         * no slot from now on.
         */
        void skipped(long offset, long bytes);

        /** Whether an intact chunk or tombstone record is older than the version its slot has at this point. */
        boolean stale(RecordHeader h);

        /**
         * An intact record in the crash zone, found after the scan resynchronised, that is older than its slot's
         * version (ruling R33): it is not applied. It belongs to no slot from now on.
         */
        void skippedStale(RecordHeader h, long offset);
    }

    /**
     * The outcome of a scan.
     *
     * @param end where the accepted records end: the start of the tail, or the end of the file
     * @param tail whether the bytes from {@code end} to the end of the file are a tail to cut off
     * @param intact intact records of any type
     */
    record Result(long end, boolean tail, long intact) {}

    /** A record whose header is valid but whose body checksum fails, not yet judged (rule (c)). */
    private record Damaged(RecordHeader header, long offset) {}

    private RecordScanner() {}

    /**
     * Scans {@code [start, size)}.
     *
     * @param crashFrom damage that starts at or after this offset is crash damage (ruling R23): records written after
     *     the checkpoint the file header points to, which a crash may have left with holes; damage before it is bit
     *     rot (rules (a) and (c) of R6)
     * @param nonce the file's nonce: records are intact only with it
     * @param file for messages only
     * @throws StrataFormatException under rule (a) before {@code crashFrom}, when an untrusted header is followed by
     *     an intact record
     */
    static Result scan(Path file, FileChannel ch, long start, long size, long crashFrom, long nonce, Visitor visitor)
            throws IOException {
        byte[] header = new byte[RECORD_HEADER_BYTES];
        byte[] buffer = new byte[RecordIo.BUFFER_BYTES];
        List<Damaged> pending = new ArrayList<>();
        long intact = 0;
        boolean resynced = false;
        long pos = start;
        while (pos < size) {
            RecordHeader h = RecordIo.readValidHeader(ch, pos, size, header, nonce);
            if (h == null) { // (a): untrusted header
                if (pos < crashFrom) {
                    refuseIfIntactRecordFollows(file, ch, pos, size, buffer, nonce);
                    return tail(pending, pos, intact);
                }
                long next = RecordIo.findIntactRecord(ch, pos + 1, size, buffer, nonce);
                if (next < 0) {
                    return tail(pending, pos, intact);
                }
                settle(pending, crashFrom, visitor); // followed by the intact record at next
                visitor.skipped(pos, next - pos);
                resynced = true;
                pos = next;
                continue;
            }
            long next = pos + h.recordBytes();
            if (next > size) { // (b): torn append
                return tail(pending, pos, intact);
            }
            if (RecordIo.bodyMatches(ch, pos, h, buffer, nonce)) {
                settle(pending, crashFrom, visitor);
                if (resynced && h.type() != RecordCodec.RecordType.CHECKPOINT && visitor.stale(h)) {
                    // R33: after a resync only the timestamp can tell an old image of this file from a real record
                    visitor.skippedStale(h, pos);
                } else {
                    visitor.intact(h, pos);
                }
                intact++;
            } else {
                pending.add(new Damaged(h, pos)); // (c), judged later
            }
            pos = next;
        }
        return pending.isEmpty() ? new Result(pos, false, intact) : tail(pending, pos, intact);
    }

    /**
     * Pending damaged records that turn out to be followed by an intact record: corrupt in the middle (rule (c)) if
     * they lie before the crash zone, skipped if in it.
     */
    private static void settle(List<Damaged> pending, long crashFrom, Visitor visitor) {
        for (Damaged d : pending) {
            if (d.offset() < crashFrom) {
                visitor.corrupt(d.header(), d.offset());
            } else {
                visitor.skipped(d.offset(), d.header().recordBytes());
            }
        }
        pending.clear();
    }

    /** The tail starts at the first pending damaged record, or else at {@code pos}. */
    private static Result tail(List<Damaged> pending, long pos, long intact) {
        return new Result(pending.isEmpty() ? pos : pending.getFirst().offset(), true, intact);
    }

    /** Rule (a): an intact record after an untrusted header means corruption in front of real data, not a tail. */
    private static void refuseIfIntactRecordFollows(Path file, FileChannel ch, long pos, long size, byte[] buffer,
            long nonce) throws IOException {
        long intact = RecordIo.findIntactRecord(ch, pos + 1, size, buffer, nonce);
        if (intact >= 0) {
            throw new StrataFormatException(file + ": damaged record header at offset " + pos
                    + " is followed by an intact record at offset " + intact
                    + "; the damage lies before the checkpoint the file header points to, so it is not from a crash;"
                    + " refusing to discard the records after it (the file was not modified)");
        }
    }
}
