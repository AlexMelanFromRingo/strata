package org.alex_melan.strata.plugin;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.function.IntPredicate;
import java.util.function.LongSupplier;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.alex_melan.strata.format.NewerFormatException;
import org.alex_melan.strata.format.StorageType;
import org.alex_melan.strata.format.StrataFormatException;
import org.alex_melan.strata.format.anvil.AnvilRegionReader;
import org.alex_melan.strata.format.anvil.RegionFileNames;
import org.alex_melan.strata.format.codec.ChunkCodec;
import org.alex_melan.strata.format.codec.ChunkEnvelope;
import org.alex_melan.strata.format.codec.CodecId;
import org.alex_melan.strata.format.codec.DictionaryResolver;
import org.alex_melan.strata.format.codec.EncodedChunk;
import org.alex_melan.strata.format.container.ChunkEntry;
import org.alex_melan.strata.format.container.RegionContainer;
import org.jspecify.annotations.Nullable;

/**
 * One region file of one storage type as the server sees it: the {@code r.<x>.<z>.strata} container, plus in lazy mode
 * the region's {@code .mca} file for chunks Strata has no record of yet. The Paper adapters delegate every
 * {@code RegionFile} operation here. There is one instance per file, shared through {@link ContainerRegistry}
 * ({@link WorldBackend#acquire}/{@link WorldBackend#release}); the registry closes it when the last reference goes.
 *
 * <h2>Reading</h2>
 *
 * <p>The latest Strata record of a slot wins: a chunk is returned, a tombstone reads as "no chunk" even if the
 * {@code .mca} still has one. {@link #openRead} reads the record on the calling (I/O) thread and returns a
 * {@link LazyDecodingInputStream} that decodes when Paper parses it. A record that is corrupted, names a dictionary that
 * cannot be loaded, or does not decode makes the read throw an {@link IOException}; a read never returns null for data
 * that exists but cannot be read. Without a record, lazy mode reads the {@code .mca} with the strict
 * {@link AnvilRegionReader} (whose errors are read errors too). {@link Mode#STRATA_ONLY} serves a region whose
 * {@code .mca} exists like lazy mode, with one warning per region and run (ruling R26: ignoring it would regenerate
 * terrain over chunks that exist only there); a region without one has nothing else to read.
 *
 * <h2>Writing and quarantine</h2>
 *
 * <p>Writes append a record to the container. A delete appends a tombstone whenever there is something to hide: a
 * Strata record of the chunk that is not already a tombstone (readable or not), or a copy in the region's {@code .mca}
 * in <em>any</em> mode, so that a leftover {@code .mca} never resurrects a chunk deleted under {@link Mode#STRATA_ONLY}
 * once the world is back on {@link Mode#LAZY} (controller ruling R11). A delete of a chunk that exists nowhere writes
 * nothing; compaction drops a tombstone once no {@code .mca} has the chunk. Before a slot whose stored data could not be
 * read (or fails its checksum
 * when it is about to be replaced) is overwritten or deleted, its raw record is copied to {@code strata/quarantine/} ({@link Quarantine}); if that fails, nothing is written. After a write,
 * the container is compacted if it asks for it; a failed compaction is logged and never fails the write.
 *
 * <h2>Closing</h2>
 *
 * <p>In lazy mode (and for a region with an {@code .mca} in {@link Mode#STRATA_ONLY}), when every chunk of the
 * {@code .mca} is covered by a readable Strata record (a chunk or a tombstone;
 * a corrupted or undecodable record never covers), and every chunk of the {@code .mca} can still be read (so that
 * nothing unreadable is thrown away) and its header is not damaged, the {@code .mca} and its {@code .mcc} files are
 * deleted. Then the container is compacted if due, and closed. An {@code .mcc} file that the {@code .mca} does not refer to goes too if Strata holds its
 * chunk; otherwise the header of the {@code .mca} may be damaged, and both stay.
 *
 * <p>All public methods are synchronized; the bridge is used by Paper's I/O threads, its compression pool (failures
 * of lazy decoding) and plugin commands.
 */
public final class RegionBridge {

    private static final int SIDE = 32;
    private static final int CHUNKS = SIDE * SIDE;
    private static final long ANVIL_HEADER_BYTES = 8192;
    private static final Pattern MCC_NAME = Pattern.compile("c\\.(-?\\d+)\\.(-?\\d+)\\.mcc");

    /**
     * What a bridge needs from its world.
     *
     * @param worldRoot the real path of the world folder: storage folders are known by theirs
     *     ({@link ContainerRegistry#folder})
     */
    record Context(
            Path worldRoot,
            Mode mode,
            StrataConfig config,
            DictionaryResolver dictionaries,
            WorldMetrics metrics,
            Quarantine quarantine,
            LongSupplier clock,
            Logger log,
            Set<String> warnedOnce) {

        /** Logs {@code message} as a warning the first time {@code key} is seen in this server run, else at FINE. */
        void warnOnce(String key, String message) {
            if (warnedOnce.add(key)) {
                log.warning(message);
            } else {
                log.fine(message);
            }
        }
    }

