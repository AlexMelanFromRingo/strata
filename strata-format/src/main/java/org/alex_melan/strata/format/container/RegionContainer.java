package org.alex_melan.strata.format.container;

import static java.nio.file.StandardOpenOption.CREATE_NEW;
import static java.nio.file.StandardOpenOption.READ;
import static java.nio.file.StandardOpenOption.WRITE;
import static org.alex_melan.strata.format.container.RecordCodec.CHUNKS;
import static org.alex_melan.strata.format.container.RecordCodec.FILE_HEADER_BYTES;
import static org.alex_melan.strata.format.container.RecordCodec.RECORD_HEADER_BYTES;

import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.IntStream;
import java.util.zip.CRC32C;
import org.alex_melan.strata.format.StrataFormatException;
import org.alex_melan.strata.format.codec.CodecId;
import org.alex_melan.strata.format.codec.EncodedChunk;
import org.alex_melan.strata.format.container.RecordCodec.FileHeader;
import org.alex_melan.strata.format.container.RecordCodec.RecordHeader;
import org.alex_melan.strata.format.container.RecordCodec.RecordType;
import org.jspecify.annotations.Nullable;

/**
 * The chunks of one 32 × 32-chunk region, stored as an append-only log of records in one file
 * ({@link #fileName(int, int) r.&lt;x&gt;.&lt;z&gt;.strata}); the byte layout is described in {@link RecordCodec}.
 * Chunk slots are addressed by local coordinates 0..31; their index is {@code localZ * 32 + localX}.
 *
 * <h2>Writing</h2>
 *
 * <p>{@link #write} and {@link #delete} append one record (a chunk or a tombstone) at the logical end of the file;
 * bytes that belong to an intact record are never modified. The latest record of a slot wins. With
 * {@link ContainerOptions#sync()} every append is forced to disk before the method returns, and creating the file
 * forces its header and (where the platform allows) its directory entry. If an append fails, the logical end does not move and the exception
 * propagates: the partly written bytes become a tail that is cut off before the next append.
 *
 * <p>The file is created by the first write, not by {@link #open}. Its parent directory must exist.
 *
 * <h2>Recovery on open</h2>
 *
 * <p>The file header must have the right magic, a format version this build reads (a newer one is rejected as
 * "unsupported format version"), a matching checksum (otherwise "corrupt header") and this container's region
 * coordinates. A file shorter than the 64-byte header is accepted as empty only if its bytes are a prefix of the
 * header this container would write (a crash while the file was being created); it is rewritten by the first write.
 * The header's {@code checkpointOffset} is not used yet: this version always scans the whole file.
 *
 * <p>Then every record is scanned from offset 64. At position {@code p}, with {@code next = p + 28 + bodyLength}:
 *
 * <ol>
 *   <li>{@code p} is the end of the file: the scan is complete.
 *   <li>The header is <em>unparseable</em>: fewer than 28 bytes remain, the magic is wrong, the type is unknown, the
 *       index does not fit the type, or the body would end past the end of the file. Its length cannot be trusted, so
 *       nothing after {@code p} can be located: {@code p} starts the <em>tail</em>.
 *   <li>The checksum (header bytes 0..24 and the body) matches: the record is applied and the scan goes on at
 *       {@code next}. A chunk record whose codec id is unknown is applied as a corrupted entry. CHECKPOINT records are
 *       stepped over.
 *   <li>The checksum fails, {@code next} is before the end of the file and a parseable header (rule 2) starts exactly
 *       at {@code next}: this is a <em>corrupt record in the middle</em>. It becomes the latest record of its slot,
 *       marked {@link ChunkEntry#corrupted() corrupted}, so {@link #read} throws for that slot (it never falls back to
 *       an older version and never reports "no chunk") until a later write or delete replaces it. The scan goes on at
 *       {@code next}.
 *   <li>The checksum fails and the record reaches the end of the file or is not followed by a parseable header:
 *       {@code p} starts the tail.
 * </ol>
 *
 * <p>The tail is what a torn append leaves behind. It is ignored, so each slot it touched keeps its previous version,
 * and it is physically truncated just before the next append. One exception: if an <em>intact</em> record (a parseable
 * header whose checksum matches the body) starts at any byte after {@code p}, the bytes at {@code p} are corruption in
 * front of real data rather than a torn append; cutting them off would lose chunks, so {@link #open} throws
 * {@link StrataFormatException} and leaves the file untouched.
 *
 * <p>Limits of what a log without redundancy can tell: a corrupt record's header fields are untrusted, so a damaged
 * index field marks the wrong slot as corrupted (the real slot keeps its previous version); and damage to the last
 * record of the file looks exactly like a torn append, so that slot falls back to its previous version.
 *
 * <h2>Reading</h2>
 *
 * <p>{@link #read} re-reads the record and verifies its header and checksum every time. Anything wrong is a
 * {@link StrataFormatException}; {@code null} means only "never written" or "deleted".
 *
 * <h2>Threads</h2>
 *
 * <p>All public methods are {@code synchronized}: a region is used by Paper's I/O thread and by plugin commands.
 */
