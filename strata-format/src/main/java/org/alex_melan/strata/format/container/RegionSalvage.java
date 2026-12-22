package org.alex_melan.strata.format.container;

import static java.nio.file.StandardOpenOption.READ;
import static org.alex_melan.strata.format.container.RecordCodec.CHUNKS;
import static org.alex_melan.strata.format.container.RecordCodec.FILE_HEADER_BYTES;
import static org.alex_melan.strata.format.container.RecordCodec.RECORD_HEADER_BYTES;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.alex_melan.strata.format.StrataFormatException;
import org.alex_melan.strata.format.codec.CodecId;
import org.alex_melan.strata.format.codec.EncodedChunk;
import org.alex_melan.strata.format.container.RecordCodec.FileHeader;
import org.alex_melan.strata.format.container.RecordCodec.RecordHeader;
import org.alex_melan.strata.format.container.RecordCodec.RecordType;
import org.alex_melan.strata.format.container.RegionContainer.ChannelFactory;
import org.jspecify.annotations.Nullable;

/**
 * Rescues what is intact in a damaged region file, for {@code strata-cli salvage} (controller ruling R23): above all in
 * one that {@link RegionContainer#open} refuses, because skipping damage among records that were on disk might hide the
 * loss of a chunk. Here nothing is hidden: {@link #examine} only reads and says for every slot what became of it, and
 * {@link #writeTo} copies the newest intact version of each into a new file.
 *
 * <h2>How the newest version of a slot is known</h2>
 *
 * <p>The whole file is walked from the first record. Records follow each other in the order they were written, so the
 * last one of a slot is its newest version, whether or not it is intact: a valid record header names the slot even if
 * the body is damaged. An intact checkpoint record names the newest record of every slot up to that point, so a record
 * whose own header is damaged is still known by the next checkpoint, and is even usable if its body matches the
 * checksum in that table. What remains unknown is damage after the last intact checkpoint where no record header is
 * valid: {@link #unidentified}. It may have held a newer version of any chunk.
 *
 * <p>A file whose own header is damaged may have lost its nonce. It is then worked out from the records
 * ({@link NonceRecovery}); where {@link RegionContainer} accepts only an unambiguous answer, the nonce with which most
 * bytes are intact is taken here, and {@link #notes} says so.
 */
public final class RegionSalvage {

    /** What became of the newest version of a slot. */
    public enum Outcome {
        /** It is intact. (A slot whose newest record says that the chunk was deleted is intact, too.) */
        INTACT,
        /** It is damaged; an older version is intact. */
        ROLLED_BACK,
        /** It is damaged, and so is every older one; or the older one only says that there was no chunk. */
        LOST
    }

    /**
     * One slot that the file holds a version of.
     *
     * @param index {@code localZ * 32 + localX}
     * @param kept the version that {@link #writeTo} copies; null if there is none
     * @param damage what is wrong with the newest version; null if it is intact
     */
    public record Slot(int index, Outcome outcome, @Nullable ChunkEntry kept, @Nullable String damage) {}

    /** Damaged bytes of which nothing tells what they were. */
    public record Unidentified(long offset, long bytes) {}

    /** An intact version: its description and its body checksum. */
    private record Version(ChunkEntry entry, int bodyCrc) {}

    /** The file is only read, and read again; it is written once. */
    private static final ContainerOptions OPTIONS = new ContainerOptions(false, 1024, 1, Long.MAX_VALUE);

    private final Path file;
    private final int regionX;
    private final int regionZ;
    private final ChannelFactory channels;
    private long nonce;
    /** The checkpoint that the file header points to; 0 if there is none, or the header is damaged. */
    private long pointer;
    private @Nullable String cutShort;
    private final List<String> notes = new ArrayList<>();
    private final List<Unidentified> unidentified = new ArrayList<>();
    /** The newest intact version of each slot that the walk has met so far. */
    private final @Nullable Version[] intact = new Version[CHUNKS];
    /** What is wrong with the newest version of each slot; null if it is {@link #intact}, or there is none. */
    private final @Nullable String[] damage = new String[CHUNKS];

    private RegionSalvage(Path file, int regionX, int regionZ, ChannelFactory channels) {
        this.file = file;
        this.regionX = regionX;
        this.regionZ = regionZ;
        this.channels = channels;
    }

    /**
     * Reads the whole region file and finds out what is left of it. Changes nothing.
     *
     * @throws StrataFormatException if there is nothing to salvage (no intact record), or the file is not damaged but
     *     of another kind: written for other region coordinates, or by a version of Strata that this one cannot read
     * @throws IOException on an I/O failure
     */
    public static RegionSalvage examine(Path file, int regionX, int regionZ) throws IOException {
        return examine(file, regionX, regionZ, FileChannel::open);
    }