    /** A chunk's NBT and the time it was written, for tools that read a whole region. */
    public record StoredChunk(byte[] nbt, int timestamp) {}

    /**
     * A chunk record as it is stored, for {@link #replace}.
     *
     * @param version how often the slot had been written or deleted through this bridge
     */
    record StoredRecord(EncodedChunk chunk, int timestamp, int version) {}

    private final Context ctx;
    private final StorageType type;
    private final ChunkEncoder encoder;
    private final int regionX;
    private final int regionZ;
    private final Path dir;
    private final Path file;
    private final Path mca;
    private final RegionContainer container;
    private final String label;
    /**
     * Whether the region is served with lazy semantics (the .mca is read where Strata has no record, retired once
     * covered): in {@link Mode#LAZY}, and in {@link Mode#STRATA_ONLY} for a region whose .mca exists (ruling R26).
     */
    private final boolean lazy;
    /** Lazy mode: the region's .mca, while it exists and its header could be read. */
    private @Nullable AnvilRegionReader mcaReader;
    /** Lazy mode: the .mca exists but its header cannot be read. */
    private @Nullable IOException mcaOpenFailure;
    /**
     * Slots the .mca had when it was opened, in any mode (for writing and keeping tombstones); null if unknown
     * (unreadable header): every delete writes a tombstone and compaction keeps every tombstone. While there is a
     * {@link #mcaReader}, ask that: it may find more chunks than a damaged header lists.
     */
    private boolean @Nullable [] mcaPresent;
    /**
     * Slots whose current record was read or written, and so passed its checksum, since the region was opened. Another
     * one is checked before it is replaced ({@link #protect}): its damage would otherwise go unnoticed.
     */
    private final BitSet intact = new BitSet(CHUNKS);
    /** How often each slot was written or deleted since the region was opened; see {@link StoredRecord}. */
    private final int[] versions = new int[CHUNKS];
    private boolean closed;
    private boolean closeQuickly;

    private RegionBridge(Context ctx, StorageType type, ChunkEncoder encoder, int regionX, int regionZ, Path dir,
            RegionContainer container) {
        this.ctx = ctx;
        this.type = type;
        this.encoder = encoder;
        this.regionX = regionX;
        this.regionZ = regionZ;
        this.dir = dir;
        this.file = dir.resolve(RegionContainer.fileName(regionX, regionZ));
        this.mca = dir.resolve(RegionFileNames.name(regionX, regionZ, "mca"));
        this.container = container;
        Path root = ctx.worldRoot();
        this.label = file.startsWith(root) ? root.relativize(file).toString() : file.toString();
        this.lazy = ctx.mode() == Mode.LAZY || ctx.mode() == Mode.STRATA_ONLY && Files.isRegularFile(mca);
    }

    /**
     * Opens the region (creating the storage folder if needed, never the files). Use
     * {@link WorldBackend#acquire} instead: there must be only one bridge per file.
     *
     * @param dir the storage folder, as {@link ContainerRegistry#folder} names it
     * @param sync whether every write is forced to disk before it returns (Paper's {@code sync-chunk-writes})
     */
    static RegionBridge open(Context ctx, StorageType type, ChunkEncoder encoder, Path dir, int regionX,
            int regionZ, boolean sync) throws IOException {
        Files.createDirectories(dir);
        Path file = dir.resolve(RegionContainer.fileName(regionX, regionZ));
        RegionContainer container;
        try {
            container = RegionContainer.open(file, regionX, regionZ, ctx.config().containerOptions(sync));
        } catch (StrataFormatException e) {
            if (NewerFormatException.isCauseOf(e)) {
                ctx.quarantine().writtenByNewerVersion(file, e);
            }
            throw e;
        }
        // R23: crash damage after the last checkpoint was skipped; the chunks it held read as their previous versions
        container.recoveryWarning().ifPresent(ctx.log()::warning);
        try {
            RegionBridge bridge = new RegionBridge(ctx, type, encoder, regionX, regionZ, dir, container);
            bridge.attachMca();
            return bridge;
        } catch (Throwable t) {
            try {
                container.close();
            } catch (IOException | RuntimeException e) {
                t.addSuppressed(e);
            }
            throw t;
        }
    }

    private void attachMca() {
        if (!Files.isRegularFile(mca)) {
            mcaPresent = new boolean[CHUNKS];
            return;
        }
        if (ctx.mode() == Mode.STRATA_ONLY) {
            // R26: ignoring it would regenerate terrain over chunks that exist only there, and that terrain would win
            ctx.warnOnce("strata-only " + mca, "mode STRATA_ONLY: " + mca + " exists, so this region is served like"
                    + " mode LAZY (chunks Strata has no record of are read from it, and it is deleted once Strata holds"
                    + " everything it had). Convert the world with 'strata-cli convert' to leave no .mca file");
        }
        try {
            AnvilRegionReader reader = AnvilRegionReader.open(mca);
            mcaReader = reader;
            mcaPresent = present(reader);
            warnOfDamagedMcaHeader(reader);
        } catch (IOException e) {
            mcaOpenFailure = e;
            mcaPresent = null;
            ctx.log().log(Level.SEVERE, "Cannot read the header of " + mca + " (" + Quarantine.message(e)
                    + "); chunks of this region that Strata has no record of cannot be read until it is repaired."
                    + " The file is kept");
        }
    }

