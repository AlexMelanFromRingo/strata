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

/**
 * A {@link RegionContainer.ChannelFactory} whose channels can be told to fail in the middle of writing: after
 * {@link #failNextWriteAfter(long)} the channels write that many more bytes for real (a torn write) and then throw an
 * {@link IOException}. The fault fires once and disarms itself.
 */
final class FaultyFileSystem implements RegionContainer.ChannelFactory {

    /** Bytes still allowed before the injected failure; negative when disarmed. */
    private long budget = -1;

    /** Arms the fault: the next writes, on any channel of this factory, get {@code bytes} through and then fail. */
    synchronized void failNextWriteAfter(long bytes) {
        if (bytes < 0) {
            throw new IllegalArgumentException("bytes must not be negative");
        }
        budget = bytes;
    }

    @Override
    public FileChannel open(Path p, OpenOption... o) throws IOException {
        return new FaultyChannel(FileChannel.open(p, o));
    }

    @FunctionalInterface
    private interface Sink {
        int write(ByteBuffer src) throws IOException;
    }

    /** Writes {@code src} through {@code sink}, or only part of it and then throws, if the fault is armed. */
    private synchronized int write(ByteBuffer src, Sink sink) throws IOException {
        if (budget < 0) {
            return sink.write(src);
        }
        if (budget == 0 && src.hasRemaining()) {
            budget = -1;
            throw new IOException("injected write failure");
        }
        int allowed = (int) Math.min(src.remaining(), budget);
        ByteBuffer part = src.slice(src.position(), allowed);
        int written = sink.write(part);
        src.position(src.position() + written);
        budget -= written;
        return written;
    }

    private final class FaultyChannel extends FileChannel {

        private final FileChannel delegate;

        FaultyChannel(FileChannel delegate) {
            this.delegate = delegate;
        }

        @Override
        public int write(ByteBuffer src) throws IOException {
            return FaultyFileSystem.this.write(src, delegate::write);
        }

        @Override
        public int write(ByteBuffer src, long position) throws IOException {
            return FaultyFileSystem.this.write(src, part -> delegate.write(part, position));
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
            return delegate.read(dst);
        }

        @Override
        public long read(ByteBuffer[] dsts, int offset, int length) throws IOException {
            return delegate.read(dsts, offset, length);
        }

        @Override
        public int read(ByteBuffer dst, long position) throws IOException {
            return delegate.read(dst, position);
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
            delegate.force(metaData);
        }

        @Override
        public long transferTo(long position, long count, WritableByteChannel target) throws IOException {
            return delegate.transferTo(position, count, target);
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
