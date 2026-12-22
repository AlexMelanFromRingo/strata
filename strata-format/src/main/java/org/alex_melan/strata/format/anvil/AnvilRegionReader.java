package org.alex_melan.strata.format.anvil;

import static java.nio.file.StandardOpenOption.READ;
import static org.alex_melan.strata.format.anvil.AnvilFormat.CHUNK_HEADER_BYTES;
import static org.alex_melan.strata.format.anvil.AnvilFormat.EXTERNAL_FLAG;
import static org.alex_melan.strata.format.anvil.AnvilFormat.HEADER_BYTES;
import static org.alex_melan.strata.format.anvil.AnvilFormat.SECTOR_BYTES;
import static org.alex_melan.strata.format.anvil.AnvilFormat.SIDE;
import static org.alex_melan.strata.format.anvil.AnvilFormat.index;
import static org.alex_melan.strata.format.anvil.AnvilFormat.readFully;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.alex_melan.strata.format.StorageType;
import org.alex_melan.strata.format.StrataFormatException;
import org.jspecify.annotations.Nullable;

/**
 * Reads a vanilla Anvil region file ({@code r.<x>.<z>.mca}): 32 × 32 chunk slots addressed by local coordinates
 * 0..31, each holding one compressed NBT stream in 4 KiB sectors, or (for chunks of 256 sectors and more) in a
 * {@code c.<chunkX>.<chunkZ>.mcc} file next to the region file.
 *
 * <p>Compressions: 1 gzip, 2 zlib, 3 none, 4 LZ4 (the block format of {@code LZ4BlockOutputStream}). Version 127
 * (a custom compression named by a string id) is not supported and is reported as such.
 *
 * <h2>Errors are never "absent"</h2>
 *
 * <p>A chunk is <em>present</em> if its entry in the region header is not zero ({@link #has}); {@link #readRaw}
 * returns null only for a slot that is not present. For a present slot it returns the whole decompressed stream or
 * throws a {@link StrataFormatException} that names the file and the local coordinates: bad sector numbers or
 * counts, a stream that overruns its sectors or the end of the file, an unknown compression, a missing or damaged
 * {@code .mcc} file, data that does not decompress (including a cut-off stream and failed gzip, zlib or LZ4
 * checksums). Vanilla logs most of these and then treats the chunk as missing, which regenerates it; here that never
 * happens. Real I/O failures surface as plain {@link IOException}s. A damaged chunk does not affect the others.
 *
 * <p>A file of zero bytes is an empty region (vanilla creates such files); a file with a partial header is corrupt
 * and {@link #open} fails.
 *
 * <h2>A damaged header</h2>
 *
 * <p>A damaged header can point a slot at the sectors of another chunk (controller ruling R24). Two signs show it: two
 * slots whose sectors overlap, seen by {@link #open}, and data that names another chunk of the region as its position
 * ({@code xPos} and {@code zPos} of chunk data, {@code Position} of entity data), seen by {@link #readRaw}. Then the
 * whole file is read once ({@link SectorScan}), and {@link #headerWarning} says so. A slot whose place in the header
 * holds data of its chunk keeps it, and one whose place cannot be read is an error, as with an intact header; only a
 * slot whose place is proven wrong takes what was found elsewhere, and throws if nothing was. Such a slot is never
 * absent. Chunks that the file holds and the header does not list become present (entities only if the header does not
 * say that they were deleted). So the answers of {@link #has} and {@link #presentIndexes} may change while a file is
 * read: see {@link #headerWarning} for what a tool that reads a whole region must do. The file is only read: nothing is
 * repaired on disk, and because part of this is a guess, a tool that deletes or replaces the file keeps a copy.
 *
 * <p>Which kind of data a file holds is told by the name of its folder ({@code region}, {@code entities}, {@code poi}).
 * POI data holds no position, so every overlapping POI slot throws ("overlapping allocation"), as does every
 * overlapping slot of a file in another folder.
 *
 * <h2>Threads</h2>
 *
 * <p>The header is read once by {@link #open}; every {@link #readRaw} uses positional reads of one shared channel
 * and keeps its state on the stack, so any number of threads may read concurrently. As for any {@link FileChannel},
 * interrupting a thread that is inside a read closes the channel; that read fails with
 * {@link java.nio.channels.ClosedByInterruptException}, and the next read from a thread that is not interrupted opens
 * the file again (once, under a lock) and proceeds, as {@code RegionContainer} does. If the file was replaced by
 * another one in the meantime (a different file key), that read fails instead: the header read at open would not
 * describe it. Only {@link #close} ends the reader for good.
 *
 * <p>The file must not change while it is open: the region file is only ever read in the places that use this
 * class (it belongs to a world that is not being written by Paper).
 */
