package org.alex_melan.strata.format.container;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.ReadableByteChannel;
import java.nio.channels.WritableByteChannel;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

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
 *       real and then throws.
 * </ul>
 *
 * Each fault fires once and disarms itself.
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
    private final List<String> events = new ArrayList<>();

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

    /** Bytes read through every channel of this factory so far. */
    synchronized long bytesRead() {
        return bytesRead;
    }

    /** Writes ({@code "write <position> <length>"}) and forces ({@code "force"}) so far, in order. */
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
        return new FaultyChannel(FileChannel.open(p, o));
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

    private synchronized void forced() {
        events.add("force");
    }

    private final class FaultyChannel extends FileChannel {

        private final FileChannel delegate;

        FaultyChannel(FileChannel delegate) {
            this.delegate = delegate;
        }

        @Override
        public int write(ByteBuffer src) throws IOException {
            return FaultyFileSystem.this.write(src, -1, delegate::write);
        }

        @Override
        public int write(ByteBuffer src, long position) throws IOException {
            return FaultyFileSystem.this.write(src, position, part -> delegate.write(part, position));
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
            delegate.truncate(size);
            return this;
        }

        @Override
        public void force(boolean metaData) throws IOException {
            forced();
            delegate.force(metaData);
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