    /**
     * Says once that the header of the {@code .mca} is damaged (ruling R24), if that is known by now: it may have shown
     * in any chunk that was read. Chunks read before that may be old versions, so the file is never deleted.
     *
     * @return whether it is
     */
    private boolean warnOfDamagedMcaHeader(AnvilRegionReader reader) {
        String warning = reader.headerWarning().orElse(null);
        if (warning == null) {
            return false;
        }
        ctx.warnOnce("header " + mca, warning + " The file is kept, and is not converted while the server runs; to"
                + " convert it, stop the server and run 'strata-cli convert'");
        return true;
    }

    private static boolean[] present(AnvilRegionReader reader) {
        boolean[] present = new boolean[CHUNKS];
        reader.presentIndexes().forEach(i -> present[i] = true);
        return present;
    }

    // --- reading ---------------------------------------------------------------------------------------------------

    /**
     * The NBT of a chunk, decoded when first read (see the class description).
     *
     * @return null only if the chunk does not exist: no record (and, in lazy mode, not in the {@code .mca}) or a
     *     tombstone
     * @throws IOException if the chunk exists but its data cannot be read; reading the returned stream throws if the
     *     data does not decode
     */
    public synchronized @Nullable InputStream openRead(int localX, int localZ) throws IOException {
        int index = index(localX, localZ);
        ensureOpen();
        Optional<ChunkEntry> current = container.entry(localX, localZ);
        if (current.isPresent()) {
            ChunkEntry entry = current.get();
            if (entry.tombstone()) {
                return null;
            }
            EncodedChunk chunk = readRecord(localX, localZ, index, entry, true);
            int version = versions[index];
            return new LazyDecodingInputStream(chunk, ctx.dictionaries(), where(index),
                    new LazyDecodingInputStream.Listener() {
                        @Override
                        public void decoded(int rawBytes, long nanos) {
                            ctx.metrics().recordDecode(nanos);
                            ctx.metrics().recordRead();
                        }

                        @Override
                        public void failed(StrataFormatException error) {
                            decodeFailed(index, entry, version, error);
                        }
                    });
        }
        byte[] raw = readMca(localX, localZ, index, true);
        if (raw == null) {
            return null;
        }
        ctx.metrics().recordRead();
        return new ByteArrayInputStream(raw);
    }

    /**
     * The decoded NBT of a chunk and its timestamp, read the way the server reads it (Strata first, then the
     * {@code .mca} in lazy mode), for commands such as export and verify. Failures are remembered for quarantine like
     * the server's, but never trigger {@code on-corrupt-chunk: shutdown}.
     *
     * @return null if the chunk does not exist
     */
    public synchronized @Nullable StoredChunk read(int localX, int localZ) throws IOException {
        int index = index(localX, localZ);
        ensureOpen();
        Optional<ChunkEntry> current = container.entry(localX, localZ);
        if (current.isPresent()) {
            ChunkEntry entry = current.get();
            if (entry.tombstone()) {
                return null;
            }
            EncodedChunk chunk = readRecord(localX, localZ, index, entry, false);
            try {
                return new StoredChunk(ChunkCodec.decode(chunk, ctx.dictionaries()), entry.timestamp());
            } catch (StrataFormatException e) {
                StrataFormatException error = new StrataFormatException(where(index) + " does not decode: "
                        + e.getMessage(), e);
                ctx.quarantine().readFailed(file, index, entry, where(index), error, false);
                throw error;
            }
        }
        byte[] raw = readMca(localX, localZ, index, false);
        AnvilRegionReader reader = mcaReader;
        return raw == null || reader == null ? null : new StoredChunk(raw, reader.timestamp(localX, localZ));
    }

    /** Whether the chunk exists: a Strata chunk (readable or not), else in lazy mode the {@code .mca} has it. */
    public synchronized boolean has(int localX, int localZ) {
        index(localX, localZ);
        ensureOpen();
        Optional<ChunkEntry> current = container.entry(localX, localZ);
        if (current.isPresent()) {
            return !current.get().tombstone();
        }
        if (!lazy) {
            return false;
        }
        if (mcaOpenFailure != null) {
            return true; // unknown: a read must fail loudly rather than the chunk being regenerated
        }
        AnvilRegionReader reader = mcaReader;
        return reader != null && reader.has(localX, localZ);
    }

