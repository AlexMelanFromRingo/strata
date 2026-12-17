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
 * Scans the records of a region file from a given position by the rules of controller ruling R6, stated in the class
 * description of {@link RegionContainer} ("Recovery on open"): rules (a), (b) and (c), and where the tail starts.
 * Reads only; what to do with the records is the {@link Visitor}'s business.
 */
final class RecordScanner {

    /** Receives the records the scan accepts, in file order. */
    interface Visitor {

        /** An intact record. */
        void intact(RecordHeader h, long offset);

        /** A record with a valid header and a body that fails its checksum, followed by an intact record (rule (c)). */
        void corrupt(RecordHeader h, long offset);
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
     * @param file for messages only
     * @throws StrataFormatException under rule (a), when an untrusted header is followed by an intact record
     */
    static Result scan(Path file, FileChannel ch, long start, long size, Visitor visitor) throws IOException {
        byte[] header = new byte[RECORD_HEADER_BYTES];
        byte[] buffer = new byte[RecordIo.BUFFER_BYTES];
        List<Damaged> pending = new ArrayList<>();
        long intact = 0;
        long pos = start;
        while (pos < size) {
            RecordHeader h = RecordIo.readValidHeader(ch, pos, size, header);
            if (h == null) { // (a): untrusted header
                refuseIfIntactRecordFollows(file, ch, pos, size, buffer);
                return tail(pending, pos, intact);
            }
            long next = pos + h.recordBytes();
            if (next > size) { // (b): torn append
                return tail(pending, pos, intact);
            }
            if (RecordIo.bodyMatches(ch, pos, h, buffer)) {
                for (Damaged d : pending) { // (c), followed by an intact record
                    visitor.corrupt(d.header(), d.offset());
                }
                pending.clear();
                visitor.intact(h, pos);
                intact++;
            } else {
                pending.add(new Damaged(h, pos)); // (c), judged later
            }
            pos = next;
        }
        return pending.isEmpty() ? new Result(pos, false, intact) : tail(pending, pos, intact);
    }

    /** The tail starts at the first pending damaged record, or else at {@code pos}. */
    private static Result tail(List<Damaged> pending, long pos, long intact) {
        return new Result(pending.isEmpty() ? pos : pending.getFirst().offset(), true, intact);
    }

    /** Rule (a): an intact record after an untrusted header means corruption in front of real data, not a tail. */
    private static void refuseIfIntactRecordFollows(Path file, FileChannel ch, long pos, long size, byte[] buffer)
            throws IOException {
        long intact = RecordIo.findIntactRecord(ch, pos + 1, size, buffer);
        if (intact >= 0) {
            throw new StrataFormatException(file + ": damaged record header at offset " + pos
                    + " is followed by an intact record at offset " + intact
                    + "; refusing to discard the records after it (the file was not modified)");
        }
    }
}