public final class AnvilRegionReader implements AutoCloseable {

    /** The greatest sector count of a header entry; it also stands for more, see {@link #sectorCounts}. */
    private static final int MAX_SECTOR_COUNT = 255;
    private static final int[] NONE = new int[0];

    private final Path file;
    private final int[] entries;
    private final int[] timestamps;
    private final @Nullable RegionCoords coords;
    /** What the file holds, by the name of its folder; null for any other folder. */
    private final @Nullable StorageType type;
    /** Per slot, the other slots whose sectors overlap its own; null for a slot without overlap. */
    private final int @Nullable [][] overlaps;
    /** The file's identity when it was opened, to recognise a replaced file on reopen; null if not supported. */
    private final @Nullable Object fileKey;
    /** More bytes than this, compressed or not, are no chunk; {@link AnvilFormat#MAX_CHUNK_BYTES} except in tests. */
    private final int maxChunkBytes;
    private final Object reopenLock = new Object();
    private final Object scanLock = new Object();
    private volatile FileChannel channel;
    private volatile boolean closed;
    /** Not null: the header is damaged, and this is where the chunks are. */
    private volatile @Nullable SectorScan scan;

    private AnvilRegionReader(Path file, FileChannel channel, int[] entries, int[] timestamps,
            int[] @Nullable [] overlaps, @Nullable Object fileKey, int maxChunkBytes) {
        this.file = file;
        this.maxChunkBytes = maxChunkBytes;
        this.channel = channel;
        this.entries = entries;
        this.timestamps = timestamps;
        this.fileKey = fileKey;
        this.coords =
                RegionFileNames.parse(String.valueOf(file.getFileName()), "mca").orElse(null);
        Path parent = file.toAbsolutePath().getParent();
        Path folder = parent == null ? null : parent.getFileName();
        this.type = folder == null ? null : StorageType.fromDirName(folder.toString()).orElse(null);
        this.overlaps = overlaps;
    }

    /**
     * Opens the region file and reads its header. Chunks are validated when they are read, not here, unless the
     * sectors of two chunks overlap: then the whole file is read (see the class description).
     *
     * @throws StrataFormatException if the file is shorter than the 8 KiB header but not empty
     */
    public static AnvilRegionReader open(Path mca) throws IOException {
        return open(mca, AnvilFormat.MAX_CHUNK_BYTES);
    }

    /**
     * Opens a region file whose header is known to be damaged: an earlier reader has a {@link #headerWarning} that it
     * did not have when it was opened. The chunks are located by reading the whole file before anything is returned, so
     * {@link #has} and {@link #presentIndexes} give the same answer for as long as this reader is open.
     *
     * @throws StrataFormatException if the header is cut short, or the kind of data in the file is not known (then no
     *     reader has a {@link #headerWarning} for it)
     */
    public static AnvilRegionReader openLocatingChunks(Path mca) throws IOException {
        AnvilRegionReader reader = open(mca, AnvilFormat.MAX_CHUNK_BYTES);
        try {
            if (!reader.namesPositions()) {
                throw new StrataFormatException("the chunks of " + mca + " cannot be located without its header: the"
                        + " data in this kind of file names no position");
            }
            reader.withChannel(ch -> reader.scan(ch, "a slot leads to the data of another chunk"));
            return reader;
        } catch (Throwable t) {
            try {
                reader.close();
            } catch (IOException e) {
                t.addSuppressed(e);
            }
            throw t;
        }
    }

