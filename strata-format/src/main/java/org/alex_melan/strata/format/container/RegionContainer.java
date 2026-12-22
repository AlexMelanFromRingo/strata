package org.alex_melan.strata.format.container;

import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;
import static java.nio.file.StandardOpenOption.CREATE_NEW;
import static java.nio.file.StandardOpenOption.READ;
import static java.nio.file.StandardOpenOption.WRITE;
import static org.alex_melan.strata.format.container.RecordCodec.CHUNKS;
import static org.alex_melan.strata.format.container.RecordCodec.FILE_HEADER_BYTES;
import static org.alex_melan.strata.format.container.RecordCodec.RECORD_HEADER_BYTES;
import static org.alex_melan.strata.format.container.RecordIo.readFully;
import static org.alex_melan.strata.format.container.RecordIo.writeFully;

import java.io.EOFException;
import java.io.IOException;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.IntPredicate;
import java.util.function.LongFunction;
import java.util.stream.IntStream;
import org.alex_melan.strata.format.FolderSync;
import org.alex_melan.strata.format.NewerFormatException;
import org.alex_melan.strata.format.StrataFormatException;
import org.alex_melan.strata.format.codec.CodecId;
import org.alex_melan.strata.format.codec.EncodedChunk;
import org.alex_melan.strata.format.container.RecordCodec.FileHeader;
import org.alex_melan.strata.format.container.RecordCodec.RecordHeader;
import org.alex_melan.strata.format.container.RecordCodec.RecordType;
import org.jspecify.annotations.Nullable;

