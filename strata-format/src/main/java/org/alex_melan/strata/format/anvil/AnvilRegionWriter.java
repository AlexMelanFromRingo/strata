package org.alex_melan.strata.format.anvil;

import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardOpenOption.CREATE;
import static java.nio.file.StandardOpenOption.TRUNCATE_EXISTING;
import static java.nio.file.StandardOpenOption.WRITE;
import static org.alex_melan.strata.format.anvil.AnvilFormat.CHUNK_HEADER_BYTES;
import static org.alex_melan.strata.format.anvil.AnvilFormat.EXTERNAL_FLAG;
import static org.alex_melan.strata.format.anvil.AnvilFormat.EXTERNAL_SECTOR_THRESHOLD;
import static org.alex_melan.strata.format.anvil.AnvilFormat.HEADER_BYTES;
import static org.alex_melan.strata.format.anvil.AnvilFormat.SECTOR_BYTES;
import static org.alex_melan.strata.format.anvil.AnvilFormat.SIDE;
import static org.alex_melan.strata.format.anvil.AnvilFormat.VERSION_GZIP;
import static org.alex_melan.strata.format.anvil.AnvilFormat.VERSION_LZ4;
import static org.alex_melan.strata.format.anvil.AnvilFormat.VERSION_ZLIB;
import static org.alex_melan.strata.format.anvil.AnvilFormat.index;
import static org.alex_melan.strata.format.anvil.AnvilFormat.writeFully;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.zip.DeflaterOutputStream;
import org.alex_melan.strata.format.FolderSync;

/**
 * Writes a vanilla Anvil region file ({@code r.<x>.<z>.mca}) in one go. Chunks are zlib-compressed (vanilla's
 * default) into 4 KiB sectors laid out one after the other from sector 2; the file is padded to a whole number of
 * sectors. As in vanilla ({@code RegionFile.write}), a chunk that needs 256 sectors or more is stored in a
 * {@code c.<chunkX>.<chunkZ>.mcc} file next to the region file and only a one-sector stub (stream length 1, version
 * {@code 2 | 128}) goes into the sectors. {@link #writeStored} adds a chunk whose compressed stream is carried over as
 * it is, with its compression named by its stub, for tools that replace a region file and must keep an external chunk
 * readable at every step.
 *
 * <h2>Nothing is visible before {@link #close}</h2>
 *
 * <p>Everything is written to temporary files next to the target: {@code <mca>.tmp} and {@code <mcc>.tmp}. The
 * {@link #close} order is: force and close the {@code .mca} temp file, move every {@code .mcc} temp file into place,
 * force the folder, and move the {@code .mca} temp file into place last (all with {@code ATOMIC_MOVE}), so a region
 * file never refers to an external file that is not there yet, not even after a power loss. An existing {@code .mca} is
 * replaced only by that last move. The writer does not delete anything else: a previous {@code .mcc} that the new
 * region file does not refer to stays. Callers that replace a region delete only those that the old region file's
 * header lists as external ({@link AnvilRegionReader#storage}), and only after the new file is in place: a file that no
 * slot refers to may be the only copy of a chunk whose header entry was damaged.
 *
 * <h2>Failure</h2>
 *
 * <p>If a {@link #write} fails with an exception other than a caller's mistake (bad coordinates, a repeated slot,
 * a closed writer), the writer is failed: its temporary files are deleted when it is closed, nothing is moved into
 * place, and {@link #close} throws. If the caller's own code fails while it holds the writer, for example inside
 * try-with-resources, {@code close} cannot know and would commit the chunks written so far; such callers call
 * {@link #abort} first (it is a no-op on a closed writer).
 *
 * <p>If committing itself fails midway (an {@code .mcc} moved, the {@code .mca} move then fails), the {@code .mca} is
 * untouched and the temporary files are deleted, but the {@code .mcc} files that were already moved stay. If only the
 * last step fails, forcing the folder, the new {@code .mca} is in place but may not survive a power loss.
 *
 * <p>The methods are synchronized, but a writer is meant for one region and one producer.
 */
public final class AnvilRegionWriter implements AutoCloseable {

    private record External(Path tmp, Path target) {}

    private final Path mca;
    private final Path tmp;
    private final FileChannel channel;
    private final RegionCoords region;
    private final int[] entries = new int[SIDE * SIDE];
    private final int[] timestamps = new int[SIDE * SIDE];
    private final List<External> externals = new ArrayList<>();
    private int nextSector = 2;
    private boolean closed;
    private boolean failed;

    private final FolderSync.Opener folders;