    /** The current Strata record of a slot, if any. */
    public synchronized Optional<ChunkEntry> entry(int localX, int localZ) {
        index(localX, localZ);
        ensureOpen();
        return container.entry(localX, localZ);
    }

    /** Slots ({@code localZ * 32 + localX}) with a Strata chunk record, corrupted ones included. */
    public synchronized int[] strataIndexes() {
        ensureOpen();
        return container.presentIndexes().toArray();
    }

    private EncodedChunk readRecord(int localX, int localZ, int index, ChunkEntry entry, boolean serverRead)
            throws IOException {
        EncodedChunk chunk;
        try {
            chunk = container.read(localX, localZ);
        } catch (IOException e) {
            ctx.quarantine().readFailed(file, index, entry, where(index), e, serverRead);
            throw e;
        }
        if (chunk == null) { // the entry said there is a chunk: never turn that into "no chunk"
            IOException e = new StrataFormatException(where(index) + ": the region index lists a chunk, but the"
                    + " container returned none");
            ctx.quarantine().readFailed(file, index, entry, where(index), e, serverRead);
            throw e;
        }
        intact.set(index);
        return chunk;
    }

    private byte @Nullable [] readMca(int localX, int localZ, int index, boolean serverRead) throws IOException {
        if (!lazy) {
            return null;
        }
        IOException headerFailure = mcaOpenFailure;
        if (headerFailure != null) {
            StrataFormatException e = new StrataFormatException(mca + " cannot be read ("
                    + Quarantine.message(headerFailure) + "), so whether it holds chunk (" + localX + ", " + localZ
                    + ") is unknown", headerFailure);
            ctx.quarantine().mcaReadFailed(mca, index, whereMca(index), e, serverRead);
            throw e;
        }
        AnvilRegionReader reader = mcaReader;
        if (reader == null) {
            return null;
        }
        try {
            return reader.readRaw(localX, localZ);
        } catch (IOException e) {
            ctx.quarantine().mcaReadFailed(mca, index, whereMca(index), e, serverRead);
            throw e;
        } finally {
            warnOfDamagedMcaHeader(reader);
        }
    }

    /** A lazy stream could not decode the record it was given (on Paper's compression pool, maybe after eviction). */
    private synchronized void decodeFailed(int index, ChunkEntry read, int version, StrataFormatException error) {
        ChunkEntry failed = read;
        if (!closed) {
            ChunkEntry now = container.entry(index % SIDE, index / SIDE).orElse(null);
            if (now != null && !now.tombstone() && versions[index] == version) {
                failed = now.corrupted() ? read : now; // the same chunk, though maybe stored anew by replace()
            } else if (now == null || !(now.corrupted() || Quarantine.Mark.of(read, "").sameRecord(now))) {
                ctx.quarantine().readFailedAfterRewrite(where(index), error, true);
                return;
            }
        }
        ctx.quarantine().readFailed(file, index, failed, where(index), error, true);
    }

    // --- writing ---------------------------------------------------------------------------------------------------

    /**
     * Stores a chunk that Strata's encoder produced on Paper's compression pool, as a {@link ChunkEnvelope}
     * (from the buffer's position to its limit).
     *
     * @throws IOException if the envelope is damaged (nothing is written), the slot's old data cannot be quarantined,
     *     or the write fails; in every case the previous version of the chunk stays current
     */
    public void writeEnvelope(int localX, int localZ, ByteBuffer envelope) throws IOException {
        int index = index(localX, localZ);
        EncodedChunk chunk;
        try {
            chunk = ChunkEnvelope.unwrap(envelope);
        } catch (StrataFormatException e) {
            ctx.metrics().recordError();
            throw new IOException("the chunk envelope that Strata's encoder produced for " + where(index)
                    + " is damaged (" + e.getMessage() + "); nothing was written", e);
        }
        write(localX, localZ, chunk);
    }

    /**
     * A stream for the chunk's NBT; on {@link OutputStream#close()} it is encoded with the world's encoder for this
     * storage type and stored. More than {@link ChunkEncoder#MAX_RAW_BYTES} fails as soon as it is written, and nothing
     * is stored.
     */
    public OutputStream openWrite(int localX, int localZ) {
        index(localX, localZ);
        return new ChunkOutputStream(localX, localZ);
    }

    /** Stores an encoded chunk; see {@link #writeEnvelope}. */
    public synchronized void write(int localX, int localZ, EncodedChunk chunk) throws IOException {
        int index = index(localX, localZ);
        Objects.requireNonNull(chunk, "chunk");
        ensureOpen();
        try {
            protect(localX, localZ, index, "overwrite");
            container.write(localX, localZ, chunk, now());
        } catch (IOException | RuntimeException e) {
            ctx.metrics().recordError();
            throw e;
        }
        versions[index]++;
        intact.set(index);
        ctx.quarantine().clear(file, index);
        ctx.metrics().recordWrite(chunk.rawLength(), chunk.body().length);
        compactIfDue();
    }

