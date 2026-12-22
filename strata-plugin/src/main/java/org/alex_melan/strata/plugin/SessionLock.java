package org.alex_melan.strata.plugin;

import static java.nio.file.StandardOpenOption.WRITE;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import org.jspecify.annotations.Nullable;

/**
 * Whether a server holds a world, told by its {@code session.lock} (ruling R18). A server keeps an exclusive lock on
 * that file for as long as it has the world open (Paper's {@code DirectoryLock}: a {@code WRITE} channel and
 * {@code tryLock()}, taken in {@code Main} by {@code validateAndCreateAccess}, after the plugin bootstrappers).
 * Strata must not write the {@code level.dat} of a world that another server holds: that server rewrites the file on
 * every save, and a copy written in between would replace its newer one, or lift its guard.
 *
 * <p>Between the bootstrappers and that lock, {@code Main} runs {@code Bootstrap.bootStrap()}, the EULA check,
 * {@code Services.create} and (26.3) {@code JsonRpc.create}: Paper 26.3 {@code Main} lines 98 to 175, 26.1.2 lines 97
 * to 170, probably seconds. A server started on the world in that gap meets no lock and finds the guard lifted;
 * ruling T12-a accepts that gap.
 *
 * <p>{@link #probe} opens the file with {@code WRITE} (never creating it: a missing file means no server has opened the
 * world, the first start) and tries the same lock:
 *
 * <ul>
 *   <li>{@link State#FREE}: the lock is taken, and held until {@link #close()}, so that no server opens the world while
 *       the guard is written; then released, so that Paper can take it (see the gap above).
 *   <li>{@link State#HELD_ELSEWHERE}: another process holds it.
 *   <li>{@link State#HELD_IN_THIS_JVM}: a channel of this JVM holds it ({@code OverlappingFileLockException}). The
 *       probe's channel is then deliberately never closed: on Linux (POSIX record locks) closing <i>any</i> channel of
 *       the file in this JVM releases the holder's lock as well, which would let another server in.
 *   <li>{@link State#UNKNOWN}: the file cannot be opened or locked for another reason; not known to be free.
 * </ul>
 */
final class SessionLock implements AutoCloseable {

    static final String FILE = "session.lock";

    /**
     * Channels that must never be closed (a holder in this JVM): kept reachable, since the cleaner of an unreachable
     * channel would close its descriptor, and so drop the holder's lock, too.
     */
    private static final List<FileChannel> KEPT_OPEN = new CopyOnWriteArrayList<>();

    /** What the probe found. */
    enum State { ABSENT, FREE, HELD_IN_THIS_JVM, HELD_ELSEWHERE, UNKNOWN }

    private final Path file;
    private final State state;
    private final @Nullable String failure;
    private @Nullable FileChannel channel;
    private @Nullable FileLock lock;

    private SessionLock(Path file, State state, @Nullable String failure, @Nullable FileChannel channel,
            @Nullable FileLock lock) {
        this.file = file;
        this.state = state;
        this.failure = failure;
        this.channel = channel;
        this.lock = lock;
    }

    /** Probes {@code <worldRoot>/session.lock}; see the class description. Never throws. */
    static SessionLock probe(Path worldRoot) {
        Path file = Objects.requireNonNull(worldRoot, "worldRoot").resolve(FILE);
        FileChannel channel;
        try {
            channel = FileChannel.open(file, WRITE);
        } catch (NoSuchFileException e) {
            return new SessionLock(file, State.ABSENT, null, null, null);
        } catch (IOException | RuntimeException e) {
            return new SessionLock(file, State.UNKNOWN, e.toString(), null, null);
        }
        try {
            FileLock lock = channel.tryLock();
            if (lock != null) {
                return new SessionLock(file, State.FREE, null, channel, lock);
            }
            closeQuietly(channel);
            return new SessionLock(file, State.HELD_ELSEWHERE, null, null, null);
        } catch (OverlappingFileLockException e) {
            // Keep the channel open for good (see the class description): closing it would release the holder's lock.
            KEPT_OPEN.add(channel);
            return new SessionLock(file, State.HELD_IN_THIS_JVM, null, null, null);
        } catch (IOException | RuntimeException e) {
            closeQuietly(channel);
            return new SessionLock(file, State.UNKNOWN, e.toString(), null, null);
        }
    }

    State state() {
        return state;
    }

    /** Whether the world must be left alone: held by anyone, or not known to be free. */
    boolean inUse() {
        return state != State.ABSENT && state != State.FREE;
    }

    /** One line for the log: what was found, and where. */
    String describe() {
        return switch (state) {
            case ABSENT -> file + " does not exist";
            case FREE -> file + " is free";
            case HELD_IN_THIS_JVM -> file + " is locked by this Java process";
            case HELD_ELSEWHERE -> file + " is locked by another process";
            case UNKNOWN -> file + " cannot be checked (" + failure + ")";
        };
    }

    /** For a world that is {@link #inUse}: by whom, as a clause that follows the name of the world. */
    String describeUse() {
        return switch (state) {
            case HELD_IN_THIS_JVM -> "is already open in this Java process (" + describe() + ")";
            case UNKNOWN -> "may be in use by another process (" + describe() + ")";
            default -> "is in use by another process (" + describe() + ")";
        };
    }

    /** Releases the lock the probe took, if it took one. Idempotent. */
    @Override
    public void close() {
        FileLock held = lock;
        FileChannel open = channel;
        lock = null;
        channel = null;
        if (held != null) {
            try {
                held.release();
            } catch (IOException e) {
                // closing the channel releases it as well
            }
        }
        if (open != null) {
            closeQuietly(open);
        }
    }

    private static void closeQuietly(FileChannel channel) {
        try {
            channel.close();
        } catch (IOException e) {
            // nothing to do
        }
    }
}
