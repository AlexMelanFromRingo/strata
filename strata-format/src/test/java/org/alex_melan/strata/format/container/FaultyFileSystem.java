package org.alex_melan.strata.format.container;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.ReadableByteChannel;
import java.nio.channels.WritableByteChannel;
import java.nio.file.Files;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.IntPredicate;
import org.alex_melan.strata.format.testutil.TestFiles;

/**
 * A {@link RegionContainer.ChannelFactory} for tests: its channels count the bytes they read, log every write and
 * {@code force}, and can be told to fail:
 *
 * <ul>
 *   <li>{@link #failNextWriteAfter(long)}: the channels write that many more bytes for real (a torn write) and then
 *       throw an {@link IOException};
 *   <li>{@link #interruptNextWriteAfter(long)}: the same, but instead of throwing, the writing thread is interrupted
 *       and the write goes on, so that the real channel underneath closes itself and throws
 *       {@link java.nio.channels.ClosedByInterruptException} (what {@code Thread.interrupt()} does to a thread in
 *       the middle of file I/O). The wrapper channel itself stays open;
 *   <li>{@link #failNextWriteAt(long, int)}: the next write at exactly that file position writes that many bytes for
 *       real and then throws;
 *   <li>{@link #failForceAfter(int)}: a {@code force} of a file throws (what an I/O error during fsync looks like);
 *   <li>{@link #failFolderForce(int)}: that many forces of a folder throw;
 *   <li>{@link #failNextMove()}: the next replacement of a file by another throws and moves nothing;
 *   <li>{@link #failOpenAfter(int)}: a file cannot be opened.
 * </ul>
 *
 * Each fault fires once and disarms itself.
 *
 * <p>It also keeps a journal of what was done to a file since it was first opened here, from which
 * {@link #powerLossImage} builds what a power loss may leave on the disk: everything before the last {@code force}, and
 * any part of what came after it.
 */
final class FaultyFileSystem implements RegionContainer.ChannelFactory {

    /** Bytes still allowed before the injected fault; negative when disarmed. */
    private long budget = -1;
    /** Interrupt instead of throwing when the budget runs out. */
    private boolean interrupt;
    /** Position of a write that fails, and how many of its bytes get through first; negative when disarmed. */
    private long failAt = -1;
    private int failAtBytes;
    private long bytesRead;
    /** Forces that still succeed before one fails; negative when disarmed. */
    private int forcesBeforeFailure = -1;
    private int folderForceFailures;
    private boolean moveFails;
    /** Files that can still be opened before one cannot; negative when disarmed. */
    private int opensBeforeFailure = -1;
    private final List<String> events = new ArrayList<>();
    private final List<Op> journal = new ArrayList<>();

    /** Something done to the file: bytes written at a position, a new length ({@code data} null) or a {@code force}. */
    private record Op(long position, byte[] data, long truncateTo) {

        static final Op FORCE = new Op(-1, null, -1);
    }

    /** Arms the fault: the next writes, on any channel of this factory, get {@code bytes} through and then fail. */
    synchronized void failNextWriteAfter(long bytes) {
        arm(bytes, false);
    }

    /** Arms the fault: the next writes get {@code bytes} through, then the writing thread is interrupted. */
    synchronized void interruptNextWriteAfter(long bytes) {
        arm(bytes, true);
    }

    /** Arms the fault: the next write at file position {@code position} throws without writing anything. */
    synchronized void failNextWriteAt(long position) {
        failNextWriteAt(position, 0);
    }

    /** Arms the fault: the next write at file position {@code position} writes {@code bytes} and then throws. */
    synchronized void failNextWriteAt(long position, int bytes) {
        failAt = position;
        failAtBytes = bytes;
    }

    /** Arms the fault: after {@code successes} more forces, one throws without forcing anything. */
    synchronized void failForceAfter(int successes) {
        forcesBeforeFailure = successes;
    }

    /** Arms the fault: the next {@code times} forces of a folder throw. */
    synchronized void failFolderForce(int times) {
        folderForceFailures = times;
    }

    synchronized void failNextMove() {
        moveFails = true;
    }

    /** Arms the fault: after {@code successes} more files were opened, one cannot be. */
    synchronized void failOpenAfter(int successes) {
        opensBeforeFailure = successes;
    }