    /**
     * Deletes the chunk: appends a tombstone if Strata has a record of it that is not already a tombstone, or if the
     * region's {@code .mca} has it, whatever the mode (R11; the tombstone hides that copy should the world go back to
     * lazy mode). A chunk that exists nowhere, or is already deleted, is left alone: nothing is written.
     *
     * @throws IOException if the slot's old data cannot be quarantined or the write fails; the chunk then stays
     */
    public synchronized void delete(int localX, int localZ) throws IOException {
        int index = index(localX, localZ);
        ensureOpen();
        if (!needsTombstone(localX, localZ, index)) {
            return;
        }
        try {
            protect(localX, localZ, index, "delete");
            container.delete(localX, localZ, now());
        } catch (IOException | RuntimeException e) {
            ctx.metrics().recordError();
            throw e;
        }
        versions[index]++;
        ctx.quarantine().clear(file, index);
        compactIfDue();
    }

    /**
     * Whether a delete must write a tombstone: the current record is a chunk (readable or corrupted), or there is no
     * record and the {@code .mca} has the chunk (in every mode; unknown counts as present). An existing tombstone
     * already hides any {@code .mca} copy, and compaction keeps it while the {@code .mca} is there.
     */
    private boolean needsTombstone(int localX, int localZ, int index) {
        Optional<ChunkEntry> current = container.entry(localX, localZ);
        if (current.isPresent()) {
            return !current.get().tombstone();
        }
        AnvilRegionReader reader = mcaReader;
        return reader != null ? reader.has(localX, localZ) : mcaPresent == null || mcaPresent[index];
    }

    // --- in the background (Recompressor) ------------------------------------------------------------------------------

    /** See {@link RegionContainer#forceWrites}. */
    synchronized void forceWrites() {
        ensureOpen();
        container.forceWrites();
    }

    /**
     * The chunk record of a slot for {@link #replace}; null if there is none, or if a read of it has failed: the server
     * may have generated the chunk anew by now, and before it saves that, the record goes to quarantine as it is. A
     * failure is remembered for quarantine like the server's, but never triggers {@code on-corrupt-chunk: shutdown}.
     */
    synchronized @Nullable StoredRecord readStored(int localX, int localZ) throws IOException {
        int index = index(localX, localZ);
        ensureOpen();
        ChunkEntry entry = container.entry(localX, localZ).orElse(null);
        return entry == null || entry.tombstone() || ctx.quarantine().mark(file, index) != null ? null
                : new StoredRecord(readRecord(localX, localZ, index, entry, false), entry.timestamp(), versions[index]);
    }

    /** Remembers for quarantine that a record does not decode, if it still is the slot's. */
    synchronized void undecodable(int localX, int localZ, StoredRecord old, StrataFormatException error) {
        int index = index(localX, localZ);
        ensureOpen();
        ChunkEntry entry = container.entry(localX, localZ).orElse(null);
        if (entry != null && !entry.tombstone() && versions[index] == old.version()) {
            ctx.quarantine().readFailed(file, index, entry, where(index), error, false);
        }
    }

    /**
     * Stores the same chunk in another encoding, with its old time, unless the server has written or deleted the slot
     * since {@code old} was read (its version always wins), or has failed to read it (see {@link #readStored}).
     *
     * @param chunk decodes to the content of {@code old}
     * @return whether it was stored
     */
    synchronized boolean replace(int localX, int localZ, StoredRecord old, EncodedChunk chunk) throws IOException {
        int index = index(localX, localZ);
        ensureOpen();
        if (versions[index] != old.version() || ctx.quarantine().mark(file, index) != null
                || container.entry(localX, localZ).map(ChunkEntry::corrupted).orElse(true)) {
            return false;
        }
        container.write(localX, localZ, chunk, old.timestamp());
        intact.set(index);
        ctx.metrics().recordRecompressed(old.chunk().body().length, chunk.body().length);
        return true;
    }

    /** Slots with a chunk in the {@code .mca}, whether or not Strata has it. */
    synchronized int[] mcaIndexes() {
        ensureOpen();
        AnvilRegionReader reader = mcaReader;
        return !lazy || reader == null ? new int[0] : reader.presentIndexes().toArray();
    }

    /**
     * Reads a chunk of the {@code .mca} for the only reason that a damaged header shows in no other way; whether the
     * chunk can be read does not matter here.
     *
     * @return whether the header is known to be damaged. The chunks read so far may then be old versions
     */
    synchronized boolean mcaHeaderDamaged(int index) {
        ensureOpen();
        AnvilRegionReader reader = mcaReader;
        if (reader == null) {
            return false;
        }
        try {
            reader.readRaw(index % SIDE, index / SIDE);
        } catch (IOException e) {
            // whoever needs the chunk will be told
        }
        return warnOfDamagedMcaHeader(reader);
    }