    static AnvilRegionReader open(Path mca, int maxChunkBytes) throws IOException {
        FileChannel channel = FileChannel.open(mca, READ);
        try {
            Object key = fileKey(mca);
            int[] entries = new int[SIDE * SIDE];
            int[] timestamps = new int[SIDE * SIDE];
            readHeader(mca, channel, entries, timestamps);
            int[][] overlaps = findOverlaps(entries, sectorCounts(channel, entries));
            AnvilRegionReader reader =
                    new AnvilRegionReader(mca, channel, entries, timestamps, overlaps, key, maxChunkBytes);
            if (overlaps != null && reader.namesPositions()) {
                int first = 0;
                while (overlaps[first] == null) {
                    first++;
                }
                reader.scan(channel, "chunks " + slotName(first) + " and " + slotName(overlaps[first][0])
                        + " share sectors");
            }
            return reader;
        } catch (Throwable t) {
            try {
                channel.close();
            } catch (IOException e) {
                t.addSuppressed(e);
            }
            throw t;
        }
    }

    private static void readHeader(Path file, FileChannel channel, int[] entries, int[] timestamps)
            throws IOException {
        ByteBuffer header = ByteBuffer.allocate(HEADER_BYTES);
        long position = 0;
        while (header.hasRemaining()) {
            int n = channel.read(header, position);
            if (n < 0) {
                break;
            }
            position += n;
        }
        if (position == 0) {
            return; // a file of zero bytes: no chunks (vanilla creates these)
        }
        if (header.hasRemaining()) {
            throw new StrataFormatException("truncated region header (" + position + " of " + HEADER_BYTES
                    + " bytes) in region file " + file);
        }
        header.flip();
        header.asIntBuffer().get(entries);
        header.position(SECTOR_BYTES);
        header.asIntBuffer().get(timestamps);
    }

    private static @Nullable Object fileKey(Path file) throws IOException {
        return Files.readAttributes(file, BasicFileAttributes.class).fileKey();
    }

    /**
     * The sectors of every slot. The count in the header has 8 bits; 255 also stands for more, as the servers wrote it
     * that kept big chunks in the region file (Spigot before 1.15; Paper still reads them): the length says how many.
     */
    private static int[] sectorCounts(FileChannel channel, int[] entries) throws IOException {
        int[] counts = new int[entries.length];
        ByteBuffer length = ByteBuffer.allocate(Integer.BYTES);
        for (int i = 0; i < entries.length; i++) {
            counts[i] = entries[i] & 0xFF;
            if (counts[i] == MAX_SECTOR_COUNT
                    && readFully(channel, length.clear(), (long) (entries[i] >>> 8) * SECTOR_BYTES)) {
                long bytes = (long) length.getInt(0) + Integer.BYTES;
                counts[i] = (int) Math.max(MAX_SECTOR_COUNT, (bytes + SECTOR_BYTES - 1) / SECTOR_BYTES);
            }
        }
        return counts;
    }