/**
 * The chunks of one 32 × 32-chunk region, stored as an append-only log of records in one file
 * ({@link #fileName(int, int) r.&lt;x&gt;.&lt;z&gt;.strata}); the byte layout is described in {@link RecordCodec} and
 * {@link CheckpointCodec}. Chunk slots are addressed by local coordinates 0..31; their index is
 * {@code localZ * 32 + localX}.
 *
 * <h2>Writing</h2>
 *
 * <p>{@link #write} and {@link #delete} append one record (a chunk or a tombstone) at the logical end of the file;
 * bytes that belong to an intact record are never modified. The latest record of a slot wins. With
 * {@link ContainerOptions#sync()} every append is forced to disk before the method returns. If an append fails, the
 * logical end does not move and the exception propagates: the partly written bytes become a tail that is cut off
 * before the next append.
 *
 * <p>The file is created by the first write, not by {@link #open}. Its parent directory must exist. The header of a
 * new file (with its nonce) and its directory entry are forced to disk at once, with or without {@code sync}
 * (ruling R37): every later record depends on the nonce.
 *
 * <p>The file header carries a flag: "every record appended since the checkpoint this header points to was forced to
 * disk before the next one". It tells crash damage from bit rot (see "Recovery on open"). It is set when a session with
 * {@code sync} creates the file, checkpoints it or compacts it, that is, at the moments when everything in the file is
 * on disk and everything later will be; opening a file with {@code sync} does not set it, since records after the
 * checkpoint may stem from a session without. A session without {@code sync} rewrites and forces the header without the
 * flag before its first unforced append. A session in which a force of the file has failed takes the flag back in the
 * same way and does not set it again: the system may drop what it could not write and report success from the next
 * force on.
 *
 * <h2>Checkpoints</h2>
 *
 * <p>A CHECKPOINT record holds a copy of the whole chunk table, and the 64-byte file header points to the latest one,
 * so that {@link #open} reads that record and the records after it instead of the whole file. A checkpoint is written
 * by {@link #flush} and {@link #close} if records were appended since the last one, and automatically when the next
 * record would be the {@code checkpointEvery + 1}-th after it: just before that record, so that a failed checkpoint
 * fails that write cleanly ("the previous version stays current") instead of failing a write that is already stored.
 * The order is:
 *
 * <ol>
 *   <li>append the CHECKPOINT record;
 *   <li>force the file to disk, <em>even without {@code sync}</em>: the header must never point to a checkpoint, or
 *       through it to records, that a crash could still lose, or those slots would read as corrupt instead of rolling
 *       back. This costs one force per {@code checkpointEvery} appends;
 *   <li>rewrite the file header in place with the new {@code checkpointOffset};
 *   <li>force again if {@code sync} ({@link #flush} and {@link #close} force in any case), or if the header until now
 *       had the flag above and the new one does not.
 * </ol>
 *
 * <p>A crash at any point leaves the header pointing to the previous checkpoint (the new one is stepped over by the
 * scan that follows it), to the new one, or torn; a torn header fails its checksum and is handled as below. Records
 * that only a checkpoint refers to are still checked on every {@link #read}, so damage behind a checkpoint is found
 * when the chunk is read rather than when the file is opened.
 *
 * <h2>Recovery on open</h2>
 *
 * <p>A file shorter than the 64-byte header is accepted as empty only if its bytes are a prefix of the header this
 * container would write (a crash while the file was being created); it is rewritten by the first write. Otherwise the
 * header's checksum is checked before any of its fields:
 *
 * <ul>
 *   <li><b>Checksum fails</b> (a header rewrite torn by a crash, or damage): no field is trusted, not even the format
 *       version. If the file is exactly 64 bytes, the region is empty and the first write starts a new file. Otherwise
 *       the file is accepted only if it holds at least one intact record: only then is it a Strata region at all. A
 *       torn rewrite leaves the nonce as it was; if no record is intact with it, the nonce itself is damaged and is
 *       worked out from the records ({@link NonceRecovery}). The last intact checkpoint record of the file then stands
 *       in for the one the header pointed to: it was forced to disk after everything before it. Without any checkpoint
 *       every record is scanned from offset 64 (and damage among them is bit rot if the nonce was lost, since a crash
 *       does not do that). The region coordinates cannot be checked (they are known only from the header), so the file
 *       is taken to belong to the coordinates given to {@link #open}, and the next write or {@link #flush} writes a
 *       fresh header with them. If no record is intact, or records of several files are found and none right after
 *       the header, {@link #open} throws "corrupt header" and leaves the file untouched.
 *   <li><b>Checksum matches</b>: the magic must be right, the format version one this build reads (a newer one is
 *       rejected as "unsupported format version"), no unknown flag set and the region coordinates this container's.
 *       Then, if {@code checkpointOffset} points to a valid CHECKPOINT record (complete, both checksums matching, a
 *       table that decodes and refers only to records before it), the chunk table is taken from it and only the records
 *       after it are scanned. If it is 0, every record is scanned from offset 64.
 *   <li><b>Checksum matches, but the checkpoint is not there</b>: it was forced to disk before the header pointed to
 *       it, so no crash does that. A file that ends in front of it was cut short: it is refused, because nothing tells
 *       which chunks are missing. Otherwise every record is scanned from offset 64; if the tail (see below) starts in
 *       front of the checkpoint, records are missing, too, and the file is refused. If only the checkpoint is damaged,
 *       the region opens with a {@link #recoveryWarning}, and the first append writes a new one.
 * </ul>
 *
 * <p>Records are scanned by the rules of controller rulings R6 and R23. A record header is <em>valid</em> if all 32
 * bytes are in the file and its header checksum, magic, type, index (0..1023, or 0xFFFF for CHECKPOINT) and body
 * length are right; only then are its fields trusted. A record is <em>intact</em> if its header is valid, its body lies
 * entirely in the file and the body matches {@code bodyCrc}.
 *
 * <p>Where damage lies decides what it is. Everything before the checkpoint the file header points to was forced to
 * disk before the header pointed to it, so damage there is <em>bit rot</em>. What was appended after it (the whole file
 * when there is no checkpoint) depends on the header flag "appends forced". With it, each of those records was on disk
 * before the next one was begun: a crash can have interrupted only the last append, and damage in front of an intact
 * record is bit rot too. Without it, or if the header is damaged and the flag unknown, a power loss may leave holes
 * anywhere, in any order (page-cache writeback is not ordered): damage there is <em>crash damage</em> (ruling R23). At
 * position {@code p}, with {@code next = p + 32 + bodyLength}:
 *
 * <ol>
 *   <li>{@code p} is the end of the file: the scan is complete.
 *   <li><b>(a)</b> The header is not valid. Its length and slot cannot be trusted, so nothing after {@code p} can be
 *       located directly. If no intact record starts at any byte after {@code p}, {@code p} starts the <em>tail</em>.
 *       Otherwise, for bit rot, the bytes at {@code p} are corruption in front of real data, and cutting them off would
 *       lose chunks: {@link #open} throws {@link StrataFormatException} and leaves the file untouched ({@code
 *       strata-cli salvage} rescues the intact records of such a file). For crash
 *       damage the scan <em>resynchronises</em> at the next intact record and goes on there: the bytes in between are
 *       skipped. A hole may show stale disk blocks; a record image of another file (another region, or this region's
 *       file before a compaction, which writes a new file) is never intact here, since both record checksums are
 *       seeded with the file's nonce ({@link RecordCodec}, ruling R33). Records after the resync are applied in file
 *       order like any others; their timestamps (the wall clock) decide nothing (ruling R37).
 *   <li><b>(b)</b> The header is valid but the body runs past the end of the file: a torn append. {@code p} starts the
 *       tail.
 *   <li>The record is intact: it is applied and the scan goes on at {@code next}. A chunk record whose codec id is
 *       unknown is not damage: the file is refused with a {@link NewerFormatException}. CHECKPOINT records are stepped over.
 *   <li><b>(c)</b> The header is valid and the body complete, but the body checksum fails. The record is
 *       <em>pending</em> and the scan goes on at {@code next}, so that runs of such records can be judged together.
 *       If a later record is intact, every pending record before it is damage in the middle: crash damage is skipped;
 *       bit rot is a <em>corrupt record in the middle</em>, which becomes the latest record of its trusted slot, marked
 *       {@link ChunkEntry#corrupted() corrupted}: {@link #read} throws for that slot (never falling back to an older
 *       version, never reporting "no chunk") until a later write or delete replaces it. If the scan instead ends (end
 *       of file, rule (a) or rule (b)) while records are pending, the tail starts at the first pending record that may
 *       be crash damage: after a crash the trailing blocks of an unsynced burst can read back as zeros, the
 *       unacknowledged writes are lost and their slots roll back. Where every record was forced, only the last append
 *       can be torn: the pending records before it are corrupt.
 * </ol>
 *
 * <p>The tail is ignored, so each slot it touched keeps its previous version (or has no chunk, if the tail held its
 * only version), and it is physically truncated just before the next append. Skipped crash damage is ignored the same
 * way, so each slot whose record lay there rolls back too, but it stays in the file as garbage until compaction:
 * records after it are intact. {@link #skippedDamage} lists it and {@link #recoveryWarning} describes it for the log;
 * the next checkpoint settles the rollback ({@link #close} writes one). Records found corrupt are settled the same way
 * before the first append: a session that does not force its appends takes the flag back, and without it the next open
 * would skip them as crash damage.
 *
 * <p>Accepted limitations:
 *
 * <ul>
 *   <li>Damage to the last record of the file looks exactly like a torn append, so that slot rolls back. The same goes
 *       for a file that lost its end behind the checkpoint that the header points to: what was appended after a
 *       {@link #flush} and never followed by another checkpoint.
 *   <li>Without {@code sync}, bit rot of a record written after the last checkpoint looks exactly like crash damage, so
 *       that slot rolls back (logged) instead of reading as corrupt. Rollback still beats regeneration, which is what
 *       Paper does with a chunk whose read fails. The same goes for bit rot in the body of such a record followed only
 *       by damaged or torn ones.
 *   <li>Bit rot of a record header that the scan meets among records known to be forced makes the region refuse to open
 *       until it is repaired ({@code strata-cli salvage}, or a backup), rather than skipping or misattributing records:
 *       whose chunk it was cannot be told.
 *   <li>A file whose header checksum fails is attributed to the coordinates it was opened with.
 * </ul>
 *
 * <h2>Reading</h2>
 *
 * <p>{@link #read} re-reads the record and verifies its header and both checksums every time. Anything wrong is a
 * {@link StrataFormatException} if a second attempt finds it too, and the slot is marked corrupted from then on: the
 * record was intact when it was indexed (written by this container, found intact by the scan, or behind a checkpoint
 * that was forced to disk after it), so damage found later is corruption, not a torn append to roll back. {@code null}
 * means only that the slot has no version: never written, deleted, or written only by appends that recovery discarded
 * as tail.
 *
 * <h2>Read-only mode</h2>
 *
 * <p>{@link #openReadOnly} is for tools that must not change anything, such as {@code verify} and {@code stats} of the
 * CLI, and may look at a region that a server has open. It opens the channel with {@code READ} alone, so the file
 * cannot be written even by mistake, and it works on read-only media and without write permission. It does not delete
 * a {@code .compact.tmp} file (a running compaction needs it), and {@link #close} writes no checkpoint or header. The
 * recovery rules above apply unchanged to what is readable, but only in memory: a torn tail is ignored, not cut off,
 * and a header that fails its checksum is not rewritten. Everything that would write throws
 * {@link IllegalStateException}.
 *
 * <h2>Compaction</h2>
 *
 * <p>{@link #compact} copies the latest record of every slot that holds a chunk, and the tombstones the caller asks
 * for, into {@code <file>.compact.tmp}, a new file with a new nonce (each record verified with the old nonce and its
 * checksums computed anew with the new one), then a checkpoint and a header pointing to it; forces the copy to disk;
 * and replaces the region file with it by an atomic rename. Until the rename the region file is untouched, so a crash
 * or an error leaves the original (a leftover {@code .compact.tmp} is deleted by the next {@link #open}); after it, the
 * copy is complete and forced. Nothing is appended to the copy before the rename itself is on disk (the folder is
 * forced): otherwise a power loss could bring back the old file without those records. The in-memory index is then
 * rebuilt from the copy's checkpoint. If nothing is left to copy, the region file is deleted instead. Compaction
 * refuses to run while a slot is corrupted: it would drop the corruption marker, or the only readable older version of
 * that chunk.
 *
 * <h2>Threads and interrupts</h2>
 *
 * <p>All public methods are {@code synchronized}: a region is used by Paper's I/O thread and by plugin commands.
 * Interrupting a thread during file I/O closes the {@link FileChannel} under it ({@code ClosedByInterruptException});
 * that call fails, the interrupt status is kept, and the next call (from a thread that is not interrupted) opens the
 * file again and proceeds. A call that finds the channel closed under it is retried once on a new channel. If the file
 * opened again is another one (its nonce differs: another process compacted the region), the call fails and says so.
 * Only {@link #close} ends the container for good.
 */