    /** Slots with a chunk that only the {@code .mca} has. */
    synchronized int[] unconvertedIndexes() {
        ensureOpen();
        AnvilRegionReader reader = mcaReader;
        return !lazy || reader == null ? new int[0]
                : reader.presentIndexes().filter(i -> container.entry(i % SIDE, i / SIDE).isEmpty()).toArray();
    }

    /** The chunk of a slot that only the {@code .mca} has; null if Strata has a record or tombstone, or nobody has it. */
    synchronized @Nullable StoredChunk readUnconverted(int localX, int localZ) throws IOException {
        index(localX, localZ);
        ensureOpen();
        return container.entry(localX, localZ).isPresent() ? null : read(localX, localZ);
    }

    /** Stores a chunk of the {@code .mca} with its time there, unless the server has written or deleted it by now. */
    synchronized boolean addConverted(int localX, int localZ, EncodedChunk chunk, int timestamp) throws IOException {
        int index = index(localX, localZ);
        ensureOpen();
        if (container.entry(localX, localZ).isPresent()) {
            return false;
        }
        container.write(localX, localZ, chunk, timestamp);
        versions[index]++;
        intact.set(index);
        ctx.metrics().recordImported();
        return true;
    }

    /**
     * Compacts the container if garbage takes the configured share of it, however small it is: nobody is going to add
     * to that garbage soon.
     */
    synchronized void compactColdRegion() throws IOException {
        ensureOpen();
        if (container.needsCompaction(1)) {
            compact();
        }
    }

    /** The world is being unloaded: {@link #close} is not to take the time for a compaction. */
    synchronized void closeQuickly() {
        closeQuickly = true;
    }

    /** Writes a checkpoint and forces completed writes to disk. */
    public synchronized void flush() throws IOException {
        ensureOpen();
        container.flush();
    }

    /**
     * Quarantines the slot's current record first if its data could not be (or cannot be) read. A record that nobody has
     * read since the region was opened is read here, once, so that damage is found while the record still exists.
     */
    private void protect(int localX, int localZ, int index, String action) throws IOException {
        ChunkEntry entry = container.entry(localX, localZ).orElse(null);
        if (entry == null || entry.tombstone()) {
            ctx.quarantine().clear(file, index);
            return;
        }
        String reason = null;
        Quarantine.Mark mark = ctx.quarantine().mark(file, index);
        if (mark != null) {
            if (entry.corrupted() || mark.sameRecord(entry)) {
                reason = mark.reason();
            } else {
                ctx.log().log(Level.SEVERE, where(index) + ": the version that failed to read (" + mark.reason()
                        + ") was replaced before it could be quarantined");
                ctx.quarantine().clear(file, index);
            }
        }
        if (reason == null && entry.corrupted()) {
            reason = "the record is corrupted (its checksum failed when the region was opened or read)";
        }
        if (reason == null && !dictionaryLoads(entry)) {
            reason = "%s 0x%08x, which the record needs, is missing or cannot be loaded".formatted(
                    entry.codec() == CodecId.DENSE ? "dense model" : "zstd dictionary", entry.dictId());
        }
        if (reason == null && !intact.get(index)) {
            try {
                container.read(localX, localZ); // checks the record's checksum; its content does not matter
            } catch (IOException e) {
                reason = "it was damaged, which was noticed only when it was about to be replaced ("
                        + Quarantine.message(e) + ")";
            }
        }
        if (reason != null) {
            ctx.quarantine().save(file, type, regionX, regionZ, index, entry, reason, action);
        }
    }

    /** Whether the dictionary or model of a record that is neither a tombstone nor corrupted can be loaded. */
    private boolean dictionaryLoads(ChunkEntry entry) {
        return ChunkCodec.canResolve(Objects.requireNonNull(entry.codec()), entry.dictId(), ctx.dictionaries());
    }

    /**
     * Compacts the container if it asks for it. A tombstone is kept while there is an .mca, whose copy of the chunk it
     * may hide (also one that a damaged header does not list), and while a {@code c.<x>.<z>.mcc} file of the chunk lies
     * next to the region (it is what makes such a leftover dead data for strata-cli, ruling R17-c: a crash between the
     * deletion of the .mca and of its .mcc files, or a tombstone that convert carried over).
     */
    private void compactIfDue() {
        try {
            if (container.needsCompaction()) {
                compact();
            }
        } catch (IOException | RuntimeException e) {
            ctx.log().log(Level.WARNING, "Compaction of " + file + " failed and will be retried later: "
                    + Quarantine.message(e), e);
        }
    }

    private void compact() throws IOException {
        boolean[] keep = mcaPresent == null || mcaReader != null ? null : mcaPresent.clone();
        if (keep != null) {
            for (int index : mccSlots()) { // one folder listing per compaction
                keep[index] = true;
            }
        }
        IntPredicate keepTombstone = keep == null ? i -> true : i -> keep[i]; // precomputed: runs under its lock
        long before = container.fileBytes();
        container.compact(keepTombstone);
        ctx.log().info("Compacted " + label + ": " + before + " -> " + container.fileBytes() + " bytes");
    }