    /**
     * For every slot whose sectors overlap another slot's, the indexes of those slots; null where there is no overlap.
     * Entries that are invalid by themselves (sector inside the header, no sectors) are left to {@link #readStub}.
     */
    private static int @Nullable [][] findOverlaps(int[] entries, int[] sectorCounts) {
        List<int[]> ranges = new ArrayList<>(); // {start, end, index}
        for (int i = 0; i < entries.length; i++) {
            int sector = entries[i] >>> 8;
            int count = sectorCounts[i];
            if (entries[i] != 0 && sector >= 2 && count > 0) {
                ranges.add(new int[] {sector, sector + count, i});
            }
        }
        ranges.sort((a, b) -> Integer.compare(a[0], b[0]));
        List<List<Integer>> partners = null;
        for (int i = 0; i < ranges.size(); i++) {
            int[] a = ranges.get(i);
            for (int j = i + 1; j < ranges.size() && ranges.get(j)[0] < a[1]; j++) {
                int[] b = ranges.get(j);
                if (partners == null) {
                    partners = new ArrayList<>(entries.length);
                    for (int k = 0; k < entries.length; k++) {
                        partners.add(null);
                    }
                }
                addPartner(partners, a[2], b[2]);
                addPartner(partners, b[2], a[2]);
            }
        }
        if (partners == null) {
            return null;
        }
        int[][] result = new int[entries.length][];
        for (int i = 0; i < entries.length; i++) {
            List<Integer> p = partners.get(i);
            result[i] = p == null ? null : p.stream().mapToInt(Integer::intValue).sorted().toArray();
        }
        return result;
    }

    private static void addPartner(List<List<Integer>> partners, int slot, int other) {
        List<Integer> list = partners.get(slot);
        if (list == null) {
            list = new ArrayList<>(2);
            partners.set(slot, list);
        }
        list.add(other);
    }

    /**
     * What is wrong with the header, if it turned out to be damaged so far: how that was noticed and which chunks were
     * found elsewhere, were not listed, were taken for deleted or cannot be read. For a log or a report.
     *
     * <p>When it can appear:
     * <ul>
     *   <li>in {@link #open}, if the header gives two chunks the same sectors;
     *   <li>in {@link #openLocatingChunks}, always;
     *   <li>in <em>any</em> call of {@link #readRaw}, if the data that it reads names another chunk of the region.
     *       Nothing else tells, so without a warning the header is only known to be good once every present chunk was
     *       read.
     * </ul>
     * No other method makes it appear, and once there it does not change. It never appears for a file whose data names
     * no position (POI data, a file outside a {@code region} or {@code entities} folder, or not named
     * {@code r.<x>.<z>.mca}).
     *
     * <p><b>When it appears, whatever was learnt from this reader before is void</b>: {@link #presentIndexes},
     * {@link #has}, {@link #storage} and a null from {@link #readRaw} were the answers of the damaged header, and
     * chunks may be present now that were absent then. Whoever acts on the whole file (converts it, deletes it, decides
     * that a chunk does not exist) therefore asks for the warning after the last read. If it was not there when the
     * list was taken, the list is taken again and the work started over, best with {@link #openLocatingChunks}, whose
     * answers do not change any more. With a warning, the file is to be kept, or copied before it goes.
     */
    public Optional<String> headerWarning() {
        SectorScan s = scan;
        return s == null ? Optional.empty() : Optional.of(s.warning());
    }

    /** Whether the slot has a chunk (which {@link #readRaw} then reads or rejects). */
    public boolean has(int localX, int localZ) {
        return has(index(localX, localZ));
    }

    private boolean has(int index) {
        SectorScan s = scan;
        return s == null ? listed(index) : s.has(index);
    }

    /** The last-modified time in seconds that the header holds for the slot; 0 if it never had a chunk. */
    public int timestamp(int localX, int localZ) {
        return timestamps[index(localX, localZ)];
    }

    /** Slot indexes ({@code localZ * 32 + localX}) of the present chunks, ascending. */
    public IntStream presentIndexes() {
        return IntStream.range(0, entries.length).filter(this::has);
    }

    /**
     * The decompressed NBT bytes of a chunk, or null if the slot is not present.
     *
     * @throws StrataFormatException if the chunk is present but cannot be read in full
     * @throws IOException on an I/O failure
     */
    public byte @Nullable [] readRaw(int localX, int localZ) throws IOException {
        int index = index(localX, localZ);
        return withChannel(ch -> read(ch, index));
    }