public final class RegionContainer implements AutoCloseable {

    /** Opens file channels; tests substitute one that fails on demand. */
    @FunctionalInterface
    interface ChannelFactory {
        FileChannel open(Path p, OpenOption... o) throws IOException;
    }

    private static final int SIDE = 32;
    private static final int SCAN_BUFFER_BYTES = 64 * 1024;
    private static final byte[] NO_BODY = new byte[0];

    /** The latest record of a slot: its public view, its stored checksum and, if unreadable, why. */
    private record Slot(ChunkEntry entry, int crc, @Nullable String damage) {}

    private final Path file;
    private final int regionX;
    private final int regionZ;
    private final ContainerOptions options;
    private final ChannelFactory channels;
    private final Slot[] slots = new Slot[CHUNKS];

    /** Null until the file exists; then open for the container's lifetime. */
    private @Nullable FileChannel channel;
    /** Where the next record goes: the end of the last record that the index accounts for; 0 = no valid header. */
    private long end;
    /** Bytes beyond {@link #end} may exist on disk (torn tail, failed append) and must be cut before appending. */
    private boolean tailPending;
    /** Data was written without being forced to disk. */
    private boolean unsynced;
    /** Bytes of records that no slot points to any more. */
    private long garbage;
    private boolean closed;

    private RegionContainer(Path file, int regionX, int regionZ, ContainerOptions options, ChannelFactory channels) {
        this.file = Objects.requireNonNull(file, "file");
        this.regionX = regionX;
        this.regionZ = regionZ;
        this.options = Objects.requireNonNull(options, "options");
        this.channels = Objects.requireNonNull(channels, "channels");
    }

    /**
     * Opens the region stored in {@code file}, recovering from an interrupted append if needed (see the class
     * description). A missing file is an empty region and is not created until the first write.
     *
     * @throws StrataFormatException if the file is not a usable region file for these coordinates
     */
    public static RegionContainer open(Path file, int regionX, int regionZ, ContainerOptions opts) throws IOException {
        return open(file, regionX, regionZ, opts, FileChannel::open);
    }

    static RegionContainer open(Path file, int regionX, int regionZ, ContainerOptions opts, ChannelFactory channels)
            throws IOException {
        RegionContainer container = new RegionContainer(file, regionX, regionZ, opts, channels);
        try {
            container.load();
        } catch (Throwable t) {
            FileChannel ch = container.channel;
            if (ch != null) {
                try {
                    ch.close();
                } catch (IOException e) {
                    t.addSuppressed(e);
                }
            }
            throw t;
        }
        return container;
    }

    /** {@code "r.<regionX>.<regionZ>.strata"}. */
    public static String fileName(int regionX, int regionZ) {
        return "r." + regionX + "." + regionZ + ".strata";
    }