    // --- closing ---------------------------------------------------------------------------------------------------

    /** Called by {@link ContainerRegistry} when the last reference is released. Idempotent. */
    synchronized void close() throws IOException {
        if (closed) {
            return;
        }
        closed = true;
        try {
            if (lazy && mcaReader != null) {
                retireMcaIfCovered();
            }
            if (!closeQuickly) {
                compactIfDue();
            }
        } finally {
            AnvilRegionReader reader = mcaReader;
            mcaReader = null;
            try {
                if (reader != null) {
                    reader.close();
                }
            } catch (IOException e) {
                ctx.log().log(Level.FINE, "closing " + mca, e);
            } finally {
                container.close();
            }
        }
    }

    /** Lazy mode: deletes the .mca (and .mcc files) once Strata provably holds everything it had. */
    private void retireMcaIfCovered() {
        AnvilRegionReader reader = Objects.requireNonNull(mcaReader);
        try {
            int[] mcaChunks = reader.presentIndexes().toArray();
            if (mcaChunks.length == 0 && Files.size(mca) > ANVIL_HEADER_BYTES) {
                ctx.warnOnce("no chunks " + mca, mca + " lists no chunks but holds data (a damaged header?); it is"
                        + " kept");
                return;
            }
            if (ctx.quarantine().hasUnreadableMcaChunks(mca) || warnOfDamagedMcaHeader(reader)) {
                return; // logged when it was found; the file is the only copy of that data
            }
            for (int index : mcaChunks) {
                if (!coveredCheaply(index)) {
                    return; // the usual case: the region is not fully rewritten yet
                }
            }
            List<Path> externals = externalFiles();
            for (Path external : externals) {
                if (!referenced(reader, external) && !coveredByStrata(external)) {
                    ctx.warnOnce("unreferenced " + external, mca + " is fully stored in Strata, but "
                            + external.getFileName() + " belongs to no chunk in its header (a damaged header?) and to none"
                            + " that Strata holds; both are kept");
                    return;
                }
            }
            for (int index : mcaChunks) {
                if (!strataRecordReadable(index)) {
                    return;
                }
            }
            for (int index : mcaChunks) {
                try {
                    reader.readRaw(index % SIDE, index / SIDE);
                } catch (IOException e) {
                    ctx.quarantine().mcaReadFailed(mca, index, whereMca(index), e, false);
                    return;
                }
            }
            if (warnOfDamagedMcaHeader(reader)) {
                return; // reading showed it: chunks may have been taken from the wrong place
            }
            container.flush(); // the records that replace it are on disk before the original goes
            mcaReader = null;
            reader.close();
            Files.delete(mca);
            for (Path external : externals) {
                Files.deleteIfExists(external);
            }
            Quarantine.syncDirectory(dir);
            mcaPresent = new boolean[CHUNKS];
            ctx.log().info("Every chunk of " + mca + " is now stored by Strata; deleted it"
                    + (externals.isEmpty() ? "" : " and " + externals.size() + " .mcc file(s)"));
        } catch (IOException | RuntimeException e) {
            ctx.log().log(Level.WARNING, "Could not finish retiring " + mca + ": " + Quarantine.message(e)
                    + "; it is tried again when the region is next closed", e);
        }
    }

    /** A record exists that replaces the .mca chunk: a tombstone, or a chunk not known to be unreadable. */
    private boolean coveredCheaply(int index) {
        ChunkEntry entry = container.entry(index % SIDE, index / SIDE).orElse(null);
        return entry != null && !entry.corrupted() && (entry.tombstone() || ctx.quarantine().mark(file, index) == null);
    }

    /**
     * The record passes its checksum and its dictionary loads (it was verified by decoding when written); without
     * {@code verify-writes} nothing verified it, so it is decoded here.
     */
    private boolean strataRecordReadable(int index) {
        int x = index % SIDE;
        int z = index / SIDE;
        ChunkEntry entry = container.entry(x, z).orElse(null);
        if (entry == null || entry.corrupted()) {
            return false;
        }
        if (entry.tombstone()) {
            return true;
        }
        EncodedChunk chunk;
        try {
            chunk = container.read(x, z);
            if (chunk == null) {
                return false;
            }
        } catch (IOException e) {
            ctx.quarantine().readFailed(file, index, entry, where(index), e, false);
            return false;
        }
        if (!dictionaryLoads(entry)) {
            return false;
        }
        if (!ctx.config().verifyWrites()) {
            try {
                ChunkCodec.decode(chunk, ctx.dictionaries());
            } catch (StrataFormatException e) {
                ctx.quarantine().readFailed(file, index, entry, where(index),
                        new StrataFormatException(where(index) + " does not decode: " + e.getMessage(), e), false);
                return false;
            }
        }
        return true;
    }