    static RegionSalvage examine(Path file, int regionX, int regionZ, ChannelFactory channels) throws IOException {
        RegionSalvage salvage = new RegionSalvage(file, regionX, regionZ, channels);
        try (FileChannel ch = channels.open(file, READ)) {
            salvage.nonce = salvage.findNonce(ch, ch.size());
            salvage.walk(ch, ch.size());
        }
        return salvage;
    }

    /** Every slot that the file holds a version of, ascending. */
    public List<Slot> slots() {
        List<Slot> slots = new ArrayList<>();
        for (int i = 0; i < CHUNKS; i++) {
            Version version = intact[i];
            ChunkEntry kept = version == null ? null : version.entry();
            String damaged = damage[i];
            if (kept == null && damaged == null) {
                continue;
            }
            Outcome outcome = damaged == null ? Outcome.INTACT
                    : kept == null || kept.tombstone() ? Outcome.LOST : Outcome.ROLLED_BACK;
            slots.add(new Slot(i, outcome, kept, damaged));
        }
        return slots;
    }

    /**
     * Damage after the last intact checkpoint that no record header identifies: a newer version of any chunk may have
     * been there. An incomplete write at the end of the file, as a crash leaves it, looks like this, too.
     */
    public List<Unidentified> unidentified() {
        return List.copyOf(unidentified);
    }

    /**
     * That the file ended before the checkpoint its header points to, if it did, for the report: chunks may be missing
     * of which nothing is left that could name them, neither in {@link #slots} nor in {@link #unidentified}. Says where
     * the file ends and where that checkpoint was.
     */
    public Optional<String> cutShort() {
        return Optional.ofNullable(cutShort);
    }

    /** What else is worth knowing about the file: a damaged header or checkpoint, records that are not its own. */
    public List<String> notes() {
        return List.copyOf(notes);
    }

    /** Whether the newest version of every slot is intact, as far as the file tells. */
    public boolean complete() {
        return cutShort == null && unidentified.isEmpty() && Arrays.stream(damage).allMatch(Objects::isNull);
    }

    // --- Examining ---------------------------------------------------------------------------------------------------

    private long findNonce(FileChannel ch, long size) throws IOException {
        if (size < FILE_HEADER_BYTES) {
            throw new StrataFormatException(file + ": the file holds no record (it is " + size + " bytes long)");
        }
        byte[] bytes = new byte[FILE_HEADER_BYTES];
        RecordIo.readFully(ch, bytes, 0);
        FileHeader header;
        try {
            header = RecordCodec.decodeFileHeader(bytes);
        } catch (StrataFormatException e) {
            throw new StrataFormatException(file + ": " + e.getMessage(), e);
        }
        if (header != null) {
            if (header.regionX() != regionX || header.regionZ() != regionZ) {
                throw new StrataFormatException(file + " is intact in its header, but belongs to region ("
                        + header.regionX() + ", " + header.regionZ() + ") and not to (" + regionX + ", " + regionZ
                        + "): it was renamed or put into the wrong place");
            }
            pointer = header.checkpointOffset();
            long length = ch.size(); // after the header: a server may be appending
            if (pointer >= length) {
                cutShort = "the file ends at offset " + length + ", but its header points to a checkpoint at offset "
                        + pointer + ", which was on disk with everything before it";
            }
            if (length == FILE_HEADER_BYTES) {
                throw new StrataFormatException(file + ": the file holds no record (it is " + length + " bytes long)"
                        + (cutShort == null ? "" : "; " + cutShort + ": it was cut short, and nothing is left of its"
                                + " chunks"));
            }
            return header.nonce();
        }
        if (size == FILE_HEADER_BYTES) {
            throw new StrataFormatException(file + ": the file holds no record (it is " + size + " bytes long)");
        }
        notes.add("the file header is damaged; which region the file belongs to is taken from its name");
        long own = RecordCodec.fileNonce(bytes);
        if (own != 0 && RecordIo.findIntactRecord(ch, FILE_HEADER_BYTES, size, new byte[RecordIo.BUFFER_BYTES], own)
                >= 0) {
            return own;
        }
        List<NonceRecovery.Candidate> candidates = NonceRecovery.candidates(ch, size);
        if (candidates.isEmpty()) {
            throw new StrataFormatException(file + ": the file holds no intact record");
        }
        long sure = NonceRecovery.nonceOf(candidates, size);
        NonceRecovery.Candidate best = candidates.get(0);
        for (NonceRecovery.Candidate candidate : candidates) {
            best = sure != 0 ? (candidate.nonce() == sure ? candidate : best)
                    : candidate.bytes() > best.bytes() ? candidate : best;
        }
        long others = candidates.stream().mapToLong(NonceRecovery.Candidate::records).sum() - best.records();
        notes.add("the nonce that ties the records to the file was lost with the header and was worked out from the "
                + best.records() + " record(s) that agree on it" + (sure != 0 ? "" : "; that they are this region's is"
                + " only likely (they are the most)"));
        if (others > 0) {
            notes.add(others + " intact record(s) belong to other files (old disk blocks, for example) and were left"
                    + " out");
        }
        return best.nonce();
    }