    /** The current record of a slot, if it has one (a chunk, a tombstone or a corrupted record). */
    public synchronized Optional<ChunkEntry> entry(int localX, int localZ) {
        int index = index(localX, localZ);
        ensureOpen();
        Slot slot = slots[index];
        return slot == null ? Optional.empty() : Optional.of(slot.entry());
    }

    /**
     * The stored chunk, verified against its checksum.
     *
     * @return null only if the slot was never written or its latest record is a tombstone
     * @throws StrataFormatException if the record is corrupt, or changed on disk since it was indexed
     */
    public synchronized @Nullable EncodedChunk read(int localX, int localZ) throws IOException {
        int index = index(localX, localZ);
        ensureOpen();
        Slot slot = slots[index];
        if (slot == null || slot.entry().tombstone()) {
            return null;
        }
        ChunkEntry entry = slot.entry();
        if (slot.damage() != null) {
            throw corruptChunk(localX, localZ, entry, slot.damage());
        }
        FileChannel ch = Objects.requireNonNull(channel, "a file with entries is open");
        byte[] header = new byte[RECORD_HEADER_BYTES];
        byte[] body = new byte[entry.bodyLength()];
        try {
            readFully(ch, ByteBuffer.wrap(header), entry.offset());
            readFully(ch, ByteBuffer.wrap(body), entry.offset() + RECORD_HEADER_BYTES);
        } catch (EOFException e) {
            throw corruptChunk(localX, localZ, entry, "the record extends past the end of the file");
        }
        RecordHeader h = RecordCodec.decodeRecordHeader(header);
        if (h == null
                || h.type() != RecordType.CHUNK
                || h.index() != index
                || h.bodyLength() != entry.bodyLength()
                || h.crc() != slot.crc()) {
            throw corruptChunk(localX, localZ, entry, "the record header changed on disk");
        }
        CRC32C crc = RecordCodec.newRecordCrc(header);
        crc.update(body);
        if ((int) crc.getValue() != h.crc()) {
            throw corruptChunk(localX, localZ, entry, "checksum mismatch");
        }
        return new EncodedChunk(entry.codec(), entry.dictId(), entry.rawLength(), body);
    }

    /** Appends {@code chunk} as the new version of the slot. On failure the previous version stays current. */
    public synchronized void write(int localX, int localZ, EncodedChunk chunk, int timestampSec) throws IOException {
        int index = index(localX, localZ);
        Objects.requireNonNull(chunk, "chunk");
        ensureOpen();
        byte[] body = chunk.body();
        byte[] header = RecordCodec.encodeRecordHeader(
                RecordType.CHUNK, chunk.codec().id(), index, chunk.dictId(), timestampSec, chunk.rawLength(), body);
        long offset = append(header, body);
        ChunkEntry entry = new ChunkEntry(
                index, false, chunk.codec(), chunk.dictId(), chunk.rawLength(), offset, body.length, timestampSec, false);
        replace(index, new Slot(entry, RecordCodec.storedCrc(header), null));
    }

    /** Appends a tombstone: the slot reads as deleted from now on. On failure the previous version stays current. */
    public synchronized void delete(int localX, int localZ, int timestampSec) throws IOException {
        int index = index(localX, localZ);
        ensureOpen();
        byte[] header = RecordCodec.encodeRecordHeader(RecordType.TOMBSTONE, 0, index, 0, timestampSec, 0, NO_BODY);
        long offset = append(header, NO_BODY);
        ChunkEntry entry = new ChunkEntry(index, true, null, 0, 0, offset, 0, timestampSec, false);
        replace(index, new Slot(entry, RecordCodec.storedCrc(header), null));
    }

    /** Forces every completed write to disk. */
    public synchronized void flush() throws IOException {
        ensureOpen();
        FileChannel ch = channel;
        if (ch != null && unsynced) {
            ch.force(false);
            unsynced = false;
        }
    }

