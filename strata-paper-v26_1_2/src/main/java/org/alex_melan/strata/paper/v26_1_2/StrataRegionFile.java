package org.alex_melan.strata.paper.v26_1_2;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Objects;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.storage.RegionFile;
import net.minecraft.world.level.chunk.storage.RegionFileVersion;
import net.minecraft.world.level.chunk.storage.RegionStorageInfo;
import org.alex_melan.strata.format.StorageType;
import org.alex_melan.strata.plugin.RegionBridge;
import org.alex_melan.strata.plugin.WorldBackend;
import org.jspecify.annotations.Nullable;

/**
 * A Paper {@link RegionFile} whose I/O is Strata's: every operation Paper 26.1.2 performs on a cached region file is
 * delegated to the region's {@link RegionBridge}, acquired when the file is created and released when it is closed.
 *
 * <p>{@code RegionFile}'s constructor always opens a file; it is given {@code <storage folder>/.strata-stub}, kept
 * empty, which nothing reads or writes. The vanilla methods that would touch it are overridden; the package-private
 * ones Paper also calls cannot be, and are harmless on the stub: {@code isOversized} is false (no
 * {@code .strata-stub.oversized.nbt}, deleted if present), so {@code getOversizedData} is never reached;
 * {@code setOversized(x, z, false)} then changes nothing; {@code recalculateHeader} returns false before any I/O (the
 * stub's name is not {@code r.<x>.<z>.mca}), so {@code getRecalculateCount} stays 0.
 *
 * <p>Thread safety: every delegating method holds this object's monitor, and so does {@link #close()}, which releases
 * the bridge. A method called after {@code close()} therefore never reaches the bridge: it throws
 * {@code IOException("region closed: ...")}, which Paper treats as an I/O error (a failed save is kept and retried; a
 * failed read is an error, never "no chunk"). Methods whose signature has no {@code throws IOException}
 * ({@link #hasChunk}, {@link #doesChunkExist}) throw it undeclared, for the same reason. {@link #getPath()} touches
 * nothing and works after closing.
 */
final class StrataRegionFile extends RegionFile {

    /** The empty file every Strata region file of a storage folder gives {@code RegionFile}'s constructor. */
    static final String STUB_NAME = ".strata-stub";

    private final WorldBackend world;
    private final RegionBridge bridge;
    private final Path strataFile;
    private final int regionX;
    private final int regionZ;
    private volatile boolean closed; // written under this object's monitor

    private StrataRegionFile(RegionStorageInfo info, Path stub, Path folder, RegionFileVersion version, boolean sync,
            WorldBackend world, RegionBridge bridge) throws IOException {
        super(info, stub, folder, version, sync);
        this.world = world;
        this.bridge = bridge;
        this.strataFile = bridge.file();
        this.regionX = bridge.regionX();
        this.regionZ = bridge.regionZ();
    }

    /**
     * Opens region {@code (regionX, regionZ)} of a storage folder: prepares the stub, acquires the bridge (with Paper's
     * {@code sync-chunk-writes} setting of the storage) and creates the region file.
     */
    static StrataRegionFile open(RegionStorageInfo info, Path folder, boolean sync, RegionFileVersion version,
            WorldBackend world, StorageType type, int regionX, int regionZ) throws IOException {
        Path stub = prepareStub(folder);
        RegionBridge bridge = world.acquire(type, folder, regionX, regionZ, sync);
        try {
            return new StrataRegionFile(info, stub, folder, version, sync, world, bridge);
        } catch (Throwable t) {
            try {
                world.release(bridge);
            } catch (IOException | RuntimeException e) {
                t.addSuppressed(e);
            }
            throw t;
        }
    }