    private AnvilRegionWriter(Path mca, Path tmp, FileChannel channel, RegionCoords region,
            FolderSync.Opener folders) {
        this.mca = mca;
        this.tmp = tmp;
        this.channel = channel;
        this.region = region;
        this.folders = folders;
    }

    /**
     * Starts a region file; {@code <mca>.tmp} is created (or truncated if left over from a crashed run) and
     * {@code mca} itself is only created or replaced by {@link #close}.
     *
     * @param mca a path named {@code r.<x>.<z>.mca} in an existing directory
     * @throws IllegalArgumentException if the name is not of that form
     */
    public static AnvilRegionWriter create(Path mca) throws IOException {
        return create(mca, FileChannel::open);
    }

    /** For tests: {@code folders} opens the folder whenever it is to be forced to disk. */
    static AnvilRegionWriter create(Path mca, FolderSync.Opener folders) throws IOException {
        RegionCoords region = RegionFileNames.parse(String.valueOf(mca.getFileName()), "mca")
                .orElseThrow(() -> new IllegalArgumentException("not a region file name (r.<x>.<z>.mca): " + mca));
        try {
            for (int local : new int[] {0, SIDE - 1}) {
                chunkCoordinate(region.x(), local);
                chunkCoordinate(region.z(), local);
            }
        } catch (ArithmeticException e) {
            throw new IllegalArgumentException("region coordinates out of range: " + mca, e);
        }
        Path tmp = mca.resolveSibling(mca.getFileName() + ".tmp");
        FileChannel channel = FileChannel.open(tmp, CREATE, WRITE, TRUNCATE_EXISTING);
        return new AnvilRegionWriter(mca, tmp, channel, region, folders);
    }

    private static int chunkCoordinate(int region, int local) {
        return Math.addExact(Math.multiplyExact(region, SIDE), local);
    }

    /**
     * Adds one chunk.
     *
     * @param rawNbt the uncompressed NBT bytes of the chunk
     * @param timestamp stored as is in the header (seconds since the epoch in vanilla)
     * @throws IllegalArgumentException if the local coordinates are outside 0..31
     * @throws IllegalStateException if the slot was already written, or the writer is closed or failed
     * @throws IOException if writing fails; the writer is then failed (see the class comment)
     */
    public synchronized void write(int localX, int localZ, byte[] rawNbt, int timestamp) throws IOException {
        index(localX, localZ);
        Objects.requireNonNull(rawNbt, "rawNbt");
        ensureWritable(localX, localZ);
        byte[] compressed;
        try {
            compressed = deflate(rawNbt);
        } catch (Throwable t) {
            failed = true;
            throw t;
        }
        store(localX, localZ, VERSION_ZLIB, compressed, timestamp);
    }

    /**
     * Adds a chunk whose compressed stream is stored as it is, without decompressing and compressing it again: for a
     * tool that carries a chunk over from another region file and must keep it readable with the compression its old
     * stub names, for example while a {@code .mcc} file that the old region file also refers to is replaced. As in
     * {@link #write}, a stream that needs 256 sectors or more goes to a {@code .mcc} file, and only a stub names its
     * compression.
     *
     * @param version the compression of {@code stream}: 1 gzip, 2 zlib, 3 none, 4 lz4
     * @param stream the compressed stream, exactly the bytes of the chunk's stream or of its {@code .mcc} file
     * @param timestamp stored as is in the header
     * @throws IllegalArgumentException if the local coordinates are outside 0..31 or the version is not one of those
     * @throws IllegalStateException if the slot was already written, or the writer is closed or failed
     * @throws IOException if writing fails; the writer is then failed (see the class comment)
     */
    public synchronized void writeStored(int localX, int localZ, int version, byte[] stream, int timestamp)
            throws IOException {
        Objects.requireNonNull(stream, "stream");
        index(localX, localZ);
        if (version < VERSION_GZIP || version > VERSION_LZ4) {
            throw new IllegalArgumentException("compression version must be 1 (gzip), 2 (zlib), 3 (none) or 4 (lz4),"
                    + " not " + version);
        }
        ensureWritable(localX, localZ);
        store(localX, localZ, version, stream, timestamp);
    }

    private void ensureWritable(int localX, int localZ) {
        if (closed) {
            throw new IllegalStateException("writer for " + mca + " is closed");
        }
        if (failed) {
            throw new IllegalStateException("writer for " + mca + " has failed");
        }
        if (entries[index(localX, localZ)] != 0) {
            throw new IllegalStateException("chunk (" + localX + ", " + localZ + ") was already written to " + mca);
        }
    }