    private void walk(FileChannel ch, long size) throws IOException {
        byte[] header = new byte[RECORD_HEADER_BYTES];
        byte[] buffer = new byte[RecordIo.BUFFER_BYTES];
        long pos = FILE_HEADER_BYTES;
        boolean foundPointer = false;
        while (pos < size) {
            RecordHeader h = RecordIo.readValidHeader(ch, pos, size, header, nonce);
            if (h == null) {
                long next = nextHeader(ch, pos + 1, size, header);
                unidentified.add(new Unidentified(pos, next - pos));
                pos = next;
                continue;
            }
            boolean whole = h.recordBytes() <= size - pos;
            boolean matches = whole && RecordIo.bodyMatches(ch, pos, h, buffer, nonce);
            if (h.type() != RecordType.CHECKPOINT) {
                take(h, pos, matches ? null : whole
                        ? "its newest record (at offset " + pos + ") fails its checksum"
                        : "its newest record (at offset " + pos + ") was not written completely");
            } else if (matches) {
                takeTable(ch, h, pos, size, buffer);
            }
            foundPointer |= pos == pointer && matches && h.type() == RecordType.CHECKPOINT;
            pos = whole ? pos + h.recordBytes() : nextHeader(ch, pos + 1, size, header);
        }
        if (pointer != 0 && !foundPointer && cutShort == null) {
            notes.add("the checkpoint at offset " + pointer + " that the file header points to is damaged; it was on"
                    + " disk with everything before it, so the damage is not from a crash");
        }
    }

    /** The offset of the next valid record header at or after {@code from}, or the end of the file. */
    private long nextHeader(FileChannel ch, long from, long size, byte[] header) throws IOException {
        long pos = from;
        while ((pos = RecordIo.findRecordMagic(ch, pos, size)) >= 0) {
            if (RecordIo.readValidHeader(ch, pos, size, header, nonce) != null) {
                return pos;
            }
            pos++;
        }
        return size;
    }

    /** A record with a valid header: the newest version of its slot so far. */
    private void take(RecordHeader h, long offset, @Nullable String problem) throws StrataFormatException {
        int index = h.index();
        if (h.type() == RecordType.TOMBSTONE) {
            // Its header says it all (the body is empty), and the header is valid.
            intact[index] = new Version(new ChunkEntry(index, true, null, 0, 0, offset, (int) h.bodyLength(),
                    h.timestamp(), false), h.bodyCrc());
            damage[index] = null;
            return;
        }
        if (problem == null && h.rawLength() >= 0) {
            CodecId codec;
            try {
                codec = CodecId.of(h.codec());
            } catch (StrataFormatException e) {
                throw new StrataFormatException(file + ": the intact record at offset " + offset + " cannot be copied: "
                        + e.getMessage() + "; use the version of Strata that wrote it", e);
            }
            intact[index] = new Version(new ChunkEntry(index, false, codec, h.dictId(), h.rawLength(), offset,
                    (int) h.bodyLength(), h.timestamp(), false), h.bodyCrc());
            damage[index] = null;
            return;
        }
        damage[index] = problem != null ? problem
                : "its newest record (at offset " + offset + ") has an impossible length";
    }

    /** An intact checkpoint: it knows the newest version of every slot, so damage before it hides nothing any more. */
    private void takeTable(FileChannel ch, RecordHeader h, long offset, long size, byte[] buffer) throws IOException {
        byte[] body = new byte[(int) Math.min(h.bodyLength(), CheckpointCodec.MAX_BODY_BYTES + 1)];
        RecordIo.readFully(ch, body, offset + RECORD_HEADER_BYTES);
        CheckpointCodec.Table table;
        try {
            table = CheckpointCodec.decode(h, body, offset);
        } catch (StrataFormatException e) {
            return; // not a table this build reads: the records speak for themselves
        }
        unidentified.clear();
        for (int i = 0; i < CHUNKS; i++) {
            ChunkEntry entry = table.entries()[i];
            if (entry == null) {
                damage[i] = null; // a write that was rolled back
                continue;
            }
            Version known = intact[i];
            if (known != null && known.entry().offset() == entry.offset()) {
                damage[i] = null; // the walk has checked it
            } else if (entry.tombstone()) {
                intact[i] = new Version(entry, table.bodyCrcs()[i]);
                damage[i] = null;
            } else if (!entry.corrupted() && bodyMatches(ch, entry, table.bodyCrcs()[i], size, buffer)) {
                intact[i] = new Version(entry, table.bodyCrcs()[i]); // only its own header is damaged
                damage[i] = null;
            } else {
                damage[i] = "its newest record (at offset " + entry.offset() + ", as a checkpoint says) is damaged";
            }
        }
    }