public final class RegionContainer implements AutoCloseable {

    /** The file system operations that may fail in interesting ways; tests substitute them. */
    @FunctionalInterface
    interface ChannelFactory extends FolderSync.Opener {

        /** Puts {@code from} in the place of {@code to} in one step. */
        default void replace(Path from, Path to) throws IOException {
            Files.move(from, to, ATOMIC_MOVE, REPLACE_EXISTING);
        }
    }

    @FunctionalInterface
    private interface IoCall<T> {
        T call() throws IOException;
    }

    @FunctionalInterface
    private interface IoRun {
        void run() throws IOException;
    }

    private static final int SIDE = 32;
    private static final byte[] NO_BODY = new byte[0];
    private static final String COMPACT_TMP_SUFFIX = ".compact.tmp";
    /** How many places of skipped damage a warning names. */
    private static final int MAX_PLACES = 20;
    private static final String CHECKPOINT_DAMAGE = "the region's checkpoint records it as corrupt";

    /** The latest record of a slot: its public view, the body checksum in its header and, if unreadable, why. */
    private record Slot(ChunkEntry entry, int bodyCrc, @Nullable String damage) {}

    /**
     * Damaged bytes that {@link #open} skipped because they were written after the checkpoint the file header points
     * to (crash damage, ruling R23): {@code [offset, offset + bytes)}.
     */
    public record SkippedDamage(long offset, long bytes) {}

    private final Path file;
    private final int regionX;
    private final int regionZ;
    private final ContainerOptions options;
    /** {@link ContainerOptions#sync()}, or true since the first operation after {@link #forceWrites}. */
    private boolean sync;
    private volatile boolean forceAsked;
    /** Set by {@link #apply}: an intact record that only a newer version of Strata can read. */
    private @Nullable NewerFormatException newer;
    private final ChannelFactory channels;
    /** Opened by {@link #openReadOnly}: the file is never written, deleted from or truncated. */
    private final boolean readOnly;
    private final Slot[] slots = new Slot[CHUNKS];

    /** Null while there is no file. May be closed by an interrupt; {@link #call} then opens the file again. */
    private @Nullable FileChannel channel;
    /** Where the next record goes: the end of the last record that the index accounts for; 0 = no valid header. */
    private long end;
    /** Bytes beyond {@link #end} may exist on disk (torn tail, failed append) and must be cut before appending. */
    private boolean tailPending;
    /** Data was written without being forced to disk. */
    private boolean unsynced;
    /** Bytes of records that nothing points to any more; see {@link #garbageBytes}. */
    private long garbage;
    /** The checkpoint the file header points to, which is not garbage: its offset and size, or 0 and 0. */
    private long checkpointOffset;
    private long checkpointBytes;
    /** CHUNK and TOMBSTONE records after that checkpoint (after the header, without one). */
    private long sinceCheckpoint;
    /** Records were appended since the last checkpoint this container wrote (or since it was opened). */
    private boolean modified;
    /** The header on disk failed its checksum or may be torn: the next append or flush rewrites it. */
    private boolean headerStale;
    /** The file was created or replaced, and that is not known to be on disk yet: the next append sees to it first. */
    private boolean folderStale;
    /**
     * Every record appended since the checkpoint the header points to (or since the file was created) was forced to
     * disk before the next one: what the header flag says. False if that is not known.
     */
    private boolean appendsForced;
    /** The header on disk may carry that flag: an unforced append must wait until a header without it is forced. */
    private boolean flagOnDisk;
    private boolean closed;
    /**
     * The checkpoint that the header on disk points to is damaged: before anything is cut off or written over there,
     * the header must stop pointing to it. A crash would otherwise leave a pointer past the end of the file, or to a
     * record that may be the crash's.
     */
    private boolean pointerStale;
    /**
     * Whether {@link #checkpointOffset} is known to be on disk: not if it was found by a search, which finds what is in
     * the page cache, too. A header may name it only after a force.
     */
    private boolean checkpointForced = true;
    /** What the next open would judge anew, and differently: a checkpoint has to come before the first append. */
    private boolean unsettled;
    /**
     * A force of the file failed in this session: what it was to write may be missing on the disk although a later one
     * succeeds, so nothing is said to have been forced any more.
     */
    private boolean forceFailed;
    /** What was wrong with the file header that {@link #open} found, if it did not trust it; for the log. */
    private @Nullable String headerDamage;
    /** What was wrong with the checkpoint that the file header points to; for the log. */
    private @Nullable String checkpointDamage;
    /** That the file ends before its first record, without an intact header that says so; for the log. */
    private @Nullable String noRecords;
    /** What recovery on open skipped as crash damage; see {@link #skippedDamage}. */
    private final List<SkippedDamage> skipped = new ArrayList<>();
    /**
     * The file's nonce (ruling R33): every record checksum is seeded with it. 0 while there is no file (or no usable
     * header): the first append draws one.
     */
    private long nonce;

    private RegionContainer(Path file, int regionX, int regionZ, ContainerOptions options, ChannelFactory channels,
            boolean readOnly) {
        this.file = Objects.requireNonNull(file, "file");
        this.regionX = regionX;
        this.regionZ = regionZ;
        this.options = Objects.requireNonNull(options, "options");
        this.sync = options.sync();
        this.channels = Objects.requireNonNull(channels, "channels");
        this.readOnly = readOnly;
    }

    /**
     * Opens the region stored in {@code file}, recovering from an interrupted append or header rewrite if needed (see
     * the class description), and deletes a {@code .compact.tmp} file left behind by an interrupted compaction. A
     * missing file is an empty region and is not created until the first write.
     *
     * @throws StrataFormatException if the file is not a usable region file for these coordinates
     */
    public static RegionContainer open(Path file, int regionX, int regionZ, ContainerOptions opts) throws IOException {
        return open(file, regionX, regionZ, opts, FileChannel::open);
    }

    static RegionContainer open(Path file, int regionX, int regionZ, ContainerOptions opts, ChannelFactory channels)
            throws IOException {
        return open(file, regionX, regionZ, opts, channels, false);
    }

    /**
     * Opens the region for reading only, for tools that look at a region that may be in use (a running server, a
     * mounted backup, a file the caller may not write): the channel is opened with {@code READ} alone, and the file is
     * never changed. In particular {@code open} leaves a {@code .compact.tmp} file of a compaction in progress alone,
     * and {@link #close} writes no checkpoint and no header.
     *
     * <p>Recovery (see the class description) still decides what is readable, but only in memory: a torn tail is
     * ignored and not cut off, a damaged header is not rewritten, and slots are reported as the same R6/R7 rules say.
     * {@link #write}, {@link #delete}, {@link #flush} and {@link #compact} throw {@link IllegalStateException}. A
     * missing file is an empty region, as with {@link #open}. The data may of course change under a reader while a
     * writer is active; what is read is always checked against its checksums.
     *
     * @throws StrataFormatException if the file is not a usable region file for these coordinates
     */
    public static RegionContainer openReadOnly(Path file, int regionX, int regionZ) throws IOException {
        return openReadOnly(file, regionX, regionZ, FileChannel::open);
    }