    /**
     * Creates the storage folder and the empty stub if needed. A stub that is not empty (something wrote to it) is
     * truncated, and an oversized-chunk index next to it (only Paper's oversized-chunk code would read it) is deleted, so
     * that the vanilla code running on the stub finds nothing.
     */
    static Path prepareStub(Path folder) throws IOException {
        Files.createDirectories(folder); // what Paper does before creating a region file
        Path stub = folder.resolve(STUB_NAME);
        if (Files.notExists(stub, LinkOption.NOFOLLOW_LINKS)) {
            try {
                Files.createFile(stub);
            } catch (FileAlreadyExistsException e) {
                // created concurrently (another storage over the same folder): fine, checked below
            }
        }
        BasicFileAttributes attributes = Files.readAttributes(stub, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attributes.isRegularFile()) {
            throw new IOException(stub + " is not a regular file. Strata keeps an empty file under this name in every"
                    + " region folder (Paper's RegionFile must open a file); remove what is there");
        }
        if (attributes.size() != 0) {
            try (FileChannel channel = FileChannel.open(stub, StandardOpenOption.WRITE)) {
                channel.truncate(0);
            }
            if (Files.size(stub) != 0) {
                throw new IOException(stub + " must be empty and could not be truncated");
            }
        }
        Files.deleteIfExists(folder.resolve(STUB_NAME + ".oversized.nbt"));
        return stub;
    }

    // --- reading ---------------------------------------------------------------------------------------------------

    @Override
    public synchronized @Nullable DataInputStream getChunkDataInputStream(ChunkPos pos) throws IOException {
        ensureOpen();
        InputStream in = bridge.openRead(localX(pos), localZ(pos));
        return in == null ? null : new DataInputStream(in);
    }

    @Override
    public synchronized boolean hasChunk(ChunkPos pos) {
        return exists(pos);
    }

    @Override
    public synchronized boolean doesChunkExist(ChunkPos pos) {
        return exists(pos);
    }

    /** {@link RegionBridge#has}: a Strata chunk (readable or not), else in lazy mode the region's .mca has it. */
    private boolean exists(ChunkPos pos) {
        try {
            ensureOpen();
            return bridge.has(localX(pos), localZ(pos));
        } catch (IOException e) {
            throw sneaky(e);
        }
    }

    // --- writing ---------------------------------------------------------------------------------------------------

    /**
     * Stores what {@code moonrise$startWrite} encoded: {@code [u32 length][u8 id][ChunkEnvelope]}, from the buffer's
     * position.
     *
     * @throws IOException if the buffer was not produced by {@link StrataRegionFileVersion} for this region, or the
     *     write fails; the previous version of the chunk then stays current
     */
    @Override
    protected synchronized void write(ChunkPos pos, ByteBuffer data) throws IOException {
        ensureOpen();
        int lx = localX(pos);
        int lz = localZ(pos);
        int start = data.position();
        int remaining = data.remaining();
        if (remaining < 5) {
            throw new IOException("chunk " + pos + " of " + strataFile + ": the chunk buffer has " + remaining
                    + " bytes, not even its 5-byte header; nothing was written");
        }
        int versionId = data.get(start + 4) & 0xFF;
        if (versionId != StrataRegionFileVersion.ID) {
            throw new IOException("chunk " + pos + " of " + strataFile + " was serialized with compression id "
                    + versionId + ", not by Strata's encoder (id " + StrataRegionFileVersion.ID + "); nothing was"
                    + " written");
        }
        int length = data.duplicate().order(ByteOrder.BIG_ENDIAN).getInt(start); // as Paper's chunk buffer writes it
        if (length != remaining - 4) {
            throw new IOException("chunk " + pos + " of " + strataFile + ": the chunk buffer declares " + length
                    + " bytes after its length field but holds " + (remaining - 4) + "; nothing was written");
        }
        ByteBuffer envelope = data.duplicate().position(start + 5);
        try {
            bridge.writeEnvelope(lx, lz, envelope);
        } catch (RuntimeException e) { // never let Paper drop a failed save (it keeps only IOException failures)
            throw new IOException("writing chunk " + pos + " to " + strataFile + " failed: " + e, e);
        }
    }

    /** A stream for the chunk's NBT, encoded and stored when closed (Paper's legacy write path). */
    @Override
    public synchronized DataOutputStream getChunkDataOutputStream(ChunkPos pos) throws IOException {
        ensureOpen();
        return new DataOutputStream(new GuardedOutputStream(bridge.openWrite(localX(pos), localZ(pos)), pos));
    }