    private byte @Nullable [] read(FileChannel channel, int index) throws IOException {
        SectorScan s = scan;
        if (s == null) {
            Stub stub = readStub(channel, index);
            if (stub == null) {
                return null;
            }
            byte[] raw = readChunk(channel, index, stub);
            if (!namesPositions()) {
                requireOwnSectors(index);
                return raw;
            }
            ChunkIdentity foreign = foreign(index, raw);
            if (foreign == null) {
                return raw;
            }
            s = scan(channel, "the data of chunk " + slotName(index) + " is that of chunk [" + foreign.x() + ", "
                    + foreign.z() + "]");
        }
        String lost = s.lost(index);
        if (lost != null) {
            throw new StrataFormatException(lost);
        }
        SectorScan.Place place = s.place(index);
        return place == null ? null
                : readChunk(channel, index, new Stub(place.sector(), Integer.MAX_VALUE, place.length(),
                        place.version(), place.external()));
    }

    /** The decompressed data at the place that the stub names. */
    private byte[] readChunk(FileChannel channel, int index, Stub stub) throws IOException {
        int streamLength = stub.length() - 1;
        byte[] stream;
        if (stub.external()) {
            if (streamLength != 0) {
                throw corrupt(index, "chunk has both an internal and an external stream");
            }
            stream = readExternal(index);
        } else {
            if (stub.sectorCount() < MAX_SECTOR_COUNT
                    && (long) stub.length() + Integer.BYTES > (long) stub.sectorCount() * SECTOR_BYTES) {
                throw corrupt(index,
                        "stream length " + streamLength + " overruns its " + stub.sectorCount() + " sector(s)");
            }
            long start = (long) stub.sector() * SECTOR_BYTES;
            String truncated = "stream is truncated: the file ends inside it (declared length " + streamLength
                    + ", sector " + stub.sector() + ")";
            if (start + CHUNK_HEADER_BYTES + streamLength > channel.size()) {
                throw corrupt(index, truncated); // before an array of a length that is only claimed is allocated
            }
            if (streamLength > maxChunkBytes) {
                throw corrupt(index, "stream length " + streamLength + " exceeds the limit of " + maxChunkBytes
                        + " bytes");
            }
            stream = new byte[streamLength];
            if (!readFully(channel, ByteBuffer.wrap(stream), start + CHUNK_HEADER_BYTES)) {
                throw corrupt(index, truncated);
            }
        }
        if (stub.version() == AnvilFormat.VERSION_CUSTOM) {
            throw corrupt(index, "unsupported custom compression " + customId(stream));
        }
        try {
            return ChunkStreams.decompress(stub.version(), stream, maxChunkBytes);
        } catch (IOException e) {
            throw corrupt(index, String.valueOf(e.getMessage()), e);
        }
    }

    /** How the stream of a chunk is stored; see {@link #storage}. */
    public record Storage(int version, boolean external) {}

    /**
     * How a present chunk is stored, without decompressing its stream: the compression version of its stub
     * (1 gzip, 2 zlib, 3 none, 4 lz4, 127 custom) and whether the stream is in a {@code c.<x>.<z>.mcc} file. A tool
     * that replaces region files uses it to know which {@code .mcc} files the header refers to, and with which
     * compression.
     *
     * @return null if the slot is not present
     * @throws StrataFormatException if the chunk's stub is damaged (the checks of {@link #readRaw} up to the stream)
     * @throws IOException on an I/O failure
     */
    public @Nullable Storage storage(int localX, int localZ) throws IOException {
        int index = index(localX, localZ);
        SectorScan s = scan;
        if (s != null) {
            String lost = s.lost(index);
            if (lost != null) {
                throw new StrataFormatException(lost);
            }
            SectorScan.Place place = s.place(index);
            return place == null ? null : new Storage(place.version(), place.external());
        }
        requireOwnSectors(index);
        Stub stub = withChannel(ch -> readStub(ch, index));
        return stub == null ? null : new Storage(stub.version(), stub.external());
    }