    /** Forces pending writes to disk and closes the file. Idempotent. */
    @Override
    public synchronized void close() throws IOException {
        if (closed) {
            return;
        }
        closed = true;
        FileChannel ch = channel;
        channel = null;
        if (ch == null) {
            return;
        }
        try (ch) {
            if (unsynced) {
                ch.force(false);
            }
        }
    }

    /** Logical size of the file: up to the end of the last record in the index; 0 while there is no file. */
    public synchronized long fileBytes() {
        ensureOpen();
        return end;
    }

    /** Bytes taken by records that are no longer the latest of their slot (and by checkpoint records). */
    public synchronized long garbageBytes() {
        ensureOpen();
        return garbage;
    }

    /** Indexes ({@code localZ * 32 + localX}, ascending) of slots holding a chunk, including corrupted ones. */
    public synchronized IntStream presentIndexes() {
        ensureOpen();
        int[] present = IntStream.range(0, CHUNKS)
                .filter(i -> slots[i] != null && !slots[i].entry().tombstone())
                .toArray();
        return Arrays.stream(present);
    }

    // --- Opening -------------------------------------------------------------------------------------------------

    private void load() throws IOException {
        if (Files.notExists(file)) {
            return;
        }
        FileChannel ch = channels.open(file, READ, WRITE);
        channel = ch;
        long size = ch.size();
        if (size < FILE_HEADER_BYTES) {
            acceptPartialHeader(ch, (int) size);
            return;
        }
        byte[] headerBytes = new byte[FILE_HEADER_BYTES];
        readFully(ch, ByteBuffer.wrap(headerBytes), 0);
        FileHeader header;
        try {
            header = RecordCodec.decodeFileHeader(headerBytes);
        } catch (StrataFormatException e) {
            throw new StrataFormatException(file + ": " + e.getMessage(), e);
        }
        if (header.regionX() != regionX || header.regionZ() != regionZ) {
            throw new StrataFormatException(file + " holds region coordinates (" + header.regionX() + ", "
                    + header.regionZ() + "), expected (" + regionX + ", " + regionZ + ")");
        }
        end = scan(ch, size);
    }

    /** A file shorter than its header: fine if a crash cut short its creation, corrupt otherwise. */
    private void acceptPartialHeader(FileChannel ch, int size) throws IOException {
        byte[] existing = new byte[size];
        readFully(ch, ByteBuffer.wrap(existing), 0);
        byte[] expected = RecordCodec.encodeFileHeader(regionX, regionZ, 0);
        if (!Arrays.equals(existing, 0, size, expected, 0, size)) {
            throw new StrataFormatException(file + ": corrupt header: the file is only " + size
                    + " bytes long and is not the beginning of this region's header");
        }
        end = 0;
        tailPending = size > 0;
    }

    /** Builds the index from every record; returns the logical end of the file. See the class description. */
    private long scan(FileChannel ch, long size) throws IOException {
        byte[] header = new byte[RECORD_HEADER_BYTES];
        byte[] buffer = new byte[SCAN_BUFFER_BYTES];
        long pos = FILE_HEADER_BYTES;
        while (pos < size) {
            RecordHeader h = readParseableHeader(ch, pos, size, header);
            if (h == null) {
                return startTail(ch, pos, size, buffer);
            }
            long next = pos + h.recordBytes();
            if (checksumMatches(ch, pos, h, header, buffer)) {
                apply(h, pos);
            } else if (next < size && readParseableHeader(ch, next, size, header) != null) {
                applyCorrupt(h, pos, "checksum mismatch");
            } else {
                return startTail(ch, pos, size, buffer);
            }
            pos = next;
        }
        return pos;
    }

