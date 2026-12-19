package org.alex_melan.strata.plugin;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Objects;
import org.alex_melan.strata.format.StrataFormatException;
import org.alex_melan.strata.format.codec.ChunkCodec;
import org.alex_melan.strata.format.codec.DictionaryResolver;
import org.alex_melan.strata.format.codec.EncodedChunk;
import org.jspecify.annotations.Nullable;

/**
 * The NBT of one stored chunk, decoded on first use. {@link RegionBridge#openRead} only reads the record on Paper's I/O
 * thread; decoding (the CPU work) happens when Paper parses the stream in {@code finishRead}, on its compression pool.
 *
 * <p>A chunk that does not decode makes every read throw a {@link StrataFormatException} (never end-of-stream, which
 * would hand Paper a truncated chunk), and the failure is reported once to the listener so that the slot is
 * quarantined before it is overwritten. Closing the stream without reading it decodes nothing. Not thread-safe, like
 * any stream.
 */
final class LazyDecodingInputStream extends InputStream {

    /** Told about the outcome of decoding. */
    interface Listener {
        void decoded(int rawBytes, long nanos);

        void failed(StrataFormatException error);
    }

    private final String what;
    private final DictionaryResolver dictionaries;
    private final Listener listener;
    private @Nullable EncodedChunk chunk;
    private byte @Nullable [] data;
    private int position;
    private @Nullable StrataFormatException failure;
    private boolean closed;

    /**
     * @param what names the chunk in error messages, e.g. {@code region/r.0.0.strata chunk (1, 2)}
     */
    LazyDecodingInputStream(EncodedChunk chunk, DictionaryResolver dictionaries, String what, Listener listener) {
        this.chunk = Objects.requireNonNull(chunk, "chunk");
        this.dictionaries = Objects.requireNonNull(dictionaries, "dictionaries");
        this.what = Objects.requireNonNull(what, "what");
        this.listener = Objects.requireNonNull(listener, "listener");
    }

    private byte[] data() throws IOException {
        if (closed) {
            throw new IOException("stream closed");
        }
        if (failure != null) {
            throw new StrataFormatException(failure.getMessage(), failure);
        }
        byte[] d = data;
        if (d != null) {
            return d;
        }
        EncodedChunk encoded = Objects.requireNonNull(chunk);
        chunk = null;
        long start = System.nanoTime();
        try {
            d = ChunkCodec.decode(encoded, dictionaries);
        } catch (StrataFormatException | RuntimeException e) { // decode promises the former; never let the latter escape
            failure = new StrataFormatException(what + " does not decode: " + Quarantine.message(e), e);
            listener.failed(failure);
            throw failure;
        }
        data = d;
        listener.decoded(d.length, System.nanoTime() - start);
        return d;
    }

    @Override
    public int read() throws IOException {
        byte[] d = data();
        return position < d.length ? d[position++] & 0xFF : -1;
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
        Objects.checkFromIndexSize(off, len, b.length);
        byte[] d = data();
        if (len == 0) {
            return 0;
        }
        int n = Math.min(len, d.length - position);
        if (n <= 0) {
            return -1;
        }
        System.arraycopy(d, position, b, off, n);
        position += n;
        return n;
    }

    @Override
    public long skip(long n) throws IOException {
        byte[] d = data();
        long skipped = Math.max(0, Math.min(n, d.length - position));
        position += (int) skipped;
        return skipped;
    }

    @Override
    public int available() throws IOException {
        byte[] d = data();
        return d.length - position;
    }

    @Override
    public long transferTo(OutputStream out) throws IOException {
        byte[] d = data();
        int n = d.length - position;
        out.write(d, position, n);
        position = d.length;
        return n;
    }

    @Override
    public void close() {
        closed = true;
        chunk = null;
        data = null;
    }
}
