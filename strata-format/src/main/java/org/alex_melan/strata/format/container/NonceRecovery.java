package org.alex_melan.strata.format.container;

import static org.alex_melan.strata.format.container.RecordCodec.FILE_HEADER_BYTES;
import static org.alex_melan.strata.format.container.RecordCodec.RECORD_HEADER_BYTES;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.CRC32C;
import org.alex_melan.strata.format.container.RecordCodec.RecordHeader;

/**
 * Finds the nonce of a region file whose header is damaged, from the records themselves (the tail of ruling R33).
 *
 * <p>Every record checksum is {@code crc32c(nonce || bytes)}. CRC32C is linear, so the nonce enters it only through the
 * 32-bit checksum of its own 8 bytes, {@code S = crc32c(nonce)}:
 * {@code crc32c(nonce || x) = shift(S, length of x) ^ crc32c(x)}, where {@code shift} is a bijection. One record header
 * therefore determines {@code S} completely, and any nonce with that checksum gives every record of the file the same
 * checksums as the lost one: the 64 bits themselves cannot be found (all records together say nothing more than
 * {@code S}) and are not needed. Since <em>any</em> 32 bytes yield some {@code S}, a solution counts only if a second
 * checksum confirms it: the record's own body must match {@code bodyCrc}, which is independent of the header's (for an
 * empty body, {@code bodyCrc} is {@code S} itself).
 *
 * <p>A file may hold intact record images that are not its own: stale disk blocks in a hole that a crash left, or bytes
 * that a player put into a chunk. Each of them confirms the nonce of the file it came from. They are told apart by
 * where they are: images inside an intact record are never looked at, the record at offset 64 is always the file's own
 * (its block was written together with the header when the file was created), and without that one only records that
 * make up most of the file, with no others beside them, are trusted.
 */
final class NonceRecovery {

    /** The CRC32C polynomial, reflected. */
    private static final int POLYNOMIAL = 0x82F63B78;
    private static final int HEADER_CRC_OFFSET = 24;

    /**
     * Records that confirm the same nonce.
     *
     * @param nonce a nonce with which they are all intact
     * @param first offset of the first of them
     * @param records how many there are
     * @param bytes how many bytes they take together
     */
    record Candidate(long nonce, long first, long records, long bytes) {}

    private NonceRecovery() {}

    /** {@code crc32c(nonce)} of the file a record header comes from, if the 32 bytes are a record header at all. */
    static int checksumOfNonce(byte[] recordHeader) {
        CRC32C crc = new CRC32C();
        crc.update(recordHeader, 0, HEADER_CRC_OFFSET);
        int stored = ByteBuffer.wrap(recordHeader).getInt(HEADER_CRC_OFFSET);
        return unshift(stored ^ (int) crc.getValue(), HEADER_CRC_OFFSET);
    }

    /** A nonce, never 0, whose 8 bytes have this CRC32C. */
    static long nonceFor(int checksum) {
        for (int high = 0; ; high++) {
            byte[] bytes = ByteBuffer.allocate(Long.BYTES).putInt(high).array();
            CRC32C crc = new CRC32C();
            crc.update(bytes, 0, Integer.BYTES);
            // The register takes in four bytes at once by an XOR (first byte lowest) and 32 steps: undo both.
            int low = unshift(~checksum, Integer.BYTES) ^ ~(int) crc.getValue();
            long nonce = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).putInt(Integer.BYTES, low)
                    .order(ByteOrder.BIG_ENDIAN).getLong(0);
            if (nonce != 0) {
                return nonce;
            }
        }
    }

    /** The CRC register before {@code bytes} zero bytes were fed to it, given the register after them. */
    private static int unshift(int register, int bytes) {
        int r = register;
        for (int i = 0; i < bytes * 8; i++) {
            // One step forward is (r >>> 1) ^ (POLYNOMIAL if the lowest bit was set); the polynomial has the top bit.
            r = r < 0 ? (r ^ POLYNOMIAL) << 1 | 1 : r << 1;
        }
        return r;
    }

    /**
     * Every nonce that some record of the file confirms, in the order of their first records. Reads the whole file;
     * records inside an intact record are not looked at.
     */
    static List<Candidate> candidates(FileChannel ch, long size) throws IOException {
        Map<Integer, Candidate> found = new LinkedHashMap<>();
        byte[] header = new byte[RECORD_HEADER_BYTES];
        byte[] buffer = new byte[RecordIo.BUFFER_BYTES];
        long pos = FILE_HEADER_BYTES;
        while ((pos = RecordIo.findRecordMagic(ch, pos, size)) >= 0) {
            RecordIo.readFully(ch, header, pos);
            int checksum = checksumOfNonce(header);
            long nonce = nonceFor(checksum);
            RecordHeader h = RecordCodec.decodeRecordHeader(header, nonce); // its fields are plausible
            if (h == null || h.recordBytes() > size - pos || !RecordIo.bodyMatches(ch, pos, h, buffer, nonce)) {
                pos++;
                continue;
            }
            Candidate one = new Candidate(nonce, pos, 1, h.recordBytes());
            found.merge(checksum, one, (a, b) ->
                    new Candidate(a.nonce(), a.first(), a.records() + 1, a.bytes() + b.bytes()));
            pos += h.recordBytes();
        }
        return new ArrayList<>(found.values());
    }

    /**
     * The nonce of the file, or 0 if its records do not tell for sure: the one that the record right after the file
     * header confirms; without that record, the only one confirmed at all, if its records are more than half of the
     * file.
     */
    static long nonceOf(List<Candidate> candidates, long size) {
        long most = (size - FILE_HEADER_BYTES) / 2;
        for (Candidate c : candidates) {
            if (c.first() == FILE_HEADER_BYTES || candidates.size() == 1 && c.bytes() > most) {
                return c.nonce();
            }
        }
        return 0;
    }
}
