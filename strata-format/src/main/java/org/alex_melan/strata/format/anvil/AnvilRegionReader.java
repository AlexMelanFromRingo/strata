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
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import java.util.zip.DataFormatException;
import java.util.zip.GZIPInputStream;
import java.util.zip.Inflater;
import net.jpountz.lz4.LZ4BlockInputStream;
import net.jpountz.lz4.LZ4Factory;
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
 * <h2>Threads</h2>
 *
 * <p>The header is read once by {@link #open}; every {@link #readRaw} uses positional reads of one shared channel
 * and keeps its state on the stack, so any number of threads may read concurrently. As for any {@link FileChannel},
 * interrupting a thread that is inside a read closes the channel, and all later reads then fail with
 * {@link java.nio.channels.ClosedChannelException}.
 *
 * <p>The file must not change while it is open: the region file is only ever read in the places that use this
 * class (it belongs to a world that is not being written by Paper).
 */
public final class AnvilRegionReader implements AutoCloseable {

    private final Path file;
    private final FileChannel channel;
    private final int[] entries;
    private final int[] timestamps;
    private final @Nullable RegionCoords coords;

    private AnvilRegionReader(Path file, FileChannel channel, int[] entries, int[] timestamps) {
        this.file = file;
        this.channel = channel;
        this.entries = entries;
        this.timestamps = timestamps;
        this.coords =
                RegionFileNames.parse(String.valueOf(file.getFileName()), "mca").orElse(null);
    }

    /**
     * Opens the region file and reads its header. Chunks are validated when they are read, not here.
     *
     * @throws StrataFormatException if the file is shorter than the 8 KiB header but not empty
     */
    public static AnvilRegionReader open(Path mca) throws IOException {
        FileChannel channel = FileChannel.open(mca, READ);
        try {
            int[] entries = new int[SIDE * SIDE];
            int[] timestamps = new int[SIDE * SIDE];
            readHeader(mca, channel, entries, timestamps);
            return new AnvilRegionReader(mca, channel, entries, timestamps);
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
        Stub stub = readStub(localX, localZ);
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
        Stub stub = readStub(localX, localZ);
        return stub == null ? null : new Storage(stub.version(), stub.external());
    }

    /** The validated entry and stub (length, compression id) of a slot. */
    private record Stub(int sector, int sectorCount, int length, int version, boolean external) {}

    private @Nullable Stub readStub(int localX, int localZ) throws IOException {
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
    private static byte[] inflate(byte[] stream) throws IOException, DataFormatException {
        Inflater inflater = new Inflater();
        try {
            inflater.setInput(stream);
            ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(1024, stream.length * 4));
            byte[] buffer = new byte[16 * 1024];
            while (!inflater.finished()) {
                int n = inflater.inflate(buffer);
                if (n > 0) {
                    out.write(buffer, 0, n);
                } else if (inflater.needsDictionary()) {
                    throw new IOException("stream asks for a preset dictionary");
                } else if (inflater.needsInput()) {
                    throw new EOFException("unexpected end of zlib stream");
                }
            }
            return out.toByteArray();
        } finally {
            inflater.end();
        }
    }

    private static byte[] readAll(int version, byte[] stream) throws IOException {
        ByteArrayInputStream source = new ByteArrayInputStream(stream);
        try (InputStream in = version == AnvilFormat.VERSION_GZIP ? new GZIPInputStream(source) : lz4(source)) {
            return in.readAllBytes();
        }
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
        channel.close();
    }
}