    // --- a damaged header (ruling R24) -------------------------------------------------------------------------------

    /** Whether the data in this file names the chunk it belongs to, and it is known which chunks belong here. */
    private boolean namesPositions() {
        return (type == StorageType.CHUNK || type == StorageType.ENTITIES) && coords != null;
    }

    /** Locates the chunks by reading the whole file, once; {@code why} says what is wrong with the header. */
    private SectorScan scan(FileChannel channel, String why) throws IOException {
        synchronized (scanLock) {
            SectorScan s = scan;
            if (s == null) {
                s = SectorScan.of(this, Objects.requireNonNull(type), Objects.requireNonNull(coords), channel, why);
                scan = s;
            }
            return s;
        }
    }

    /**
     * The chunk that the data of a slot belongs to, if that is another chunk of this region. Data that names no
     * position, or one outside the region (the file was renamed), says nothing about the header.
     */
    private @Nullable ChunkIdentity foreign(int index, byte[] nbt) {
        RegionCoords region = Objects.requireNonNull(coords);
        ChunkIdentity identity = identity(nbt);
        if (identity == null || !RegionFileNames.regionOfChunk(identity.x(), identity.z()).equals(region)
                || Math.floorMod(identity.x(), SIDE) == index % SIDE
                        && Math.floorMod(identity.z(), SIDE) == index / SIDE) {
            return null;
        }
        return identity;
    }

    /** The chunk that the data names as its position; null if it names none. */
    private @Nullable ChunkIdentity identity(byte[] nbt) {
        try {
            return ChunkIdentity.of(Objects.requireNonNull(type), nbt);
        } catch (StrataFormatException e) {
            return null; // whoever parses the data finds out
        }
    }

    /** Throws if the slot shares sectors with another one: here nothing tells whose data they hold. */
    private void requireOwnSectors(int index) throws StrataFormatException {
        int[][] o = overlaps;
        if (o == null || o[index] == null) {
            return;
        }
        String others = String.join(", ", Arrays.stream(o[index]).mapToObj(AnvilRegionReader::slotName).toList());
        throw corrupt(index, "overlapping allocation: the region header gives this chunk sectors that chunk(s) "
                + others + " also use, and " + (type == StorageType.POI
                        ? "POI data names no chunk position"
                        : "the kind of data in this file (and so where it names its position) is unknown")
                + "; the header is damaged, so the data cannot be trusted to be this chunk's (restore the region file"
                + " from a backup)");
    }

    // For SectorScan:

    Path file() {
        return file;
    }

    int maxChunkBytes() {
        return maxChunkBytes;
    }

    /** Whether the header has an entry for the slot, valid or not. */
    boolean listed(int index) {
        return entries[index] != 0;
    }

    /** The sector that the header names for the slot; 0 for an empty slot. */
    int headerSector(int index) {
        return entries[index] >>> 8;
    }

    /** The compression that the stub of a slot names, if the header leads to the stub of an external chunk. */
    @Nullable Integer externalVersion(FileChannel channel, int index) throws IOException {
        try {
            Stub stub = readStub(channel, index);
            return stub != null && stub.external() ? stub.version() : null;
        } catch (StrataFormatException e) {
            return null;
        }
    }

    /** The time that the header holds for the slot: of the last write or, of an empty slot, of the deletion. */
    int headerTime(int index) {
        return timestamps[index];
    }

    /** The slots that the header gives some of the same sectors as this one. */
    int[] sharedWith(int index) {
        int[][] o = overlaps;
        return o == null || o[index] == null ? NONE : o[index];
    }

    /** What the header leads to for a slot, and the chunk that the data there names; null if it names none. */
    record HeaderPlace(SectorScan.Place place, @Nullable ChunkIdentity identity) {}

