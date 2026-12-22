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
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import java.util.zip.DataFormatException;
import java.util.zip.GZIPInputStream;
import java.util.zip.Inflater;
import net.jpountz.lz4.LZ4BlockInputStream;
import net.jpountz.lz4.LZ4Factory;
import org.alex_melan.strata.format.StorageType;
import org.alex_melan.strata.format.StrataFormatException;
import org.alex_melan.strata.format.nbt.ArrayTags.IntArrayTag;
import org.alex_melan.strata.format.nbt.CompoundTag;
import org.alex_melan.strata.format.nbt.NbtIo;
import org.alex_melan.strata.format.nbt.NumericTags.IntTag;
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
 * <h2>Overlapping allocations</h2>
 *
 * <p>A damaged header can make two slots point at the same sectors (controller ruling R24). Reading such a slot could
 * return another chunk's data as its own, so {@link #open} notes every slot whose sector range overlaps another slot's,
 * and {@link #readRaw} and {@link #storage} of such a slot throw a {@link StrataFormatException} ("overlapping
 * allocation") unless the data proves that it belongs to the slot: the chunk position it holds ({@code xPos} and
 * {@code zPos} of chunk data, inside {@code Level} before data version 2842; {@code Position} of entity data) is the
 * slot's. Which kind of data a file holds is told by the name of its folder ({@code region}, {@code entities},
 * {@code poi}); POI data holds no position, so every overlapping POI slot throws, as does every overlapping slot of a
 * file in another folder. The header is never recalculated here (vanilla does that for chunk data): the file is only
 * read, and a chunk that only recalculation would recover stays in the file.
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

    /** Chunk data of a lower data version keeps its position inside a {@code Level} compound (as Paper reads it). */
    private static final int LEVEL_TAG_REMOVAL_VERSION = 2842;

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
    private volatile FileChannel channel;
    private volatile boolean closed;

    private AnvilRegionReader(Path file, FileChannel channel, int[] entries, int[] timestamps,
            @Nullable Object fileKey, int maxChunkBytes) {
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
        this.overlaps = findOverlaps(entries);
    }

    /**
     * Opens the region file and reads its header. Chunks are validated when they are read, not here.
     *
     * @throws StrataFormatException if the file is shorter than the 8 KiB header but not empty
     */
    public static AnvilRegionReader open(Path mca) throws IOException {
        return open(mca, AnvilFormat.MAX_CHUNK_BYTES);
    }

    static AnvilRegionReader open(Path mca, int maxChunkBytes) throws IOException {
        FileChannel channel = FileChannel.open(mca, READ);
        try {
            Object key = fileKey(mca);
            int[] entries = new int[SIDE * SIDE];
            int[] timestamps = new int[SIDE * SIDE];
            readHeader(mca, channel, entries, timestamps);
            return new AnvilRegionReader(mca, channel, entries, timestamps, key, maxChunkBytes);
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
     * For every slot whose sectors overlap another slot's, the indexes of those slots; null where there is no overlap.
     * Entries that are invalid by themselves (sector inside the header, no sectors) are left to {@link #readStub}.
     */
    private static int @Nullable [][] findOverlaps(int[] entries) {
        List<int[]> ranges = new ArrayList<>(); // {start, end, index}
        for (int i = 0; i < entries.length; i++) {
            int sector = entries[i] >>> 8;
            int count = entries[i] & 0xFF;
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

    /** Whether the slot has a chunk, i.e. a non-zero header entry (which {@link #readRaw} then reads or rejects). */
    public boolean has(int localX, int localZ) {
        return entries[index(localX, localZ)] != 0;
    }

    /** The last-modified time in seconds that the header holds for the slot; 0 if it never had a chunk. */
    public int timestamp(int localX, int localZ) {
        return timestamps[index(localX, localZ)];
    }

    /** Slot indexes ({@code localZ * 32 + localX}) of the present chunks, ascending. */
    public IntStream presentIndexes() {
        return IntStream.range(0, entries.length).filter(i -> entries[i] != 0);
    }

    /**
     * The decompressed NBT bytes of a chunk, or null if the slot is not present.
     *
     * @throws StrataFormatException if the chunk is present but cannot be read in full
     * @throws IOException on an I/O failure
     */
    public byte @Nullable [] readRaw(int localX, int localZ) throws IOException {
        byte[] raw = withChannel(ch -> readUnchecked(ch, localX, localZ));
        if (raw != null) {
            requireOwner(localX, localZ, raw);
        }
        return raw;
    }

    /** {@link #readRaw} without the ownership check of an overlapping slot. */
    private byte @Nullable [] readUnchecked(FileChannel channel, int localX, int localZ) throws IOException {
        Stub stub = readStub(channel, localX, localZ);
        if (stub == null) {
            return null;
        }
        int sector = stub.sector();
        int sectorCount = stub.sectorCount();
        long start = (long) sector * SECTOR_BYTES;
        int length = stub.length();
        boolean external = stub.external();
        int version = stub.version();

        int streamLength = length - 1;
        byte[] stream;
        if (external) {
            if (streamLength != 0) {
                throw corrupt(localX, localZ, "chunk has both an internal and an external stream");
            }
            stream = readExternal(localX, localZ);
        } else {
            if ((long) length + 4 > (long) sectorCount * SECTOR_BYTES) {
                throw corrupt(localX, localZ,
                        "stream length " + streamLength + " overruns its " + sectorCount + " sector(s)");
            }
            stream = new byte[streamLength];
            if (!readFully(channel, ByteBuffer.wrap(stream), start + CHUNK_HEADER_BYTES)) {
                throw corrupt(localX, localZ, "stream is truncated: the file ends inside it (declared length "
                        + streamLength + ", sector " + sector + ")");
            }
        }
        return decompress(localX, localZ, version, stream);
    }

    /** How the stream of a chunk is stored; see {@link #storage}. */
    public record Storage(int version, boolean external) {}

    /**
     * How a present chunk is stored, without reading or decompressing its stream: the compression version of its stub
     * (1 gzip, 2 zlib, 3 none, 4 lz4, 127 custom) and whether the stream is in a {@code c.<x>.<z>.mcc} file. A tool
     * that replaces region files uses it to know which {@code .mcc} files the header refers to, and with which
     * compression.
     *
     * @return null if the slot is not present
     * @throws StrataFormatException if the chunk's stub is damaged (the checks of {@link #readRaw} up to the stream)
     * @throws IOException on an I/O failure
     */
    public @Nullable Storage storage(int localX, int localZ) throws IOException {
        if (overlapping(index(localX, localZ))) {
            readRaw(localX, localZ); // only the proven owner of shared sectors may say how they are stored
        }
        Stub stub = withChannel(ch -> readStub(ch, localX, localZ));
        return stub == null ? null : new Storage(stub.version(), stub.external());
    }

    // --- overlapping allocations (ruling R24) ------------------------------------------------------------------------

    private boolean overlapping(int index) {
        int[][] o = overlaps;
        return o != null && o[index] != null;
    }

    /** Throws unless the slot shares no sectors, or its data names the slot's chunk as its position. */
    private void requireOwner(int localX, int localZ, byte[] nbt) throws StrataFormatException {
        int index = index(localX, localZ);
        int[][] o = overlaps;
        if (o == null || o[index] == null) {
            return;
        }
        String why = ownershipProblem(localX, localZ, nbt);
        if (why == null) {
            return;
        }
        String others = String.join(", ", java.util.Arrays.stream(o[index])
                .mapToObj(i -> "(" + i % SIDE + ", " + i / SIDE + ")")
                .toList());
        throw corrupt(localX, localZ, "overlapping allocation: the region header gives this chunk sectors that chunk(s) "
                + others + " also use, and " + why + "; the header is damaged, so the data cannot be trusted to be"
                + " this chunk's (restore the region file from a backup)");
    }

    /** Null if the data proves to be the slot's chunk, else why not. */
    private @Nullable String ownershipProblem(int localX, int localZ, byte[] nbt) {
        StorageType t = type;
        RegionCoords region = coords;
        if (t == null || t == StorageType.POI || region == null) {
            return t == StorageType.POI
                    ? "POI data names no chunk position"
                    : "the kind of data in this file (and so where it names its position) is unknown";
        }
        CompoundTag root;
        try {
            root = NbtIo.readNamedRoot(new DataInputStream(new ByteArrayInputStream(nbt)));
        } catch (IOException e) {
            return "its data is not NBT (" + e.getMessage() + ")";
        }
        long expectedX = (long) region.x() * SIDE + localX;
        long expectedZ = (long) region.z() * SIDE + localZ;
        int[] pos = t == StorageType.CHUNK ? chunkPosition(root) : entityPosition(root);
        if (pos == null) {
            return "its data names no chunk position";
        }
        if (pos[0] != expectedX || pos[1] != expectedZ) {
            return "its data belongs to chunk [" + pos[0] + ", " + pos[1] + "], not [" + expectedX + ", " + expectedZ
                    + "]";
        }
        return null;
    }

    private static int @Nullable [] chunkPosition(CompoundTag root) {
        CompoundTag holder = root;
        if (!(root.get("DataVersion") instanceof IntTag version) || version.value() < LEVEL_TAG_REMOVAL_VERSION) {
            holder = root.getCompound("Level").orElse(null);
        }
        if (holder != null && holder.get("xPos") instanceof IntTag x && holder.get("zPos") instanceof IntTag z) {
            return new int[] {x.value(), z.value()};
        }
        return null;
    }

    private static int @Nullable [] entityPosition(CompoundTag root) {
        if (root.get("Position") instanceof IntArrayTag position && position.length() == 2) {
            int[] value = position.value();
            return new int[] {value[0], value[1]};
        }
        return null;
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

    private @Nullable Stub readStub(FileChannel channel, int localX, int localZ) throws IOException {
        int entry = entries[index(localX, localZ)];
        if (entry == 0) {
            return null;
        }
        int sector = entry >>> 8;
        int sectorCount = entry & 0xFF;
        if (sector < 2) {
            throw corrupt(localX, localZ, "sector " + sector + " overlaps the region header");
        }
        if (sectorCount == 0) {
            throw corrupt(localX, localZ, "sector count is 0");
        }
        long start = (long) sector * SECTOR_BYTES;
        if (start >= channel.size()) {
            throw corrupt(localX, localZ, "chunk data lies beyond the end of the file (sector " + sector + ")");
        }

        ByteBuffer head = ByteBuffer.allocate(CHUNK_HEADER_BYTES);
        if (!readFully(channel, head, start)) {
            throw corrupt(localX, localZ, "chunk header is truncated (sector " + sector + ")");
        }
        int length = head.getInt(0);
        int id = head.get(4) & 0xFF;
        if (length == 0) {
            throw corrupt(localX, localZ, "chunk is allocated but its stream is missing (length 0)");
        }
        if (length < 0) {
            throw corrupt(localX, localZ, "negative stream length " + length);
        }
        boolean external = (id & EXTERNAL_FLAG) != 0;
        int version = id & ~EXTERNAL_FLAG;
        if (!isKnownVersion(version)) {
            throw corrupt(localX, localZ, "unknown compression version " + version);
        }
        return new Stub(sector, sectorCount, length, version, external);
    }

    private static boolean isKnownVersion(int version) {
        return switch (version) {
            case AnvilFormat.VERSION_GZIP,
                    AnvilFormat.VERSION_ZLIB,
                    AnvilFormat.VERSION_NONE,
                    AnvilFormat.VERSION_LZ4,
                    AnvilFormat.VERSION_CUSTOM -> true;
            default -> false;
        };
    }

    private byte[] readExternal(int localX, int localZ) throws IOException {
        RegionCoords region = coords;
        if (region == null) {
            throw corrupt(localX, localZ, "external chunk file cannot be located: the region file is not named"
                    + " r.<x>.<z>.mca");
        }
        Path external;
        try {
            int chunkX = Math.addExact(Math.multiplyExact(region.x(), SIDE), localX);
            int chunkZ = Math.addExact(Math.multiplyExact(region.z(), SIDE), localZ);
            external = file.resolveSibling(RegionFileNames.externalChunkName(chunkX, chunkZ));
        } catch (ArithmeticException e) {
            throw corrupt(localX, localZ, "region coordinates out of range", e);
        }
        try {
            if (Files.size(external) > maxChunkBytes) {
                throw corrupt(localX, localZ, "external chunk file " + external + " is larger than the limit of "
                        + maxChunkBytes + " bytes");
            }
            return Files.readAllBytes(external);
        } catch (NoSuchFileException e) {
            throw corrupt(localX, localZ, "external chunk file " + external + " is missing", e);
        }
    }

    /** All of {@code stream} decompressed, or an exception: a short or damaged stream never gives partial bytes. */
    private byte[] decompress(int localX, int localZ, int version, byte[] stream) throws IOException {
        switch (version) {
            case AnvilFormat.VERSION_NONE:
                return stream;
            case AnvilFormat.VERSION_CUSTOM:
                throw corrupt(localX, localZ, "unsupported custom compression " + customId(stream));
            default:
                break;
        }
        try {
            return version == AnvilFormat.VERSION_ZLIB ? inflate(stream) : readAll(version, stream);
        } catch (IOException | DataFormatException | RuntimeException e) {
            // The bytes are in memory: whatever fails here is the data, not the disk.
            throw corrupt(localX, localZ, "compressed stream is corrupt (" + e + ")", e);
        }
    }

    /**
     * zlib with {@link Inflater} directly: an {@code InflaterInputStream} reports end-of-stream when the header asks
     * for a preset dictionary, which would turn a damaged chunk into silently empty data.
     */
    private byte[] inflate(byte[] stream) throws IOException, DataFormatException {
        Inflater inflater = new Inflater();
        try {
            inflater.setInput(stream);
            ByteArrayOutputStream out =
                    new ByteArrayOutputStream((int) Math.clamp(stream.length * 4L, 1024, 4 * 1024 * 1024));
            byte[] buffer = new byte[16 * 1024];
            while (!inflater.finished()) {
                int n = inflater.inflate(buffer);
                if (n > 0) {
                    if (n > maxChunkBytes - out.size()) {
                        throw tooLarge();
                    }
                    out.write(buffer, 0, n);
                } else if (inflater.needsDictionary()) {
                    throw new IOException("stream asks for a preset dictionary");
                } else if (inflater.needsInput() && !inflater.finished()) { // an empty stream ends without any output
                    throw new EOFException("unexpected end of zlib stream");
                }
            }
            return out.toByteArray();
        } finally {
            inflater.end();
        }
    }

    private byte[] readAll(int version, byte[] stream) throws IOException {
        ByteArrayInputStream source = new ByteArrayInputStream(stream);
        try (InputStream in = version == AnvilFormat.VERSION_GZIP ? new GZIPInputStream(source) : lz4(source)) {
            byte[] raw = in.readNBytes(maxChunkBytes + 1); // to the end, which also checks the stream's checksum
            if (raw.length > maxChunkBytes) {
                throw tooLarge();
            }
            return raw;
        }
    }

    private IOException tooLarge() {
        return new IOException("it holds more than the limit of " + maxChunkBytes + " bytes");
    }

    /**
     * The block stream vanilla writes with {@code LZ4BlockOutputStream}, decoded by the bounds-checking "safe"
     * decompressor (the "fast" one that the plain constructors use is deprecated: it trusts the data). A stream that
     * ends before its end-of-stream block is an {@link EOFException}.
     */
    private static InputStream lz4(InputStream source) {
        return LZ4BlockInputStream.newBuilder()
                .withDecompressor(LZ4Factory.fastestInstance().safeDecompressor())
                .build(source);
    }

    private static String customId(byte[] stream) {
        try {
            return "'" + new DataInputStream(new ByteArrayInputStream(stream)).readUTF() + "'";
        } catch (IOException | RuntimeException e) {
            return "(its id is unreadable)";
        }
    }

    private StrataFormatException corrupt(int localX, int localZ, String reason) {
        return new StrataFormatException(describe(localX, localZ, reason));
    }

    private StrataFormatException corrupt(int localX, int localZ, String reason, Throwable cause) {
        return new StrataFormatException(describe(localX, localZ, reason), cause);
    }

    private String describe(int localX, int localZ, String reason) {
        return reason + " in chunk (" + localX + ", " + localZ + ") of " + file;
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
