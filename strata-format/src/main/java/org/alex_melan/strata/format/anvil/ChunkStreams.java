package org.alex_melan.strata.format.anvil;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.util.zip.DataFormatException;
import java.util.zip.GZIPInputStream;
import java.util.zip.Inflater;
import net.jpountz.lz4.LZ4BlockInputStream;
import net.jpountz.lz4.LZ4Factory;

/** Decompresses the chunk streams of a region file and of {@code .mcc} files. */
final class ChunkStreams {

    private ChunkStreams() {}

    static boolean isKnownVersion(int version) {
        return switch (version) {
            case AnvilFormat.VERSION_GZIP,
                    AnvilFormat.VERSION_ZLIB,
                    AnvilFormat.VERSION_NONE,
                    AnvilFormat.VERSION_LZ4,
                    AnvilFormat.VERSION_CUSTOM -> true;
            default -> false;
        };
    }

    /**
     * All of {@code stream} decompressed, or an exception: a short or damaged stream never gives partial bytes.
     *
     * @param version 1 gzip, 2 zlib, 3 none (the result is {@code stream} itself), 4 lz4
     * @param max more bytes than this are refused
     * @throws IOException if the stream is damaged, whatever the way it fails: the bytes are in memory
     */
    static byte[] decompress(int version, byte[] stream, int max) throws IOException {
        try {
            return switch (version) {
                case AnvilFormat.VERSION_NONE -> stream;
                case AnvilFormat.VERSION_ZLIB -> inflate(stream, max);
                case AnvilFormat.VERSION_GZIP -> readAll(new GZIPInputStream(new ByteArrayInputStream(stream)), max);
                case AnvilFormat.VERSION_LZ4 -> readAll(lz4(new ByteArrayInputStream(stream)), max);
                default -> throw new IOException("unsupported compression version " + version);
            };
        } catch (IOException | DataFormatException | RuntimeException e) {
            throw new IOException("compressed stream is corrupt (" + e + ")", e);
        }
    }

    /**
     * zlib with {@link Inflater} directly: an {@code InflaterInputStream} reports end-of-stream when the header asks
     * for a preset dictionary, which would turn a damaged chunk into silently empty data.
     */
    private static byte[] inflate(byte[] stream, int max) throws IOException, DataFormatException {
        Inflater inflater = new Inflater();
        try {
            inflater.setInput(stream);
            ByteArrayOutputStream out =
                    new ByteArrayOutputStream((int) Math.clamp(stream.length * 4L, 1024, 4 * 1024 * 1024));
            byte[] buffer = new byte[16 * 1024];
            while (!inflater.finished()) {
                int n = inflater.inflate(buffer);
                if (n > 0) {
                    if (n > max - out.size()) {
                        throw tooLarge(max);
                    }
                    out.write(buffer, 0, n);
                } else if (inflater.needsDictionary()) {
                    throw new IOException("stream asks for a preset dictionary");
                } else if (inflater.needsInput() && !inflater.finished()) { // an empty stream ends without any output
                    throw new EOFException("unexpected end of zlib stream");
                }
            }
            return out.toByteArray();
        } finally {
            inflater.end();
        }
    }

    private static byte[] readAll(InputStream source, int max) throws IOException {
        try (InputStream in = source) {
            byte[] raw = in.readNBytes(max + 1); // to the end, which also checks the stream's checksum
            if (raw.length > max) {
                throw tooLarge(max);
            }
            return raw;
        }
    }

    private static IOException tooLarge(int max) {
        return new IOException("it holds more than the limit of " + max + " bytes");
    }

    /**
     * The block stream vanilla writes with {@code LZ4BlockOutputStream}, decoded by the bounds-checking "safe"
     * decompressor (the "fast" one that the plain constructors use is deprecated: it trusts the data). A stream that
     * ends before its end-of-stream block is an {@link EOFException}.
     */
    private static InputStream lz4(InputStream source) {
        return LZ4BlockInputStream.newBuilder()
                .withDecompressor(LZ4Factory.fastestInstance().safeDecompressor())
                .build(source);
    }
}