    /** @throws StrataFormatException if the data there cannot be read in full */
    HeaderPlace placeByHeader(FileChannel channel, int index) throws IOException {
        Stub stub = Objects.requireNonNull(readStub(channel, index));
        byte[] raw = readChunk(channel, index, stub);
        return new HeaderPlace(new SectorScan.Place(stub.sector(), stub.length(), stub.version(), stub.external()),
                identity(raw));
    }

    /** What is wrong with a slot that shares sectors with others, if the data does not say whose it is. */
    String overlapProblem(int index) {
        List<String> others = Arrays.stream(sharedWith(index)).mapToObj(AnvilRegionReader::slotName).toList();
        return describe(index, "overlapping allocation: the sectors that the region header gives this chunk are also"
                + " those of " + String.join(", ", others) + ", and their data does not say whose it is");
    }

    static String slotName(int index) {
        return "(" + index % SIDE + ", " + index / SIDE + ")";
    }

    // --- the channel ---------------------------------------------------------------------------------------------

    @FunctionalInterface
    private interface ChannelCall<T> {
        T call(FileChannel channel) throws IOException;
    }

    /**
     * Runs a read on the shared channel. A channel closed by an interrupt of an earlier reader is replaced first; if it
     * turns out to be closed during the read, and this thread is not interrupted (its next I/O would close the new
     * channel too), the file is opened again and the read retried once.
     */
    private <T> T withChannel(ChannelCall<T> call) throws IOException {
        FileChannel ch = channel;
        if (!ch.isOpen() && !closed && !Thread.currentThread().isInterrupted()) {
            ch = reopen(ch);
        }
        try {
            return call.call(ch);
        } catch (ClosedChannelException e) {
            if (closed || Thread.currentThread().isInterrupted()) {
                throw e; // ClosedByInterruptException: this read fails; the interrupt status is left set
            }
            FileChannel fresh;
            try {
                fresh = reopen(ch);
            } catch (IOException reopen) {
                reopen.addSuppressed(e);
                throw reopen;
            }
            return call.call(fresh);
        }
    }

    /** Replaces {@code stale} with a new channel, unless another thread already did. */
    private FileChannel reopen(FileChannel stale) throws IOException {
        synchronized (reopenLock) {
            if (closed) {
                throw new ClosedChannelException();
            }
            FileChannel current = channel;
            if (current != stale && current.isOpen()) {
                return current;
            }
            FileChannel fresh = FileChannel.open(file, READ);
            try {
                Object key = fileKey(file);
                if (fileKey != null && !fileKey.equals(key)) {
                    throw new IOException(file + " was replaced by another file while it was open; its chunks cannot"
                            + " be read through the header read before (open it again)");
                }
            } catch (Throwable t) {
                try {
                    fresh.close();
                } catch (IOException e) {
                    t.addSuppressed(e);
                }
                throw t;
            }
            channel = fresh;
            try {
                stale.close();
            } catch (IOException e) {
                // It is being replaced; nothing was pending on a read-only channel.
            }
            return fresh;
        }
    }

    /** The validated entry and stub (length, compression id) of a slot. */
    private record Stub(int sector, int sectorCount, int length, int version, boolean external) {}