    /**
     * Deletes the chunk. The bridge decides what that writes (R11): a tombstone if Strata has the chunk or the region's
     * {@code .mca} has it, in any mode; nothing if it exists nowhere (like vanilla) or is already deleted.
     */
    @Override
    public synchronized void clear(ChunkPos pos) throws IOException {
        ensureOpen();
        int lx = localX(pos);
        int lz = localZ(pos);
        try {
            bridge.delete(lx, lz);
        } catch (RuntimeException e) {
            throw new IOException("deleting chunk " + pos + " from " + strataFile + " failed: " + e, e);
        }
    }

    @Override
    public synchronized void flush() throws IOException {
        ensureOpen();
        bridge.flush();
    }

    // --- closing ---------------------------------------------------------------------------------------------------

    /** Closes the stub ({@code super.close()}), then releases the bridge, exactly once; later calls do nothing. */
    @Override
    public synchronized void close() throws IOException {
        if (closed) {
            return;
        }
        closed = true;
        Throwable failure = null;
        try {
            super.close();
        } catch (Throwable t) {
            failure = t;
        }
        try {
            world.release(bridge);
        } catch (Throwable t) {
            if (failure == null) {
                failure = t;
            } else {
                failure.addSuppressed(t);
            }
        }
        if (failure instanceof IOException e) {
            throw e;
        }
        if (failure instanceof RuntimeException e) {
            throw new IOException("closing " + strataFile + " failed: " + e, e);
        }
        if (failure instanceof Error e) {
            throw e;
        }
    }

    /** The region's {@code r.<x>.<z>.strata} file (it may not exist yet), for Paper's log messages. */
    @Override
    public Path getPath() {
        return strataFile;
    }

    // --- helpers ---------------------------------------------------------------------------------------------------

    private void ensureOpen() throws IOException {
        if (closed) {
            throw new IOException("region closed: " + strataFile);
        }
    }

    /** The chunk's local x, after checking that it belongs to this region. */
    private int localX(ChunkPos pos) throws IOException {
        checkRegion(pos);
        return pos.getRegionLocalX();
    }

    private int localZ(ChunkPos pos) throws IOException {
        checkRegion(pos);
        return pos.getRegionLocalZ();
    }

    private void checkRegion(ChunkPos pos) throws IOException {
        if (pos.getRegionX() != regionX || pos.getRegionZ() != regionZ) {
            throw new IOException("chunk " + pos + " is not in region (" + regionX + ", " + regionZ + ") ("
                    + strataFile + ")");
        }
    }

    /** Throws a checked exception from a method that does not declare it. */
    @SuppressWarnings("unchecked")
    private static <T extends Throwable> RuntimeException sneaky(Throwable t) throws T {
        throw (T) t;
    }

    /**
     * The bridge's write stream, which may only reach the bridge while this region file is open: closing it (which
     * stores the chunk) takes the region file's monitor and fails with "region closed" once the file is closed.
     */
    private final class GuardedOutputStream extends OutputStream {
        private final OutputStream out;
        private final ChunkPos pos;
        private boolean stored;

        GuardedOutputStream(OutputStream out, ChunkPos pos) {
            this.out = Objects.requireNonNull(out, "out");
            this.pos = pos;
        }

        @Override
        public void write(int b) throws IOException {
            ensureOpen();
            out.write(b);
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            ensureOpen();
            out.write(b, off, len);
        }

        /** Nothing reaches the bridge before {@link #close()}. */
        @Override
        public void flush() {}

        @Override
        public void close() throws IOException {
            synchronized (StrataRegionFile.this) {
                if (stored) {
                    return;
                }
                ensureOpen();
                try {
                    out.close();
                    stored = true;
                } catch (RuntimeException e) {
                    throw new IOException("writing chunk " + pos + " to " + strataFile + " failed: " + e, e);
                }
            }
        }
    }
}