    private void apply(RecordHeader h, long offset) {
        switch (h.type()) {
            case CHUNK -> {
                CodecId codec;
                try {
                    codec = CodecId.of(h.codec());
                } catch (StrataFormatException e) {
                    applyCorrupt(h, offset, e.getMessage());
                    return;
                }
                if (h.rawLength() < 0) {
                    applyCorrupt(h, offset, "raw length " + Integer.toUnsignedString(h.rawLength()) + " is too large");
                    return;
                }
                ChunkEntry entry = new ChunkEntry(h.index(), false, codec, h.dictId(), h.rawLength(), offset,
                        (int) h.bodyLength(), h.timestamp(), false);
                replace(h.index(), new Slot(entry, h.crc(), null));
            }
            case TOMBSTONE -> {
                ChunkEntry entry = new ChunkEntry(
                        h.index(), true, null, 0, 0, offset, (int) h.bodyLength(), h.timestamp(), false);
                replace(h.index(), new Slot(entry, h.crc(), null));
            }
            // Checkpoints only speed up opening; a full scan does not need them.
            case CHECKPOINT -> garbage += h.recordBytes();
        }
    }

    private void applyCorrupt(RecordHeader h, long offset, String damage) {
        if (h.type() == RecordType.CHECKPOINT) {
            garbage += h.recordBytes(); // belongs to no slot
            return;
        }
        ChunkEntry entry = new ChunkEntry(h.index(), false, null, 0, 0, offset, (int) h.bodyLength(), 0, true);
        replace(h.index(), new Slot(entry, h.crc(), damage));
    }

    /** The tail starts at {@code pos}, unless intact records follow it: then cutting it off would lose data. */
    private long startTail(FileChannel ch, long pos, long size, byte[] buffer) throws IOException {
        long intact = findIntactRecord(ch, pos + 1, size, buffer);
        if (intact >= 0) {
            throw new StrataFormatException(file + ": unreadable record at offset " + pos
                    + " is followed by an intact record at offset " + intact
                    + "; refusing to discard the records after it (the file was not modified)");
        }
        tailPending = true;
        return pos;
    }

    /** Offset of the first intact record starting at or after {@code from}, or -1. Slow; only for a damaged tail. */
    private static long findIntactRecord(FileChannel ch, long from, long size, byte[] buffer) throws IOException {
        byte[] window = new byte[SCAN_BUFFER_BYTES];
        byte[] header = new byte[RECORD_HEADER_BYTES];
        byte m0 = (byte) (RecordCodec.RECORD_MAGIC >>> 24);
        long base = from;
        while (size - base >= RECORD_HEADER_BYTES) {
            int n = (int) Math.min(window.length, size - base);
            readFully(ch, ByteBuffer.wrap(window, 0, n), base);
            for (int i = 0; i + 4 <= n; i++) {
                if (window[i] != m0 || ByteBuffer.wrap(window, i, 4).getInt() != RecordCodec.RECORD_MAGIC) {
                    continue;
                }
                long candidate = base + i;
                RecordHeader h = readParseableHeader(ch, candidate, size, header);
                if (h != null && checksumMatches(ch, candidate, h, header, buffer)) {
                    return candidate;
                }
            }
            if (n < window.length) {
                break;
            }
            base += n - 3; // a magic number may straddle two windows
        }
        return -1;
    }

    /** The header at {@code pos} if it is parseable and its body fits the file, else null. Fills {@code dst}. */
    private static @Nullable RecordHeader readParseableHeader(FileChannel ch, long pos, long size, byte[] dst)
            throws IOException {
        if (size - pos < RECORD_HEADER_BYTES) {
            return null;
        }
        readFully(ch, ByteBuffer.wrap(dst), pos);
        RecordHeader h = RecordCodec.decodeRecordHeader(dst);
        if (h == null || h.bodyLength() > size - pos - RECORD_HEADER_BYTES) {
            return null;
        }
        return h;
    }