    private @Nullable Stub readStub(FileChannel channel, int index) throws IOException {
        int entry = entries[index];
        if (entry == 0) {
            return null;
        }
        int sector = entry >>> 8;
        int sectorCount = entry & 0xFF;
        if (sector < 2) {
            throw corrupt(index, "sector " + sector + " overlaps the region header");
        }
        if (sectorCount == 0) {
            throw corrupt(index, "sector count is 0");
        }
        long start = (long) sector * SECTOR_BYTES;
        if (start >= channel.size()) {
            throw corrupt(index, "chunk data lies beyond the end of the file (sector " + sector + ")");
        }

        ByteBuffer head = ByteBuffer.allocate(CHUNK_HEADER_BYTES);
        if (!readFully(channel, head, start)) {
            throw corrupt(index, "chunk header is truncated (sector " + sector + ")");
        }
        int length = head.getInt(0);
        int id = head.get(4) & 0xFF;
        if (length == 0) {
            throw corrupt(index, "chunk is allocated but its stream is missing (length 0)");
        }
        if (length < 0) {
            throw corrupt(index, "negative stream length " + length);
        }
        boolean external = (id & EXTERNAL_FLAG) != 0;
        int version = id & ~EXTERNAL_FLAG;
        if (!ChunkStreams.isKnownVersion(version)) {
            throw corrupt(index, "unknown compression version " + version);
        }
        return new Stub(sector, sectorCount, length, version, external);
    }

    private byte[] readExternal(int index) throws IOException {
        RegionCoords region = coords;
        if (region == null) {
            throw corrupt(index, "external chunk file cannot be located: the region file is not named"
                    + " r.<x>.<z>.mca");
        }
        Path external;
        try {
            int chunkX = Math.addExact(Math.multiplyExact(region.x(), SIDE), index % SIDE);
            int chunkZ = Math.addExact(Math.multiplyExact(region.z(), SIDE), index / SIDE);
            external = file.resolveSibling(RegionFileNames.externalChunkName(chunkX, chunkZ));
        } catch (ArithmeticException e) {
            throw corrupt(index, "region coordinates out of range", e);
        }
        try {
            if (Files.size(external) > maxChunkBytes) {
                throw corrupt(index, "external chunk file " + external + " is larger than the limit of "
                        + maxChunkBytes + " bytes");
            }
            return Files.readAllBytes(external);
        } catch (NoSuchFileException e) {
            throw corrupt(index, "external chunk file " + external + " is missing", e);
        }
    }

    private static String customId(byte[] stream) {
        try {
            return "'" + new DataInputStream(new ByteArrayInputStream(stream)).readUTF() + "'";
        } catch (IOException | RuntimeException e) {
            return "(its id is unreadable)";
        }
    }

    private StrataFormatException corrupt(int index, String reason) {
        return new StrataFormatException(describe(index, reason));
    }

    private StrataFormatException corrupt(int index, String reason, Throwable cause) {
        return new StrataFormatException(describe(index, reason), cause);
    }

    private String describe(int index, String reason) {
        return reason + " in chunk " + slotName(index) + " of " + file;
    }

    /**
     * The {@code c.<chunkX>.<chunkZ>.mcc} files in the directory of {@code mca} that belong to its region, sorted
     * by name, whether or not a chunk entry refers to them; a region that has been converted can delete them
     * together with the {@code .mca}. Directories of that name are not included.
     *
     * @throws IllegalArgumentException if {@code mca} is not named {@code r.<x>.<z>.mca}
     * @throws UncheckedIOException if the directory cannot be listed
     */
    public static List<Path> externalFiles(Path mca) {
        RegionCoords region = RegionFileNames.parse(String.valueOf(mca.getFileName()), "mca")
                .orElseThrow(() -> new IllegalArgumentException("not a region file name: " + mca));
        Path dir = mca.toAbsolutePath().getParent();
        List<Path> result = new ArrayList<>();
        try (Stream<Path> children = Files.list(dir)) {
            children.forEach(child -> RegionFileNames.parseExternalChunkName(String.valueOf(child.getFileName()))
                    .filter(chunk -> RegionFileNames.regionOfChunk(chunk.x(), chunk.z()).equals(region))
                    .filter(chunk -> Files.isRegularFile(child))
                    .ifPresent(chunk -> result.add(child)));
        } catch (IOException e) {
            throw new UncheckedIOException("cannot list " + dir, e);
        }
        result.sort(null);
        return List.copyOf(result);
    }

    @Override
    public void close() throws IOException {
        synchronized (reopenLock) {
            closed = true;
            channel.close();
        }
    }
}