    static RegionContainer openReadOnly(Path file, int regionX, int regionZ, ChannelFactory channels)
            throws IOException {
        return open(file, regionX, regionZ, ContainerOptions.DEFAULT, channels, true);
    }

    private static RegionContainer open(Path file, int regionX, int regionZ, ContainerOptions opts,
            ChannelFactory channels, boolean readOnly) throws IOException {
        RegionContainer container = new RegionContainer(file, regionX, regionZ, opts, channels, readOnly);
        try {
            if (!readOnly) {
                // Only a compaction that never reached its rename leaves this: the region file is still the original.
                Files.deleteIfExists(compactTmp(file));
            }
            container.load();
        } catch (Throwable t) {
            RecordIo.closeQuietly(container.channel, t);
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
     * @return null only if the slot has no version: never written, deleted, or its only versions were in a discarded
     *     tail
     * @throws StrataFormatException if the record is corrupt, or is not on disk as the index describes it; the slot
     *     is then marked corrupted
     */
    public synchronized @Nullable EncodedChunk read(int localX, int localZ) throws IOException {
        int index = index(localX, localZ);
        return call(() -> readSlot(index));
    }

    /**
     * Appends {@code chunk} as the new version of the slot (after a checkpoint, if one is due). On failure the
     * previous version stays current.
     */
    public synchronized void write(int localX, int localZ, EncodedChunk chunk, int timestampSec) throws IOException {
        requireWritable();
        int index = index(localX, localZ);
        Objects.requireNonNull(chunk, "chunk");
        byte[] body = chunk.body();
        byte[] header = RecordCodec.encodeRecordHeader(nonceForAppend(),
                RecordType.CHUNK, chunk.codec().id(), index, chunk.dictId(), timestampSec, chunk.rawLength(), body);
        run(() -> appendSlotRecord(index, header, body, offset -> new ChunkEntry(
                index, false, chunk.codec(), chunk.dictId(), chunk.rawLength(), offset, body.length, timestampSec,
                false)));
    }

    /**
     * Appends a tombstone (after a checkpoint, if one is due): the slot reads as deleted from now on. On failure the
     * previous version stays current.
     */
    public synchronized void delete(int localX, int localZ, int timestampSec) throws IOException {
        requireWritable();
        int index = index(localX, localZ);
        byte[] header = RecordCodec.encodeRecordHeader(nonceForAppend(), RecordType.TOMBSTONE, 0, index, 0,
                timestampSec, 0, NO_BODY);
        run(() -> appendSlotRecord(index, header, NO_BODY,
                offset -> new ChunkEntry(index, true, null, 0, 0, offset, 0, timestampSec, false)));
    }

    /**
     * Writes a checkpoint if records were appended since the last one (or the header must be rewritten), and forces
     * every completed write to disk.
     */
    public synchronized void flush() throws IOException {
        requireWritable();
        run(this::checkpointAndForce);
    }

    /** Does what {@link #flush} does and closes the file, even if that fails. Idempotent. */
    @Override
    public synchronized void close() throws IOException {
        if (closed) {
            return;
        }
        if (readOnly) {
            release(null); // nothing to write: a read-only container never changes its file
            return;
        }
        try {
            run(this::checkpointAndForce);
        } catch (Throwable t) {
            release(t);
            throw t;
        }
        release(null);
    }

    /**
     * The damage that recovery on open skipped as crash damage (see "Recovery on open" in the class description), in
     * file order; empty if there was none. Every slot whose record lay there kept its previous version.
     */
    public synchronized List<SkippedDamage> skippedDamage() {
        return List.copyOf(skipped);
    }

    /**
     * A message for the operator if opening the file found a damaged or incomplete file header or a damaged checkpoint,
     * or skipped crash damage (see {@link #skippedDamage}): it names the file, what was found or skipped, where, and
     * what it means for the chunks. Callers log it as a warning.
     */
    public synchronized Optional<String> recoveryWarning() {
        List<String> warnings = new ArrayList<>();
        if (noRecords != null) {
            warnings.add(file + ": " + noRecords);
        }
        if (headerDamage != null) {
            warnings.add(file + ": the file header " + headerDamage + "; the region was read from its records, and the"
                    + " next write rewrites the header");
        }
        if (checkpointDamage != null) {
            warnings.add(file + ": " + checkpointDamage + "; the region was read from its records. If the damage goes"
                    + " on after the checkpoint, a chunk written after it reads as its version before (or as missing,"
                    + " if it had none)");
        }
        if (!skipped.isEmpty()) {
            warnings.add(skippedWarning());
        }
        return warnings.isEmpty() ? Optional.empty() : Optional.of(String.join("; ", warnings));
    }

    private String skippedWarning() {
        long bytes = skipped.stream().mapToLong(SkippedDamage::bytes).sum();
        String places = String.join(", ", skipped.stream()
                .limit(MAX_PLACES)
                .map(d -> d.offset() + " (" + d.bytes() + " bytes)")
                .toList()) + (skipped.size() > MAX_PLACES ? " and more" : "");
        return file + ": skipped " + skipped.size() + " damaged record(s) or unreadable range(s) after the"
                + " region's last checkpoint, at offset(s) " + places + ", most likely left by a crash or power loss."
                + " The records there are lost: a chunk whose newest version was among them reads as the version"
                + " before it (or as missing, if it had none). The " + bytes + " bytes stay in the file until it is"
                + " compacted";
    }

    /**
     * Every append that is called from now on is forced to disk before it returns, as with
     * {@link ContainerOptions#sync()}. Does not wait for an operation that is under way.
     */
    public void forceWrites() {
        forceAsked = true;
    }

    /** Logical size of the file: up to the end of the last record in the index; 0 while there is no file. */
    public synchronized long fileBytes() {
        ensureOpen();
        return end;
    }

    /**
     * Bytes taken by records that are no longer the latest of their slot, and by checkpoint records other than the one
     * the file header points to.
     */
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

    /**
     * Whether {@link #compact} is due: {@code garbageBytes() >= compactMinGarbageBytes} and
     * {@code garbageBytes() >= compactGarbageRatio * fileBytes()}. Never without any garbage, while a slot is corrupted
     * (compaction refuses then) or while there is no file.
     */
    public synchronized boolean needsCompaction() {
        return needsCompaction(options.compactMinGarbageBytes());
    }

    /** Like {@link #needsCompaction()}, but with another minimum of garbage, in bytes. */
    public synchronized boolean needsCompaction(long minGarbageBytes) {
        ensureOpen();
        if (garbage == 0 || end == 0 || hasCorruptedSlot()) {
            return false;
        }
        return garbage >= minGarbageBytes && garbage >= options.compactGarbageRatio() * end;
    }

    /**
     * Rewrites the file without garbage (see the class description). Afterwards {@link #garbageBytes()} is 0; if no
     * chunk and no kept tombstone is left, the file is deleted.
     *
     * @param keepTombstone called with the index of each slot whose latest record is a tombstone: whether to keep it
     *     (a tombstone is needed while another source, such as an {@code .mca} file, still has that chunk)
     * @throws StrataFormatException if a slot is corrupted ("region has corrupted records; refusing to compact"), or a
     *     record turns out to be damaged while it is copied (the slot is then marked corrupted); the file is unchanged
     */
    public synchronized void compact(IntPredicate keepTombstone) throws IOException {
        Objects.requireNonNull(keepTombstone, "keepTombstone");
        requireWritable();
        run(() -> compactNow(keepTombstone));
    }

    // --- Opening -------------------------------------------------------------------------------------------------

    private void load() throws IOException {
        if (Files.notExists(file)) {
            return;
        }
        FileChannel ch = openChannel();
        channel = ch;
        long size = ch.size();
        if (size < FILE_HEADER_BYTES) {
            acceptPartialHeader(ch, (int) size);
            return;
        }
        byte[] headerBytes = new byte[FILE_HEADER_BYTES];
        readFully(ch, headerBytes, 0);
        FileHeader header;
        try {
            header = RecordCodec.decodeFileHeader(headerBytes);
        } catch (StrataFormatException e) {
            throw new StrataFormatException(file + ": " + e.getMessage(), e);
        }
        if (header == null) {
            loadWithDamagedHeader(ch, size, headerBytes);
            return;
        }
        if (header.regionX() != regionX || header.regionZ() != regionZ) {
            throw new StrataFormatException(file + " holds region coordinates (" + header.regionX() + ", "
                    + header.regionZ() + "), expected (" + regionX + ", " + regionZ + ")");
        }
        // Once more: a server that has the region open may have appended the checkpoint since, and then the header.
        size = ch.size();
        nonce = header.nonce();
        appendsForced = header.appendsForced();
        flagOnDisk = appendsForced;
        long pointer = header.checkpointOffset();
        if (pointer == 0) { // the whole file was written since
            scan(ch, FILE_HEADER_BYTES, size, appendsForced ? Long.MAX_VALUE : FILE_HEADER_BYTES);
        } else if (loadCheckpoint(ch, pointer, size)) {
            long start = checkpointOffset + checkpointBytes;
            // What was appended after the checkpoint may hold crash damage (R23), unless each append was forced.
            scan(ch, start, size, appendsForced ? Long.MAX_VALUE : start);
        } else {
            loadWithoutItsCheckpoint(ch, pointer, size);
        }
    }

    /**
     * The checkpoint that the intact header points to cannot be used. It was forced to disk, and everything before it,
     * before the header pointed to it: damage up to there is bit rot, what starts after it may be a crash's. And a file
     * of which nothing is left from some place before it on has lost records, of which nothing is known.
     */
    private void loadWithoutItsCheckpoint(FileChannel ch, long pointer, long size) throws IOException {
        if (pointer >= size) {
            throw RecordScanner.refusal(file, "the file ends at offset " + size + ", but its header points to a"
                    + " checkpoint at offset " + pointer + ": it was cut short, and what is missing");
        }
        RecordScanner.Result result = scan(ch, FILE_HEADER_BYTES, size,
                appendsForced ? Long.MAX_VALUE : Math.max(pointer, FILE_HEADER_BYTES) + 1);
        if (result.tail() && result.end() < pointer) {
            throw RecordScanner.refusal(file, "nothing is intact from offset " + result.end() + " to the end of the"
                    + " file, but its header points to a checkpoint at offset " + pointer + ": what was before that");
        }
        checkpointDamage = "the checkpoint at offset " + pointer + " that the file header points to is damaged (it was"
                + " on disk, so not by a crash)";
        pointerStale = true;
        unsettled = true;
        modified |= !readOnly; // the next checkpoint takes its place
    }

    /** A file shorter than its header: fine if a crash cut short its creation, corrupt otherwise. */
    private void acceptPartialHeader(FileChannel ch, int size) throws IOException {
        byte[] existing = new byte[size];
        readFully(ch, existing, 0);
        // The nonce (bytes 28..36) is random and the checksum (60..64) depends on it: only the rest can be compared.
        int fixed = Math.min(size, 28);
        boolean prefix = false;
        for (boolean forced : new boolean[] {false, true}) {
            byte[] expected = RecordCodec.encodeFileHeader(regionX, regionZ, 0, 1, forced);
            prefix |= Arrays.equals(existing, 0, fixed, expected, 0, fixed);
        }
        for (int i = 36; i < Math.min(size, 60) && prefix; i++) {
            prefix = existing[i] == 0;
        }
        if (!prefix) {
            throw new StrataFormatException(file + ": corrupt header: the file is only " + size
                    + " bytes long and is not the beginning of this region's header");
        }
        end = 0;
        tailPending = size > 0;
        noRecords = holdsNoRecords(size);
    }

    private static String holdsNoRecords(int size) {
        return "holds no chunk: it is only " + size + " bytes long, without an intact header. A crash or power loss"
                + " while the file was being created leaves that; so does a copy that was cut short";
    }

    /** The header failed its checksum: accepted only if the file holds no records or at least one intact record. */
    private void loadWithDamagedHeader(FileChannel ch, long size, byte[] headerBytes) throws IOException {
        if (size == FILE_HEADER_BYTES) {
            end = 0; // no records: the first write starts the file afresh
            tailPending = true;
            noRecords = holdsNoRecords(FILE_HEADER_BYTES);
            return;
        }
        // A header torn while it was rewritten still holds the nonce: every rewrite keeps it. If no record verifies
        // with it, those bytes are damaged themselves, which no crash does.
        nonce = RecordCodec.fileNonce(headerBytes);
        LastCheckpoint last = new LastCheckpoint();
        boolean nonceIntact = nonce != 0 && last.search(ch, size);
        if (!nonceIntact) {
            List<NonceRecovery.Candidate> candidates = NonceRecovery.candidates(ch, size);
            nonce = NonceRecovery.nonceOf(candidates, size);
            if (nonce == 0) {
                throw new StrataFormatException(file + ": corrupt header (checksum mismatch) and "
                        + (candidates.isEmpty()
                        ? "no intact record after it: not a Strata region file, or damaged beyond automatic repair (the"
                                + " file was not modified)"
                        : "too few intact records to tell which of them are this region's (the file was not modified;"
                                + " see 'strata-cli salvage')"));
            }
            last.search(ch, size);
        }
        headerStale = true;
        headerDamage = nonceIntact ? "failed its checksum" : "failed its checksum and its nonce was lost";
        // The last checkpoint was forced to disk after everything before it: it stands in for the one that the header
        // pointed to, and what it lists and the disk no longer has is damage, not a rollback.
        if (last.offset > 0 && loadCheckpoint(ch, last.offset, size)) {
            checkpointForced = false;
            long start = checkpointOffset + checkpointBytes;
            scan(ch, start, size, start);
        } else {
            scan(ch, FILE_HEADER_BYTES, size, nonceIntact ? FILE_HEADER_BYTES : Long.MAX_VALUE);
        }
    }

    /** Looks for the last intact checkpoint record of a file whose header cannot be trusted. Changes nothing. */
    private final class LastCheckpoint implements RecordScanner.Visitor {

        /** Its offset; 0 if there is none. */
        long offset;

        /** Whether the file holds any record that is intact with {@link #nonce}. */
        boolean search(FileChannel ch, long size) throws IOException {
            // Everything counts as crash damage here, so that no damage stops the search.
            return RecordScanner.scan(file, ch, FILE_HEADER_BYTES, size, FILE_HEADER_BYTES, nonce, this).intact() > 0;
        }

        @Override
        public void intact(RecordHeader h, long at) {
            if (h.type() == RecordType.CHECKPOINT) {
                offset = at;
            }
        }

        @Override
        public void corrupt(RecordHeader h, long at) {}

        @Override
        public void skipped(long at, long bytes) {}
    }

    /** Takes the chunk table from the checkpoint at {@code offset} if it is valid; false (nothing changed) if not. */
    private boolean loadCheckpoint(FileChannel ch, long offset, long size) throws IOException {
        if (offset < FILE_HEADER_BYTES) {
            return false;
        }
        byte[] header = new byte[RECORD_HEADER_BYTES];
        RecordHeader h = RecordIo.readValidHeader(ch, offset, size, header, nonce);
        if (h == null
                || h.type() != RecordType.CHECKPOINT
                || h.bodyLength() > CheckpointCodec.MAX_BODY_BYTES
                || h.recordBytes() > size - offset) {
            return false;
        }
        byte[] body = new byte[(int) h.bodyLength()];
        readFully(ch, body, offset + RECORD_HEADER_BYTES);
        if (RecordCodec.bodyCrc(nonce, body, 0, body.length) != h.bodyCrc()) {
            return false;
        }
        CheckpointCodec.Table table;
        try {
            table = CheckpointCodec.decode(h, body, offset);
        } catch (StrataFormatException e) {
            return false;
        }
        install(table, offset, h.recordBytes());
        return true;
    }

    /** Replaces the index with a checkpoint's table; that checkpoint is the one the file header points to. */
    private void install(CheckpointCodec.Table table, long offset, long bytes) {
        for (int i = 0; i < CHUNKS; i++) {
            ChunkEntry e = table.entries()[i];
            slots[i] = e == null ? null : new Slot(e, table.bodyCrcs()[i], e.corrupted() ? CHECKPOINT_DAMAGE : null);
        }
        garbage = table.garbageBytes();
        checkpointOffset = offset;
        checkpointBytes = bytes;
    }

    /**
     * Applies every record from {@code start} on by the rules in the class description, and sets the end. Damage at or
     * after {@code crashFrom} is crash damage (skipped), damage before it bit rot.
     */
    private RecordScanner.Result scan(FileChannel ch, long start, long size, long crashFrom) throws IOException {
        RecordScanner.Result result = RecordScanner.scan(file, ch, start, size, crashFrom, nonce,
                new RecordScanner.Visitor() {
            @Override
            public void intact(RecordHeader h, long offset) {
                apply(h, offset);
            }

            @Override
            public void corrupt(RecordHeader h, long offset) {
                applyCorrupt(h, offset, "body checksum mismatch");
                unsettled = true; // without the flag "appends forced", the next open would skip it as crash damage
            }

            @Override
            public void skipped(long offset, long bytes) {
                garbage += bytes; // belongs to no slot; compaction drops it
                skipped.add(new SkippedDamage(offset, bytes));
            }
        });
        if (newer != null) {
            throw newer; // before anything in the file could be changed
        }
        end = result.end();
        tailPending = result.tail();
        if (!skipped.isEmpty() && !readOnly) {
            modified = true; // the next checkpoint settles the rollback, and the next open no longer meets the damage
        }
        return result;
    }

    /** Applies an intact record found after the checkpoint (or anywhere, without one). */
    private void apply(RecordHeader h, long offset) {
        switch (h.type()) {
            case CHUNK -> {
                CodecId codec;
                try {
                    codec = CodecId.of(h.codec());
                } catch (StrataFormatException e) {
                    newer = new NewerFormatException(file + " was written by a newer version of Strata (chunk codec "
                            + h.codec() + " in the record at offset " + offset + "); update Strata");
                    return;
                }
                if (h.rawLength() < 0) {
                    applyCorrupt(h, offset, "raw length " + Integer.toUnsignedString(h.rawLength()) + " is too large");
                    return;
                }
                ChunkEntry entry = new ChunkEntry(h.index(), false, codec, h.dictId(), h.rawLength(), offset,
                        (int) h.bodyLength(), h.timestamp(), false);
                replace(h.index(), new Slot(entry, h.bodyCrc(), null));
                sinceCheckpoint++;
            }
            case TOMBSTONE -> {
                ChunkEntry entry = new ChunkEntry(
                        h.index(), true, null, 0, 0, offset, (int) h.bodyLength(), h.timestamp(), false);
                replace(h.index(), new Slot(entry, h.bodyCrc(), null));
                sinceCheckpoint++;
            }
            // Not the checkpoint the header points to (that one precedes the scanned part): only speeds up opening.
            case CHECKPOINT -> garbage += h.recordBytes();
        }
    }

    /** Records a corrupt record at its slot; its header is valid, so the slot and length are trusted. */
    private void applyCorrupt(RecordHeader h, long offset, @Nullable String damage) {
        if (h.type() == RecordType.CHECKPOINT) {
            garbage += h.recordBytes(); // belongs to no slot
            return;
        }
        ChunkEntry entry = new ChunkEntry(h.index(), false, null, 0, 0, offset, (int) h.bodyLength(), 0, true);
        replace(h.index(), new Slot(entry, h.bodyCrc(), damage == null ? "corrupt record" : damage));
        sinceCheckpoint++;
    }

    // --- Reading -------------------------------------------------------------------------------------------------

    private @Nullable EncodedChunk readSlot(int index) throws IOException {
        Slot slot = slots[index];
        if (slot == null || slot.entry().tombstone()) {
            return null;
        }
        ChunkEntry entry = slot.entry();
        String damage = slot.damage();
        if (damage != null) {
            throw corruptChunk(index, entry, damage);
        }
        byte[] body = new byte[entry.bodyLength()];
        damage = readRecord(index, slot, body);
        if (damage != null) {
            // Once more before the slot is condemned (the next checkpoint would make that permanent): one bad transfer
            // or a bit flipped in memory is not damage on disk.
            damage = readRecord(index, slot, body);
        }
        if (damage != null) {
            throw markCorrupt(index, damage);
        }
        return new EncodedChunk(Objects.requireNonNull(entry.codec()), entry.dictId(), entry.rawLength(), body);
    }

    /** Reads the record of a slot into {@code body} and checks it; returns what is wrong with it, or null. */
    private @Nullable String readRecord(int index, Slot slot, byte[] body) throws IOException {
        FileChannel ch = Objects.requireNonNull(channel, "a file with entries is open");
        ChunkEntry entry = slot.entry();
        byte[] header = new byte[RECORD_HEADER_BYTES];
        try {
            readFully(ch, header, entry.offset());
            readFully(ch, body, entry.offset() + RECORD_HEADER_BYTES);
        } catch (EOFException e) {
            return "the record extends past the end of the file";
        }
        String damage = RecordIo.headerMismatch(index, entry, slot.bodyCrc(), header, nonce);
        if (damage == null && RecordCodec.bodyCrc(nonce, body, 0, body.length) != slot.bodyCrc()) {
            damage = "body checksum mismatch";
        }
        return damage;
    }

    /**
     * Marks a slot whose record turned out to be damaged as corrupted (see "Reading" in the class description) and
     * returns the error to throw.
     */
    private StrataFormatException markCorrupt(int index, String damage) {
        Slot slot = Objects.requireNonNull(slots[index]);
        ChunkEntry e = slot.entry();
        ChunkEntry corrupted = new ChunkEntry(index, false, null, 0, 0, e.offset(), e.bodyLength(), 0, true);
        slots[index] = new Slot(corrupted, slot.bodyCrc(), damage);
        return corruptChunk(index, corrupted, damage);
    }

    // --- Writing -------------------------------------------------------------------------------------------------

    private void appendSlotRecord(int index, byte[] header, byte[] body, LongFunction<ChunkEntry> entryAt)
            throws IOException {
        if (sinceCheckpoint >= options.checkpointEvery() || unsettled) {
            writeCheckpoint();
        }
        long offset = append(header, body, sync);
        RecordHeader h = Objects.requireNonNull(RecordCodec.decodeRecordHeader(header, nonce), "own header is valid");
        replace(index, new Slot(entryAt.apply(offset), h.bodyCrc(), null));
        sinceCheckpoint++;
        modified = true;
    }

    private void checkpointAndForce() throws IOException {
        if (end > 0 && (modified || headerStale)) {
            writeCheckpoint();
        }
        FileChannel ch = channel;
        if (ch != null && unsynced) {
            force(ch, false);
        }
    }

    /** Appends a checkpoint of the current index and points the file header to it; see the class description. */
    private void writeCheckpoint() throws IOException {
        long garbageAfter = garbage + checkpointBytes; // the checkpoint the header points to now becomes garbage
        ChunkEntry[] entries = new ChunkEntry[CHUNKS];
        int[] bodyCrcs = new int[CHUNKS];
        for (int i = 0; i < CHUNKS; i++) {
            Slot slot = slots[i];
            if (slot != null) {
                entries[i] = slot.entry();
                bodyCrcs[i] = slot.bodyCrc();
            }
        }
        byte[] body = CheckpointCodec.encode(entries, bodyCrcs, garbageAfter);
        byte[] header = CheckpointCodec.recordHeader(body, nonce);
        long offset = append(header, body, true); // forced even without sync, and everything before it with it
        long bytes = header.length + body.length;
        garbage += bytes; // nothing points to it until the header does
        boolean before = appendsForced;
        appendsForced = forcesAppends(); // nothing was appended after it yet; this session forces what will be, or not
        try {
            writeFileHeader(offset);
        } catch (Throwable t) {
            // The old checkpoint stays the one that counts, and the flag speaks of what was appended since that one.
            appendsForced = before && !forceFailed;
            throw t;
        }
        garbage = garbageAfter;
        checkpointOffset = offset;
        checkpointBytes = bytes;
        checkpointForced = true;
        pointerStale = false;
        unsettled = false;
        sinceCheckpoint = 0;
        modified = false;
    }

    /** Whether this session forces every append before the next one, and every force has succeeded so far. */
    private boolean forcesAppends() {
        return sync && !forceFailed;
    }

    private void force(FileChannel ch, boolean metaData) throws IOException {
        try {
            ch.force(metaData);
        } catch (Throwable t) {
            // The system may drop what it could not write and report success from the next force on.
            forceFailed = true;
            appendsForced = false;
            throw t;
        }
        unsynced = false;
    }

    /** Rewrites the file header in place, pointing to the checkpoint at {@code checkpoint} (0 for none). */
    private void writeFileHeader(long checkpoint) throws IOException {
        FileChannel ch = Objects.requireNonNull(channel, "the file exists");
        headerStale = true; // until the rewrite has completed, the header on disk may be torn
        boolean clearsFlag = flagOnDisk && !appendsForced;
        flagOnDisk |= appendsForced;
        writeFully(ch, RecordCodec.encodeFileHeader(regionX, regionZ, checkpoint, nonce, appendsForced), 0);
        if (sync || clearsFlag || pointerStale) {
            force(ch, false);
            flagOnDisk = appendsForced;
        } else {
            unsynced = true;
        }
        headerStale = false;
    }

    /**
     * Writes one record at {@link #end} and forces it to disk if {@code force}; returns its offset. {@code end} moves
     * only if everything succeeded.
     */
    private long append(byte[] header, byte[] body, boolean force) throws IOException {
        appendsForced &= force || sync; // the header must stop saying so before an unforced append
        FileChannel ch = writableChannel();
        long offset = end;
        try {
            writeFully(ch, header, offset);
            writeFully(ch, body, offset + header.length);
            if (force) {
                force(ch, false);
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

    /** The channel, with the file created, its header written or repaired if needed, and any torn tail cut off. */
    private FileChannel writableChannel() throws IOException {
        FileChannel ch = channel;
        if (ch == null) {
            // CREATE_NEW: the file did not exist at open; never clobber one that appeared since.
            ch = channels.open(file, CREATE_NEW, READ, WRITE);
            channel = ch;
            folderStale = true;
        }
        try {
            if (pointerStale && end > 0) {
                writeFileHeader(0);
                pointerStale = false;
            }
            if (tailPending) {
                ch.truncate(end);
                tailPending = false;
            }
            if (end == 0) {
                // The header of a new file, with the nonce the records about to be appended were encoded with. It is
                // forced at once whatever sync says (R37): without it, a power loss before the first checkpoint could
                // lose the header (and so the nonce) while later records reached the disk, and no record could be
                // verified. One fsync (and one of the directory) per new region file.
                appendsForced = forcesAppends();
                flagOnDisk |= appendsForced;
                writeFully(ch, RecordCodec.encodeFileHeader(regionX, regionZ, 0, nonceForAppend(), appendsForced), 0);
                force(ch, true);
                flagOnDisk = appendsForced;
                forceFolderEntry();
                end = FILE_HEADER_BYTES;
                headerStale = false;
            } else {
                forceFolderEntry();
                if (headerStale || flagOnDisk && !appendsForced) {
                    if (!checkpointForced) {
                        force(ch, false);
                        checkpointForced = true;
                    }
                    writeFileHeader(checkpointOffset); // that checkpoint, if any, is valid and on disk
                }
            }
        } catch (Throwable t) {
            tailPending = true;
            throw t;
        }
        return ch;
    }

    /**
     * Makes sure that the folder's entry for the file is on disk: that the file exists, or that it is the compacted
     * copy. Otherwise a power loss could take away the file, or bring back the old one, with everything appended since.
     */
    private void forceFolderEntry() throws IOException {
        if (folderStale) {
            FolderSync.forceEntryOf(file, channels);
            folderStale = false;
        }
    }

    private void replace(int index, Slot slot) {
        Slot old = slots[index];
        if (old != null) {
            garbage += RECORD_HEADER_BYTES + old.entry().bodyLength();
        }
        slots[index] = slot;
    }

    // --- Compaction ----------------------------------------------------------------------------------------------

    private void compactNow(IntPredicate keepTombstone) throws IOException {
        refuseToCompactCorruptedSlots();
        FileChannel src = channel;
        if (src == null) {
            return; // no file
        }
        List<Compactor.Source> sources = IntStream.range(0, CHUNKS)
                .filter(i -> slots[i] != null && (!slots[i].entry().tombstone() || keepTombstone.test(i)))
                .mapToObj(i -> new Compactor.Source(i, slots[i].entry(), slots[i].bodyCrc()))
                .sorted(Comparator.comparingLong(source -> source.entry().offset())) // read the old file in order
                .toList();
        if (sources.isEmpty()) {
            deleteFile(src);
            return;
        }
        Path tmp = compactTmp(file);
        Compactor.Copy copy;
        try {
            copy = Compactor.write(channels, tmp, src, nonce, regionX, regionZ, forcesAppends(), sources);
        } catch (Compactor.DamagedRecord d) {
            String stopped = "; compaction stopped, the region file was not changed";
            try {
                readSlot(d.index()); // the second look that a read takes, too, before it condemns a slot
            } catch (StrataFormatException e) {
                e.addSuppressed(d);
                throw new StrataFormatException(e.getMessage() + stopped, e);
            }
            throw new IOException(file + ": " + d.getMessage() + ", but it was read back intact" + stopped, d);
        }
        try {
            src.close(); // a rename cannot replace an open file everywhere (Windows)
            channels.replace(tmp, file);
        } catch (Throwable t) {
            RecordIo.deleteQuietly(tmp, t);
            throw t; // the region file is unchanged; the closed channel is reopened by the next call
        }
        // The region file is the copy now: the index becomes the copy's checkpoint, the nonce the copy's.
        nonce = copy.nonce();
        install(copy.table(), copy.checkpointOffset(), copy.checkpointBytes());
        end = copy.checkpointOffset() + copy.checkpointBytes();
        sinceCheckpoint = 0;
        modified = false;
        headerStale = false;
        checkpointForced = true;
        pointerStale = false;
        unsettled = false;
        appendsForced = forcesAppends();
        flagOnDisk = appendsForced;
        tailPending = false;
        unsynced = false; // the copy was forced before the rename
        folderStale = true;
        channel = channels.open(file, READ, WRITE);
        forceFolderEntry();
    }

    private void refuseToCompactCorruptedSlots() throws StrataFormatException {
        if (!hasCorruptedSlot()) {
            return;
        }
        String chunks = String.join(", ", IntStream.range(0, CHUNKS)
                .filter(i -> slots[i] != null && slots[i].entry().corrupted())
                .mapToObj(i -> "(" + i % SIDE + ", " + i / SIDE + ")")
                .toList());
        throw new StrataFormatException(file + ": region has corrupted records; refusing to compact, which would drop"
                + " them or the only readable older versions of their chunks (corrupted chunks: " + chunks + ")");
    }

    /** Compaction kept nothing: the region file goes away and the region is empty, as if it had never been written. */
    private void deleteFile(FileChannel src) throws IOException {
        src.close(); // if the file cannot be deleted, the next call reopens it
        Files.delete(file);
        channel = null;
        Arrays.fill(slots, null);
        nonce = 0; // the next file gets a new one
        end = 0;
        garbage = 0;
        checkpointOffset = 0;
        checkpointBytes = 0;
        sinceCheckpoint = 0;
        modified = false;
        headerStale = false;
        checkpointForced = true;
        pointerStale = false;
        unsettled = false;
        appendsForced = false;
        flagOnDisk = false;
        folderStale = false;
        tailPending = false;
        unsynced = false;
        // If this fails, a power loss may bring the file back: with the same region, since it held nothing to keep.
        FolderSync.forceEntryOf(file, channels);
    }

    private boolean hasCorruptedSlot() {
        for (Slot slot : slots) {
            if (slot != null && slot.entry().corrupted()) {
                return true;
            }
        }
        return false;
    }

    // --- Channel lifecycle ---------------------------------------------------------------------------------------

    private void run(IoRun action) throws IOException {
        sync |= forceAsked; // here, so that it does not change in the middle of an operation
        call(() -> {
            action.run();
            return null;
        });
    }

    /**
     * Runs an operation that uses the file. A channel closed by an interrupt of an earlier caller is replaced first; if
     * the channel turns out to be closed during the operation, and this thread is not interrupted (its next I/O would
     * close the new channel too), the file is opened again and the operation retried once. The operations leave the
     * index unchanged when they fail, so the retry starts from a consistent state.
     */
    private <T> T call(IoCall<T> action) throws IOException {
        ensureOpen();
        FileChannel ch = channel;
        if (ch != null && !ch.isOpen()) {
            reopenChannel();
        }
        try {
            return action.call();
        } catch (ClosedChannelException e) {
            if (Thread.currentThread().isInterrupted()) {
                throw e; // ClosedByInterruptException: this call fails; the interrupt status is left set
            }
            try {
                reopenChannel();
            } catch (IOException reopen) {
                reopen.addSuppressed(e);
                throw reopen;
            }
            return action.call();
        }
    }

    private void reopenChannel() throws IOException {
        FileChannel old = channel;
        if (old == null) {
            return;
        }
        FileChannel fresh = openChannel();
        try {
            requireSameFile(fresh);
        } catch (Throwable t) {
            RecordIo.closeQuietly(fresh, t);
            throw t;
        }
        channel = fresh;
        try {
            old.close();
        } catch (IOException e) {
            // It is being replaced; nothing was pending on it that the new channel does not see.
        }
    }

    /**
     * The index describes the file that was open until now. Another process may have replaced it (a server compacting a
     * region that a read-only tool looks at); every file has its own nonce, so the header tells.
     */
    private void requireSameFile(FileChannel ch) throws IOException {
        if (end == 0) {
            return; // nothing was read from the file yet, or it has no header
        }
        FileHeader header = null;
        if (ch.size() >= FILE_HEADER_BYTES) {
            byte[] bytes = new byte[FILE_HEADER_BYTES];
            readFully(ch, bytes, 0);
            header = RecordCodec.decodeFileHeader(bytes);
        }
        if (ch.size() < end || header != null && header.nonce() != nonce) {
            throw new IOException(file + " was replaced by another file while it was open; what was read from it before"
                    + " no longer applies (open it again)");
        }
    }

    private void release(@Nullable Throwable primary) throws IOException {
        closed = true;
        FileChannel ch = channel;
        channel = null;
        if (ch == null) {
            return;
        }
        if (primary == null) {
            ch.close();
        } else {
            RecordIo.closeQuietly(ch, primary);
        }
    }

    // --- Helpers -------------------------------------------------------------------------------------------------

    static Path compactTmp(Path file) {
        return file.resolveSibling(file.getFileName() + COMPACT_TMP_SUFFIX);
    }

    /**
     * The nonce records are appended with: the file's, or a new one if no file (header) exists yet, which the header
     * written by the first append then carries.
     */
    private long nonceForAppend() {
        if (end == 0) {
            if (nonce == 0) {
                nonce = RecordCodec.newNonce();
            }
        }
        return nonce;
    }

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

    private void requireWritable() {
        if (readOnly) {
            throw new IllegalStateException("region container " + file + " was opened read-only");
        }
    }

    /** The region file's channel: read-only containers must not even be able to write. */
    private FileChannel openChannel() throws IOException {
        return readOnly ? channels.open(file, READ) : channels.open(file, READ, WRITE);
    }

    private StrataFormatException corruptChunk(int index, ChunkEntry entry, String why) {
        return new StrataFormatException(file + ": chunk (" + index % SIDE + ", " + index / SIDE + ") is corrupt: "
                + why + " (record at offset " + entry.offset() + ")");
    }

}