    /** How many operations the journal holds; see {@link #powerLossImage}. */
    synchronized int journalSize() {
        return journal.size();
    }

    /** Makes {@link #powerLossImage} start from a file that exists already and is on the disk. */
    synchronized void startFrom(byte[] contents) {
        journal.add(new Op(0, contents.clone(), -1));
        journal.add(Op.FORCE);
    }

    /** How many of the first {@code upTo} operations are certainly on the disk: those before the last force. */
    synchronized int durable(int upTo) {
        for (int i = upTo - 1; i >= 0; i--) {
            if (journal.get(i) == Op.FORCE) {
                return i;
            }
        }
        return 0;
    }

    /**
     * The file (the only one opened through this factory) as a power loss right after the first {@code upTo} operations
     * of the journal may leave it: the operations before the last force are all there; of those after it, the ones
     * {@code lost} accepts (called with their positions in the journal) are not, and of the last of them that is a
     * write only the first {@code tornAt} bytes are (negative: all).
     */
    synchronized byte[] powerLossImage(int upTo, IntPredicate lost, int tornAt) {
        int durable = durable(upTo);
        byte[] file = new byte[0];
        for (int i = 0; i < upTo; i++) {
            Op op = journal.get(i);
            if (op == Op.FORCE || i >= durable && lost.test(i)) {
                continue;
            }
            byte[] data = op.data();
            if (data == null) {
                file = Arrays.copyOf(file, (int) op.truncateTo());
                continue;
            }
            int length = i == upTo - 1 && tornAt >= 0 ? Math.min(tornAt, data.length) : data.length;
            file = Arrays.copyOf(file, Math.max(file.length, (int) op.position() + length));
            System.arraycopy(data, 0, file, (int) op.position(), length);
        }
        return file;
    }

    /** Bytes read through every channel of this factory so far. */
    synchronized long bytesRead() {
        return bytesRead;
    }

    /**
     * What was done so far, in order: writes ({@code "write <position> <length>"}), forces of a file ({@code "force"})
     * and of a folder ({@code "force folder"}), replacements ({@code "move"}).
     */
    synchronized List<String> events() {
        return List.copyOf(events);
    }

    synchronized void clearEvents() {
        events.clear();
    }

    private void arm(long bytes, boolean interruptInstead) {
        if (bytes < 0) {
            throw new IllegalArgumentException("bytes must not be negative");
        }
        budget = bytes;
        interrupt = interruptInstead;
    }

    @Override
    public FileChannel open(Path p, OpenOption... o) throws IOException {
        boolean folder = Files.isDirectory(p);
        if (!folder) {
            synchronized (this) {
                if (opensBeforeFailure == 0) {
                    opensBeforeFailure = -1;
                    throw new IOException("injected failure to open " + p);
                }
                opensBeforeFailure -= opensBeforeFailure > 0 ? 1 : 0;
            }
        }
        return new FaultyChannel(folder ? TestFiles.openFolder(p, o) : FileChannel.open(p, o), folder);
    }

    @Override
    public synchronized void replace(Path from, Path to) throws IOException {
        if (moveFails) {
            moveFails = false;
            throw new IOException("injected failure to move " + from);
        }
        RegionContainer.ChannelFactory.super.replace(from, to);
        events.add("move");
    }

    private synchronized void forceFolder(FileChannel folder) throws IOException {
        if (folderForceFailures > 0) {
            folderForceFailures--;
            events.add("failed force folder");
            throw new IOException("Input/output error");
        }
        folder.force(true);
        events.add("force folder");
    }

    @FunctionalInterface
    private interface Sink {
        int write(ByteBuffer src) throws IOException;
    }

    /** Writes {@code src} through {@code sink}, or only part of it and then fails, if a fault is armed. */
    private synchronized int write(ByteBuffer src, long position, Sink sink) throws IOException {
        events.add("write " + position + " " + src.remaining());
        if (failAt >= 0 && position == failAt) {
            failAt = -1;
            if (failAtBytes > 0) {
                sink.write(src.slice(src.position(), Math.min(failAtBytes, src.remaining())));
            }
            throw new IOException("injected write failure at " + position);
        }
        if (budget < 0) {
            return sink.write(src);
        }
        if (budget == 0 && src.hasRemaining()) {
            budget = -1;
            if (interrupt) {
                Thread.currentThread().interrupt();
                return sink.write(src); // the real channel sees the interrupt, closes and throws
            }
            throw new IOException("injected write failure");
        }
        int allowed = (int) Math.min(src.remaining(), budget);
        ByteBuffer part = src.slice(src.position(), allowed);
        int written = sink.write(part);
        src.position(src.position() + written);
        budget -= written;
        return written;
    }