    /**
     * Whether Strata holds the chunk an {@code .mcc} file is named after: such a file is dead data, whatever the header
     * of the {@code .mca} says about it (ruling R17-c).
     */
    private boolean coveredByStrata(Path external) {
        OptionalInt slot = slotOf(external);
        return slot.isPresent() && coveredCheaply(slot.getAsInt()) && strataRecordReadable(slot.getAsInt());
    }

    /** The slots that have a {@code c.<x>.<z>.mcc} file next to the region, whatever it is. */
    private List<Integer> mccSlots() throws IOException {
        List<Integer> slots = new ArrayList<>();
        for (Path external : externalFiles()) {
            slotOf(external).ifPresent(slots::add);
        }
        return slots;
    }

    /** The slot of the chunk a {@code c.<x>.<z>.mcc} file is named after; empty if it is not such a name. */
    private static OptionalInt slotOf(Path external) {
        Matcher m = MCC_NAME.matcher(String.valueOf(external.getFileName()));
        if (!m.matches()) {
            return OptionalInt.empty();
        }
        try {
            return OptionalInt.of(Math.floorMod(Integer.parseInt(m.group(2)), SIDE) * SIDE
                    + Math.floorMod(Integer.parseInt(m.group(1)), SIDE));
        } catch (NumberFormatException e) {
            return OptionalInt.empty();
        }
    }

    private List<Path> externalFiles() throws IOException {
        try {
            return AnvilRegionReader.externalFiles(mca);
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
    }

    private static boolean referenced(AnvilRegionReader reader, Path external) {
        OptionalInt slot = slotOf(external);
        return slot.isPresent() && reader.has(slot.getAsInt() % SIDE, slot.getAsInt() / SIDE);
    }

    // --- helpers ---------------------------------------------------------------------------------------------------

    public StorageType type() {
        return type;
    }

    public int regionX() {
        return regionX;
    }

    public int regionZ() {
        return regionZ;
    }

    /** The {@code r.<x>.<z>.strata} file (it may not exist yet). */
    public Path file() {
        return file;
    }

    /** The encoder for this storage type of this world. */
    public ChunkEncoder encoder() {
        return encoder;
    }

    synchronized boolean isClosed() {
        return closed;
    }

    private int now() {
        return (int) ctx.clock().getAsLong();
    }

    private String where(int index) {
        return label + " chunk (" + index % SIDE + ", " + index / SIDE + ")";
    }

    private String whereMca(int index) {
        Path root = ctx.worldRoot();
        String name = mca.startsWith(root) ? root.relativize(mca).toString() : mca.toString();
        return name + " chunk (" + index % SIDE + ", " + index / SIDE + ")";
    }

    private void ensureOpen() {
        if (closed) {
            throw new IllegalStateException("region " + file + " is closed");
        }
    }

    private static int index(int localX, int localZ) {
        if (localX < 0 || localX >= SIDE || localZ < 0 || localZ >= SIDE) {
            throw new IllegalArgumentException(
                    "local chunk coordinates must be in 0..31, got (" + localX + ", " + localZ + ")");
        }
        return localZ * SIDE + localX;
    }

    /** Buffers NBT and stores it on close; refuses to grow past Paper's limit. */
    private final class ChunkOutputStream extends OutputStream {
        private final int localX;
        private final int localZ;
        private byte[] buffer = new byte[8192];
        private int count;
        private boolean done;
        private @Nullable IOException failure;

        ChunkOutputStream(int localX, int localZ) {
            this.localX = localX;
            this.localZ = localZ;
        }

        @Override
        public void write(int b) throws IOException {
            reserve(1);
            buffer[count++] = (byte) b;
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            Objects.checkFromIndexSize(off, len, b.length);
            reserve(len);
            System.arraycopy(b, off, buffer, count, len);
            count += len;
        }

        private void reserve(int more) throws IOException {
            if (failure != null) {
                throw failure;
            }
            if (done) {
                throw new IOException("stream closed");
            }
            long needed = (long) count + more;
            if (needed > ChunkEncoder.MAX_RAW_BYTES) {
                buffer = new byte[0];
                ctx.metrics().recordError();
                failure = new StrataFormatException("chunk exceeds " + ChunkEncoder.LIMIT + " (" + needed
                        + "+ bytes of " + type.dirName() + " NBT for " + where(localZ * SIDE + localX) + "), Paper's limit for one"
                        + " chunk; it was not written and the region keeps its previous version");
                throw failure;
            }
            if (needed > buffer.length) {
                long grown = Math.max(needed, Math.min((long) buffer.length * 2, ChunkEncoder.MAX_RAW_BYTES));
                buffer = Arrays.copyOf(buffer, (int) grown);
            }
        }

        @Override
        public void close() throws IOException {
            if (done) {
                return;
            }
            done = true;
            IOException failed = failure;
            if (failed != null) {
                throw new IOException("nothing was written: " + failed.getMessage(), failed);
            }
            byte[] data = buffer;
            buffer = new byte[0];
            EncodedChunk chunk = encoder.encode(data, 0, count);
            RegionBridge.this.write(localX, localZ, chunk);
        }
    }
}
