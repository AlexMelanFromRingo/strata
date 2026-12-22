package org.alex_melan.strata.paper.v26_1_2;

import com.mojang.logging.LogUtils;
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
import org.slf4j.Logger;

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
 * the bridge; after that, this object never uses it again.
 *
 * <p>After {@code close()} (Paper evicts region files while other threads may still hold them):
 *
 * <ul>
 *   <li>writes ({@code write}, {@code getChunkDataOutputStream} and its stream, {@code clear}) throw
 *       {@code IOException("region closed: ...")}, as writes to a closed vanilla region file fail: Paper logs it, keeps
 *       the failed save and writes it again (through a fresh region file);
 *   <li>{@code flush} is still served, through a temporary reference like the reads, unless closing failed;
 *   <li>reads ({@code getChunkDataInputStream}, {@code hasChunk}, {@code doesChunkExist}) are still served, through a
 *       temporary reference to the region's bridge from the world backend, given back before returning whatever happens
 *       (ruling R12): Paper does not retry a failed read, it regenerates the chunk. A returned stream holds the bytes it
 *       was given and needs no open bridge (a decoding failure is still reported to Strata's quarantine);
 *   <li>{@link #getPath()} touches nothing and works as before.
 * </ul>
 *
 * <p>Every failure leaves as an {@link IOException} (ruling R13): unchecked exceptions of the bridge are wrapped, since
 * Paper handles only {@code IOException} as an I/O error (an unchecked one would, for instance, abort
 * {@code RegionFileStorage.flush} before the remaining regions). {@link #hasChunk} and {@link #doesChunkExist}, whose
 * signatures cannot declare it, throw it undeclared.
 */
final class StrataRegionFile extends RegionFile {

    /** The empty file every Strata region file of a storage folder gives {@code RegionFile}'s constructor. */
    static final String STUB_NAME = ".strata-stub";

    private static final Logger LOGGER = LogUtils.getLogger();

    private final WorldBackend world;
    private final RegionBridge bridge;
    private final StorageType type;
    private final Path folder;
    private final boolean sync;
    private final Path strataFile;
    private final int regionX;
    private final int regionZ;
    private volatile boolean closed; // written under this object's monitor
    private boolean closeFailed;

    private StrataRegionFile(RegionStorageInfo info, Path stub, Path folder, RegionFileVersion version, boolean sync,
            WorldBackend world, StorageType type, RegionBridge bridge) throws IOException {
        super(info, stub, folder, version, sync);
        this.world = world;
        this.bridge = bridge;
        this.type = type;
        this.folder = folder;
        this.sync = sync;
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
        RegionBridge bridge;
        try {
            bridge = world.acquire(type, folder, regionX, regionZ, sync);
        } catch (RuntimeException e) { // Paper keeps and retries a save only when it fails with an IOException
            throw new IOException("opening region (" + regionX + ", " + regionZ + ") of " + folder + " failed: " + e,
                    e);
        }
        try {
            return new StrataRegionFile(info, stub, folder, version, sync, world, type, bridge);
        } catch (Throwable t) {
            try {
                world.release(bridge);
            } catch (IOException | RuntimeException e) {
                t.addSuppressed(e);
            }
            if (t instanceof RuntimeException e) {
                throw new IOException("opening region (" + regionX + ", " + regionZ + ") of " + folder + " failed: "
                        + e, e);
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
        int lx = localX(pos);
        int lz = localZ(pos);
        InputStream in;
        if (!closed) {
            in = openRead(bridge, lx, lz);
        } else {
            RegionBridge temporary = acquireTemporarily();
            Throwable failure = null;
            try {
                in = openRead(temporary, lx, lz);
            } catch (Throwable t) {
                failure = t;
                throw t;
            } finally {
                releaseTemporarily(temporary, failure);
            }
        }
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
            int lx = localX(pos);
            int lz = localZ(pos);
            if (!closed) {
                return has(bridge, lx, lz);
            }
            RegionBridge temporary = acquireTemporarily();
            Throwable failure = null;
            try {
                return has(temporary, lx, lz);
            } catch (Throwable t) {
                failure = t;
                throw t;
            } finally {
                releaseTemporarily(temporary, failure);
            }
        } catch (IOException e) {
            throw sneaky(e); // Paper's signature has no throws clause; still an I/O error to Paper
        }
    }

    private @Nullable InputStream openRead(RegionBridge b, int lx, int lz) throws IOException {
        try {
            return b.openRead(lx, lz);
        } catch (RuntimeException e) {
            throw new IOException("reading chunk (" + lx + ", " + lz + ") of " + strataFile + " failed: " + e, e);
        }
    }

    private boolean has(RegionBridge b, int lx, int lz) throws IOException {
        try {
            return b.has(lx, lz);
        } catch (RuntimeException e) {
            throw new IOException("looking up chunk (" + lx + ", " + lz + ") of " + strataFile + " failed: " + e, e);
        }
    }

    /** A reference to this region's bridge for one call after close (the same one if the region is open again). */
    private RegionBridge acquireTemporarily() throws IOException {
        try {
            return world.acquire(type, folder, regionX, regionZ, sync);
        } catch (RuntimeException e) {
            throw new IOException("reopening " + strataFile + " for a closed region file failed: " + e, e);
        }
    }

    /**
     * Gives back a temporary reference, whatever the call did. If it failed (with anything, an {@link Error} included),
     * a failure here is added to that one. If it succeeded, its result stands (a read holds its bytes already, a flush
     * has forced the writes): a failure here is logged, never turned into a failed read, which Paper would answer by
     * regenerating the chunk.
     */
    private void releaseTemporarily(RegionBridge temporary, @Nullable Throwable callFailure) {
        try {
            world.release(temporary);
        } catch (IOException | RuntimeException e) {
            if (callFailure != null) {
                callFailure.addSuppressed(e);
            } else {
                LOGGER.error("Closing {} after a read or flush of an evicted region file failed; that itself succeeded",
                        strataFile, e);
            }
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
        int lx = localX(pos);
        int lz = localZ(pos);
        OutputStream out;
        try {
            out = bridge.openWrite(lx, lz);
        } catch (RuntimeException e) {
            throw new IOException("writing chunk " + pos + " to " + strataFile + " failed: " + e, e);
        }
        return new DataOutputStream(new GuardedOutputStream(out, pos));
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

    /**
     * Forces this region's writes to disk; an unchecked failure becomes an IOException (R13). After {@link #close()}
     * this goes through a temporary reference: closing forces the writes only if nobody else holds the bridge. If
     * closing failed, so does this, and Paper writes the chunk again.
     */
    @Override
    public synchronized void flush() throws IOException {
        if (!closed) {
            flush(bridge);
            return;
        }
        if (closeFailed) {
            throw new IOException("region closed, and closing it failed: " + strataFile);
        }
        RegionBridge temporary = acquireTemporarily();
        Throwable failure = null;
        try {
            flush(temporary);
        } catch (Throwable t) {
            failure = t;
            throw t;
        } finally {
            releaseTemporarily(temporary, failure);
        }
    }

    private void flush(RegionBridge b) throws IOException {
        try {
            b.flush();
        } catch (RuntimeException e) { // RegionFileStorage.flush collects IOExceptions only, and would stop here
            throw new IOException("flushing " + strataFile + " failed: " + e, e);
        }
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
        closeFailed = failure != null;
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