    private synchronized int counted(int n) {
        if (n > 0) {
            bytesRead += n;
        }
        return n;
    }

    private synchronized void beforeForce() throws IOException {
        if (forcesBeforeFailure == 0) {
            forcesBeforeFailure = -1;
            events.add("failed force");
            throw new IOException("injected force failure");
        }
        if (forcesBeforeFailure > 0) {
            forcesBeforeFailure--;
        }
    }

    private synchronized void forced() {
        events.add("force");
        journal.add(Op.FORCE);
    }

    /** Writes {@code src} at {@code position} for real and notes what got through in the journal. */
    private synchronized int journaled(FileChannel ch, ByteBuffer src, long position) throws IOException {
        ByteBuffer copy = src.duplicate();
        int n = ch.write(src, position);
        byte[] data = new byte[n];
        copy.get(data);
        journal.add(new Op(position, data, -1));
        return n;
    }

    private synchronized void truncated(long size) {
        journal.add(new Op(-1, null, size));
    }

    private final class FaultyChannel extends FileChannel {

        private final FileChannel delegate;
        private final boolean folder;

        FaultyChannel(FileChannel delegate, boolean folder) {
            this.delegate = delegate;
            this.folder = folder;
        }

        @Override
        public int write(ByteBuffer src) throws IOException {
            return FaultyFileSystem.this.write(src, -1, delegate::write);
        }

        @Override
        public int write(ByteBuffer src, long position) throws IOException {
            return FaultyFileSystem.this.write(src, position, part -> journaled(delegate, part, position));
        }

        @Override
        public long write(ByteBuffer[] srcs, int offset, int length) throws IOException {
            long total = 0;
            for (int i = offset; i < offset + length; i++) {
                while (srcs[i].hasRemaining()) {
                    total += write(srcs[i]);
                }
            }
            return total;
        }

        @Override
        public int read(ByteBuffer dst) throws IOException {
            return counted(delegate.read(dst));
        }

        @Override
        public long read(ByteBuffer[] dsts, int offset, int length) throws IOException {
            throw new UnsupportedOperationException("not used by RegionContainer");
        }

        @Override
        public int read(ByteBuffer dst, long position) throws IOException {
            return counted(delegate.read(dst, position));
        }

        @Override
        public long position() throws IOException {
            return delegate.position();
        }

        @Override
        public FileChannel position(long newPosition) throws IOException {
            delegate.position(newPosition);
            return this;
        }

        @Override
        public long size() throws IOException {
            return delegate.size();
        }

        @Override
        public FileChannel truncate(long size) throws IOException {
            boolean shorter = size < delegate.size();
            delegate.truncate(size);
            if (shorter) {
                truncated(size);
            }
            return this;
        }

        @Override
        public void force(boolean metaData) throws IOException {
            if (folder) {
                forceFolder(delegate);
                return;
            }
            beforeForce();
            delegate.force(metaData);
            forced();
        }

        @Override
        public long transferTo(long position, long count, WritableByteChannel target) throws IOException {
            throw new UnsupportedOperationException("not used by RegionContainer");
        }

        @Override
        public long transferFrom(ReadableByteChannel src, long position, long count) throws IOException {
            throw new UnsupportedOperationException("not used by RegionContainer");
        }

        @Override
        public MappedByteBuffer map(MapMode mode, long position, long size) throws IOException {
            throw new UnsupportedOperationException("not used by RegionContainer");
        }

        @Override
        public FileLock lock(long position, long size, boolean shared) throws IOException {
            return delegate.lock(position, size, shared);
        }

        @Override
        public FileLock tryLock(long position, long size, boolean shared) throws IOException {
            return delegate.tryLock(position, size, shared);
        }

        @Override
        protected void implCloseChannel() throws IOException {
            delegate.close();
        }
    }
}
