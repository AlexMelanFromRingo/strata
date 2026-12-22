package org.alex_melan.strata.plugin;

import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardOpenOption.CREATE_NEW;
import static java.nio.file.StandardOpenOption.READ;
import static java.nio.file.StandardOpenOption.WRITE;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.alex_melan.strata.format.MissingDictionaryException;
import org.alex_melan.strata.format.StorageType;
import org.alex_melan.strata.format.codec.CodecId;
import org.alex_melan.strata.format.container.ChunkEntry;
import org.jspecify.annotations.Nullable;

/**
 * Keeps undecodable chunk data of one world from being lost (controller ruling R8, spec 5).
 *
 * <p>Paper answers any failed chunk read by generating the chunk anew ("chunk data will be lost") and later saves the
 * new chunk over the old slot. So every slot whose stored data failed to come back is remembered here, per region file,
 * for as long as the server runs (it survives the region being closed and opened again), and before the first write or
 * delete of such a slot the {@link RegionBridge} copies its raw record into {@code <world>/strata/quarantine/} with
 * {@link #save}. If that copy fails the overwrite does not happen.
 *
 * <h2>State of a slot</h2>
 *
 * <pre>
 *   readable ──read fails (corrupt record, missing or damaged dictionary, codec error, I/O error)──► marked
 *   marked ──write/delete: raw record copied to quarantine (.rec + .txt)──► readable (the new data)
 *   marked ──write/delete: copy fails──► marked (nothing written, IOException)
 * </pre>
 *
 * <p>A slot is also quarantined on its first overwrite without any failed read when the container already knows its
 * record is corrupted, or when the record names a dictionary that cannot be loaded: those are detected from the record
 * itself, after a restart too. A mark is tied to the record that failed (codec, dictionary, lengths, timestamp, which
 * compaction does not change); if the slot was rewritten before the failure was reported, the mark is dropped with an
 * error in the log, since the failed version is no longer the slot's data.
 *
 * <p>For an {@code .mca} chunk that cannot be read in lazy mode only the fact is remembered: the {@code .mca} file
 * itself is the preserved copy, and {@link RegionBridge} never deletes it while it holds such a chunk.
 *
 * <p>With {@code on-corrupt-chunk: shutdown} the server is asked to stop on the first undecodable read of the world.
 * A chunk whose dictionary cannot be resolved ({@link MissingDictionaryException}) stops the server whatever the
 * setting (controller ruling R25): it is not damage to one chunk but to every chunk that uses the dictionary. Either
 * way the read has failed, so Paper generates the chunk anew and may save it while the server stops; the stored record
 * is then quarantined first, as always.
 */
final class Quarantine {

    /** Size of a record header in format version 1 (see {@link ChunkEntry#offset()}). */
    static final int RECORD_HEADER_BYTES = 32;

    /** The record that failed: the fields that identify it across compaction (its offset may change). */
    record Mark(@Nullable CodecId codec, int dictId, int rawLength, int bodyLength, int timestamp, String reason) {

        static Mark of(ChunkEntry entry, String reason) {
            return new Mark(entry.codec(), entry.dictId(), entry.rawLength(), entry.bodyLength(), entry.timestamp(),
                    reason);
        }

        boolean sameRecord(ChunkEntry entry) {
            return !entry.tombstone()
                    && codec == entry.codec()
                    && dictId == entry.dictId()
                    && rawLength == entry.rawLength()
                    && bodyLength == entry.bodyLength()
                    && timestamp == entry.timestamp();
        }
    }

    private final Path dir;
    private final CorruptChunkPolicy policy;
    private final ServerShutdown shutdown;
    private final WorldMetrics metrics;
    private final LongSupplier clock;
    private final Logger log;
    private final Map<Path, Map<Integer, Mark>> marks = new ConcurrentHashMap<>();
    private final Map<Path, Set<Integer>> unreadableMca = new ConcurrentHashMap<>();
    private final AtomicBoolean shutdownRequested = new AtomicBoolean();

    Quarantine(Path worldRoot, CorruptChunkPolicy policy, ServerShutdown shutdown, WorldMetrics metrics,
            LongSupplier clock, Logger log) {
        this.dir = worldRoot.resolve("strata").resolve("quarantine");
        this.policy = Objects.requireNonNull(policy, "policy");
        this.shutdown = Objects.requireNonNull(shutdown, "shutdown");
        this.metrics = Objects.requireNonNull(metrics, "metrics");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.log = Objects.requireNonNull(log, "log");
    }

    Path dir() {
        return dir;
    }

    // --- failures --------------------------------------------------------------------------------------------------

    /**
     * Stored data of a slot could not be delivered.
     *
     * @param entry the record that was read, if known (null: the container refused before naming one)
     * @param serverRead whether the server asked for it (the shutdown policy applies) or a command did
     */
    void readFailed(Path file, int index, @Nullable ChunkEntry entry, String where, IOException error,
            boolean serverRead) {
        if (entry != null && !entry.tombstone()) {
            marks.computeIfAbsent(file, f -> new ConcurrentHashMap<>()).put(index, Mark.of(entry, message(error)));
        }
        failed(where, error, serverRead);
    }