    private boolean bodyMatches(FileChannel ch, ChunkEntry entry, int bodyCrc, long size, byte[] buffer)
            throws IOException {
        RecordHeader h = new RecordHeader(RecordType.CHUNK, 0, entry.index(), entry.dictId(), entry.timestamp(),
                entry.rawLength(), entry.bodyLength(), 0, bodyCrc);
        return h.recordBytes() <= size - entry.offset() && RecordIo.bodyMatches(ch, entry.offset(), h, buffer, nonce);
    }

    // --- Copying -----------------------------------------------------------------------------------------------------

    /**
     * Writes every version that was {@link Slot#kept kept} into a new region file, forces it to disk and reads it back.
     * The damaged file is only read. Whatever goes wrong, {@code target} does not exist afterwards.
     *
     * @param target a path in no use; the caller renames the file into place
     * @throws IOException if {@code target} exists, or nothing is kept, or the damaged file cannot be read as before,
     *     or the copy does not hold exactly what it should
     */
    public void writeTo(Path target) throws IOException {
        if (Files.exists(target)) {
            throw new IOException(target + " exists already");
        }
        if (Arrays.stream(intact).allMatch(Objects::isNull)) {
            throw new StrataFormatException(file + ": no version of any chunk is intact");
        }
        try (FileChannel source = channels.open(file, READ)) {
            RegionContainer copy = RegionContainer.open(target, regionX, regionZ, OPTIONS, channels);
            try {
                for (Version version : intact) {
                    if (version == null) {
                        continue;
                    }
                    ChunkEntry e = version.entry();
                    if (e.tombstone()) {
                        copy.delete(e.index() & 31, e.index() >> 5, e.timestamp());
                    } else {
                        copy.write(e.index() & 31, e.index() >> 5, read(source, version), e.timestamp());
                    }
                }
                copy.close(); // a checkpoint, and everything forced to disk
            } catch (Throwable t) {
                closeQuietly(copy, t);
                throw t;
            }
            prove(source, target);
        } catch (Throwable t) {
            RecordIo.deleteQuietly(target, t);
            throw t;
        }
    }

    private EncodedChunk read(FileChannel source, Version version) throws IOException {
        ChunkEntry e = version.entry();
        byte[] body = new byte[e.bodyLength()];
        RecordIo.readFully(source, body, e.offset() + RECORD_HEADER_BYTES);
        if (RecordCodec.bodyCrc(nonce, body, 0, body.length) != version.bodyCrc()) {
            throw new IOException(file + ": the record at offset " + e.offset() + " reads differently than before");
        }
        return new EncodedChunk(Objects.requireNonNull(e.codec()), e.dictId(), e.rawLength(), body);
    }

    /** Opens the copy as a server would and compares it with the damaged file. */
    private void prove(FileChannel source, Path target) throws IOException {
        try (RegionContainer copy = RegionContainer.openReadOnly(target, regionX, regionZ, channels)) {
            if (copy.recoveryWarning().isPresent()) {
                throw new IOException("the copy is damaged: " + copy.recoveryWarning().get());
            }
            for (int i = 0; i < CHUNKS; i++) {
                Version version = intact[i];
                ChunkEntry have = copy.entry(i & 31, i >> 5).orElse(null);
                boolean same;
                if (version == null || have == null) {
                    same = version == null && have == null;
                } else if (version.entry().tombstone()) {
                    same = have.tombstone() && have.timestamp() == version.entry().timestamp();
                } else {
                    EncodedChunk want = read(source, version);
                    EncodedChunk got = copy.read(i & 31, i >> 5);
                    same = got != null && got.codec() == want.codec() && got.dictId() == want.dictId()
                            && got.rawLength() == want.rawLength() && Arrays.equals(got.body(), want.body())
                            && have.timestamp() == version.entry().timestamp();
                }
                if (!same) {
                    throw new IOException("the copy of slot " + i + " in " + target + " is not what was written");
                }
            }
        }
    }

    private static void closeQuietly(RegionContainer container, Throwable primary) {
        try {
            container.close();
        } catch (IOException | RuntimeException e) {
            primary.addSuppressed(e);
        }
    }
}