    /** Streams the body of the record at {@code pos} through its checksum; {@code header} holds its header bytes. */
    private static boolean checksumMatches(FileChannel ch, long pos, RecordHeader h, byte[] header, byte[] buffer)
            throws IOException {
        CRC32C crc = RecordCodec.newRecordCrc(header);
        long bodyPos = pos + RECORD_HEADER_BYTES;
        long remaining = h.bodyLength();
        while (remaining > 0) {
            int n = (int) Math.min(buffer.length, remaining);
            readFully(ch, ByteBuffer.wrap(buffer, 0, n), bodyPos);
            crc.update(buffer, 0, n);
            bodyPos += n;
            remaining -= n;
        }
        return (int) crc.getValue() == h.crc();
    }

    // --- Writing -------------------------------------------------------------------------------------------------

    /** Writes one record at {@link #end}; returns its offset. {@code end} moves only if everything succeeded. */
    private long append(byte[] header, byte[] body) throws IOException {
        FileChannel ch = writableChannel();
        long offset = end;
        try {
            writeFully(ch, ByteBuffer.wrap(header), offset);
            writeFully(ch, ByteBuffer.wrap(body), offset + header.length);
            if (options.sync()) {
                ch.force(false);
            } else {
                unsynced = true;
            }
        } catch (Throwable t) {
            tailPending = true;
            throw t;
        }
        end = offset + header.length + body.length;
        return offset;
    }

    /** The channel, with the file created and its header written if needed, and any torn tail cut off. */
    private FileChannel writableChannel() throws IOException {
        FileChannel ch = channel;
        boolean created = false;
        if (ch == null) {
            // CREATE_NEW: the file did not exist at open; never clobber one that appeared since.
            ch = channels.open(file, CREATE_NEW, READ, WRITE);
            channel = ch;
            created = true;
        }
        try {
            if (tailPending) {
                ch.truncate(end);
                tailPending = false;
            }
            if (end == 0) {
                writeFully(ch, ByteBuffer.wrap(RecordCodec.encodeFileHeader(regionX, regionZ, 0)), 0);
                if (options.sync()) {
                    ch.force(true);
                    if (created) {
                        syncDirectory();
                    }
                } else {
                    unsynced = true;
                }
                end = FILE_HEADER_BYTES;
            }
        } catch (Throwable t) {
            tailPending = true;
            throw t;
        }
        return ch;
    }

    /**
     * Makes the new file's directory entry durable, so that a crash cannot lose the whole file. Best effort: some
     * platforms (Windows) cannot open a directory as a channel, and a failure here must not block writing.
     */
    private void syncDirectory() {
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

    private void replace(int index, Slot slot) {
        Slot old = slots[index];
        if (old != null) {
            garbage += RECORD_HEADER_BYTES + old.entry().bodyLength();
        }
        slots[index] = slot;
    }

    // --- Helpers -------------------------------------------------------------------------------------------------

    private static int index(int localX, int localZ) {
        if (localX < 0 || localX >= SIDE || localZ < 0 || localZ >= SIDE) {
            throw new IllegalArgumentException(
                    "local chunk coordinates must be in 0..31, got (" + localX + ", " + localZ + ")");
        }
        return localZ * SIDE + localX;
    }

    private void ensureOpen() {
        if (closed) {
            throw new IllegalStateException("region container " + file + " is closed");
        }
    }

    private StrataFormatException corruptChunk(int localX, int localZ, ChunkEntry entry, String why) {
        return new StrataFormatException(file + ": chunk (" + localX + ", " + localZ + ") is corrupt: " + why
                + " (record at offset " + entry.offset() + ")");
    }

    private static void readFully(FileChannel ch, ByteBuffer dst, long position) throws IOException {
        long pos = position;
        while (dst.hasRemaining()) {
            int n = ch.read(dst, pos);
            if (n < 0) {
                throw new EOFException("unexpected end of file at offset " + pos);
            }
            pos += n;
        }
    }

    private static void writeFully(FileChannel ch, ByteBuffer src, long position) throws IOException {
        long pos = position;
        while (src.hasRemaining()) {
            pos += ch.write(src, pos);
        }
    }
}