    /** Like {@link #readFailed}, but the slot was rewritten before the failure was known: nothing can be saved. */
    void readFailedAfterRewrite(String where, IOException error, boolean serverRead) {
        metrics.recordError();
        log.log(Level.SEVERE, where + " could not be read (" + message(error) + "), but the slot had already been"
                + " written again before the failure was known; the unreadable version could not be quarantined");
        applyPolicy(where, error, serverRead);
    }

    /**
     * A region file was written by a newer version of Strata: nothing in it can be read, or may be changed. Paper would
     * generate its chunks anew, so the server is stopped, once, whatever {@code on-corrupt-chunk} says.
     */
    void writtenByNewerVersion(Path file, IOException error) {
        metrics.recordError();
        log.log(Level.SEVERE, file + " cannot be opened: " + message(error));
        if (shutdownRequested.compareAndSet(false, true)) {
            shutdown.shutdown("Strata: " + file + " was written by a newer version of Strata (" + message(error)
                    + "). Its chunks would be generated anew, so the server is stopped. Nothing in the file was changed."
                    + " Install the newer version of Strata, then start the server again");
        }
    }

    /** A chunk of an {@code .mca} file (lazy mode) could not be read; the file must be kept. */
    void mcaReadFailed(Path mca, int index, String where, IOException error, boolean serverRead) {
        unreadableMca.computeIfAbsent(mca, f -> ConcurrentHashMap.newKeySet()).add(index);
        failed(where + " (in " + mca.getFileName() + ", which is kept so the original stays recoverable)", error,
                serverRead);
    }

    private void failed(String where, IOException error, boolean serverRead) {
        metrics.recordError();
        log.log(Level.SEVERE, where + " cannot be read: " + message(error) + ". If the server regenerates the"
                + " chunk, the stored data is copied to " + dir + " before it is replaced");
        applyPolicy(where, error, serverRead);
    }

    /**
     * Stops the server, once, for a failed read by the server: with {@code on-corrupt-chunk: shutdown}, and for a
     * dictionary that cannot be resolved whatever the setting (ruling R25: every chunk compressed with it would be
     * regenerated in turn, as players walk).
     */
    private void applyPolicy(String where, IOException error, boolean serverRead) {
        if (!serverRead) {
            return;
        }
        boolean missingDictionary = MissingDictionaryException.isCauseOf(error);
        if (!missingDictionary && policy != CorruptChunkPolicy.SHUTDOWN) {
            return;
        }
        if (!shutdownRequested.compareAndSet(false, true)) {
            return;
        }
        String meanwhile = "Paper has generated that chunk anew, and it may be saved while the server stops; the"
                + " stored data is then copied to " + dir + " first";
        if (missingDictionary) {
            shutdown.shutdown("Strata: " + where + " needs a dictionary or dense model that cannot be found"
                    + " or loaded (" + message(error) + "). Every chunk compressed with it would fail to read and be"
                    + " generated anew,"
                    + " so the server is stopped, whatever 'on-corrupt-chunk' says. " + meanwhile + ". Restore "
                    + dir.resolveSibling("dicts") + " from a backup, or use the Strata version that wrote the chunk (a"
                    + " dense model is part of its jar), then start the server again");
        } else {
            shutdown.shutdown("Strata: stored data of " + where + " cannot be read, and 'on-corrupt-chunk' is"
                    + " shutdown, so the server is stopped. " + meanwhile + ". Run 'strata-cli verify' on the world"
                    + " and restore the region from a backup ('strata-cli salvage <region file|world>' rescues the"
                    + " intact records of a region that does not open), or set 'on-corrupt-chunk: quarantine' to let"
                    + " the server go on and regenerate such chunks (the old data is then kept in " + dir + ")");
        }
    }

    @Nullable Mark mark(Path file, int index) {
        Map<Integer, Mark> byIndex = marks.get(file);
        return byIndex == null ? null : byIndex.get(index);
    }

    void clear(Path file, int index) {
        Map<Integer, Mark> byIndex = marks.get(file);
        if (byIndex != null) {
            byIndex.remove(index);
        }
    }

    boolean hasUnreadableMcaChunks(Path mca) {
        Set<Integer> indexes = unreadableMca.get(mca);
        return indexes != null && !indexes.isEmpty();
    }

    // --- saving ----------------------------------------------------------------------------------------------------