    private void store(int localX, int localZ, int version, byte[] compressed, int timestamp) throws IOException {
        int index = index(localX, localZ);
        try {
            int sectors = (CHUNK_HEADER_BYTES + compressed.length + SECTOR_BYTES - 1) / SECTOR_BYTES;
            ByteBuffer block;
            if (sectors >= EXTERNAL_SECTOR_THRESHOLD) {
                writeExternal(localX, localZ, compressed);
                sectors = 1;
                block = ByteBuffer.allocate(SECTOR_BYTES);
                block.putInt(1).put((byte) (version | EXTERNAL_FLAG));
            } else {
                block = ByteBuffer.allocate(sectors * SECTOR_BYTES);
                block.putInt(compressed.length + 1).put((byte) version).put(compressed);
            }
            // 1024 chunks of at most 255 sectors: the sector number always fits its 24 bits.
            block.rewind(); // the zero padding up to the sector end is written too
            writeFully(channel, block, (long) nextSector * SECTOR_BYTES);
            entries[index] = nextSector << 8 | sectors;
            timestamps[index] = timestamp;
            nextSector += sectors;
        } catch (Throwable t) {
            failed = true;
            throw t;
        }
    }

    private void writeExternal(int localX, int localZ, byte[] compressed) throws IOException {
        int chunkX = chunkCoordinate(region.x(), localX);
        int chunkZ = chunkCoordinate(region.z(), localZ);
        Path target = mca.resolveSibling(RegionFileNames.externalChunkName(chunkX, chunkZ));
        Path externalTmp = target.resolveSibling(target.getFileName() + ".tmp");
        try (FileChannel out = FileChannel.open(externalTmp, CREATE, WRITE, TRUNCATE_EXISTING)) {
            externals.add(new External(externalTmp, target)); // from here on it is ours to clean up
            writeFully(out, ByteBuffer.wrap(compressed), 0);
            out.force(true);
        }
    }

    private static byte[] deflate(byte[] raw) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(raw.length / 2 + 64);
        try (DeflaterOutputStream deflater = new DeflaterOutputStream(out)) {
            deflater.write(raw);
        }
        return out.toByteArray();
    }

    /**
     * Discards everything written so far: deletes the temporary files and leaves any existing {@code .mca} and
     * {@code .mcc} files as they were. Does nothing if the writer is already closed or aborted.
     */
    public synchronized void abort() {
        if (closed) {
            return;
        }
        closed = true;
        discard(null);
    }

    /**
     * Commits the region: forces the data, moves the {@code .mcc} files and then the {@code .mca} into place. A
     * second call does nothing.
     *
     * @throws IOException if the writer had failed (nothing is committed, the temporary files are deleted) or if
     *     committing fails (the {@code .mca} is then not touched and the temporary files are deleted)
     */
    @Override
    public synchronized void close() throws IOException {
        if (closed) {
            return;
        }
        closed = true;
        if (failed) {
            discard(null);
            throw new IOException("an earlier write failed, so " + mca + " was not written");
        }
        try {
            commit();
        } catch (Throwable t) {
            discard(t);
            throw t;
        }
    }

    private void commit() throws IOException {
        ByteBuffer header = ByteBuffer.allocate(HEADER_BYTES);
        header.asIntBuffer().put(entries).put(timestamps);
        writeFully(channel, header, 0);
        // Each chunk was written with its padding to the sector end, so the file already is a whole number of sectors.
        channel.force(true);
        channel.close();
        for (External external : externals) {
            Files.move(external.tmp(), external.target(), ATOMIC_MOVE);
        }
        if (!externals.isEmpty()) {
            FolderSync.forceEntryOf(mca, folders); // or a power loss could keep the region file and lose these
        }
        Files.move(tmp, mca, ATOMIC_MOVE);
        FolderSync.forceEntryOf(mca, folders);
    }

    /** Closes the channel and deletes the temporary files that are still there; failures go to {@code primary}. */
    private void discard(Throwable primary) {
        try {
            channel.close();
        } catch (IOException e) {
            addSuppressed(primary, e);
        }
        List<Path> leftovers = new ArrayList<>();
        leftovers.add(tmp);
        externals.forEach(external -> leftovers.add(external.tmp()));
        for (Path leftover : leftovers) {
            try {
                Files.deleteIfExists(leftover);
            } catch (IOException e) {
                addSuppressed(primary, e);
            }
        }
    }

    private static void addSuppressed(Throwable primary, IOException e) {
        if (primary != null) {
            primary.addSuppressed(e);
        }
    }
}