    /**
     * Copies the raw record of a slot ({@value #RECORD_HEADER_BYTES}-byte header and body, as on disk) to
     * {@code <type>-r.<x>.<z>-<index>-<epochSec>.rec} with a {@code .txt} that says why, both forced to disk, and logs
     * an error. Called by the bridge right before the slot is overwritten or deleted.
     *
     * <p>{@code strata-cli restore-quarantine} reads these files: the name of the {@code .rec} file and the lines
     * {@code file: <path>} and {@code codec: ..., written at: <instant>} of the {@code .txt} must stay as they are.
     *
     * @param action "overwrite" or "delete"
     * @return the {@code .rec} file
     * @throws IOException if the copy cannot be completed; the caller must then not touch the slot
     */
    Path save(Path strataFile, StorageType type, int regionX, int regionZ, int index, ChunkEntry entry, String reason,
            String action) throws IOException {
        long recordBytes = (long) RECORD_HEADER_BYTES + entry.bodyLength();
        byte[] record;
        long fileSize;
        try (FileChannel in = FileChannel.open(strataFile, READ)) {
            fileSize = in.size();
            long available = Math.max(0, Math.min(recordBytes, fileSize - entry.offset()));
            record = new byte[Math.toIntExact(available)];
            ByteBuffer buffer = ByteBuffer.wrap(record);
            while (buffer.hasRemaining()) {
                if (in.read(buffer, entry.offset() + buffer.position()) < 0) {
                    break;
                }
            }
        } catch (IOException | RuntimeException e) {
            throw new IOException("could not read the record of chunk " + chunk(index) + " in " + strataFile
                    + " to quarantine it; the slot was not changed: " + e.getMessage(), e);
        }
        long now = clock.getAsLong();
        String base = type.dirName() + "-r." + regionX + "." + regionZ + "-" + index + "-" + now;
        String text = """
                Strata quarantine: the stored data of one chunk could not be read and was about to be replaced.
                file: %s
                storage: %s
                chunk: local (%d, %d) in region r.%d.%d, index %d, world chunk (%d, %d)
                record: offset %d, %d bytes (32-byte header + %d-byte body)%s
                codec: %s, dictionary: %s, raw length: %d, written at: %s
                reason: %s
                quarantined: %s, before the %s of the slot
                The .rec file holds the raw container record exactly as it was on disk.
                """.formatted(strataFile.toAbsolutePath(), type.dirName(), index % 32, index / 32, regionX, regionZ,
                index, regionX * 32 + index % 32, regionZ * 32 + index / 32, entry.offset(), recordBytes,
                entry.bodyLength(),
                record.length < recordBytes ? " (the file ends after " + record.length + " of them)" : "",
                entry.corrupted() ? "unknown (corrupted record)" : String.valueOf(entry.codec()),
                entry.dictId() == 0 ? "none" : "0x%08x".formatted(entry.dictId()), entry.rawLength(),
                entry.timestamp() == 0 ? "unknown" : Instant.ofEpochSecond(Integer.toUnsignedLong(entry.timestamp())),
                reason, Instant.ofEpochSecond(now), action);
        Path rec;
        try {
            Files.createDirectories(dir);
            rec = writeUnique(base, ".rec", record);
            writeNew(rec.resolveSibling(rec.getFileName().toString().replaceFirst("\\.rec$", ".txt")),
                    text.getBytes(StandardCharsets.UTF_8));
            syncDirectory(dir);
        } catch (IOException | RuntimeException e) {
            throw new IOException("could not quarantine chunk " + chunk(index) + " of " + strataFile + " into " + dir
                    + " (" + e.getMessage() + "); the " + action + " was refused so the stored data stays", e);
        }
        metrics.recordQuarantined();
        log.log(Level.SEVERE, "Quarantined the unreadable chunk " + chunk(index) + " of " + strataFile + " to " + rec
                + " before its " + action + " (" + reason + ")");
        return rec;
    }

    /** Writes {@code <base>.rec}, or {@code <base>-2.rec} and so on if that name is taken. */
    private Path writeUnique(String base, String suffix, byte[] bytes) throws IOException {
        for (int n = 1; ; n++) {
            String name = n == 1 ? base : base + "-" + n;
            Path target = dir.resolve(name + suffix);
            if (Files.exists(target) || Files.exists(dir.resolve(name + ".txt"))) {
                continue;
            }
            try {
                writeNew(target, bytes);
                return target;
            } catch (FileAlreadyExistsException raced) {
                // taken in the meantime: next name
            }
        }
    }

    /** Creates {@code target} with {@code bytes}, forced to disk; never replaces an existing file, nor a .tmp file. */
    private static void writeNew(Path target, byte[] bytes) throws IOException {
        Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
        FileChannel created = FileChannel.open(tmp, CREATE_NEW, WRITE); // fails if another writer has it: it is not ours
        try {
            try (FileChannel out = created) {
                ByteBuffer buffer = ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) {
                    out.write(buffer);
                }
                out.force(true);
            }
            if (Files.exists(target)) {
                throw new FileAlreadyExistsException(target.toString());
            }
            Files.move(tmp, target, ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    /** Makes new directory entries durable. Best effort: some platforms cannot open a directory. */
    static void syncDirectory(Path dir) {
        try (FileChannel d = FileChannel.open(dir, READ)) {
            d.force(true);
        } catch (IOException | UnsupportedOperationException e) {
            // Not supported here; the files themselves are forced.
        }
    }

    private static String chunk(int index) {
        return "(" + index % 32 + ", " + index / 32 + ")";
    }

    static String message(Throwable error) {
        String m = error.getMessage();
        return m == null || m.isBlank() ? error.getClass().getSimpleName() : m;
    }
}
