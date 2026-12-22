package org.alex_melan.strata.format.codec;

import com.github.luben.zstd.Zstd;
import com.github.luben.zstd.ZstdDictCompress;
import com.github.luben.zstd.ZstdDictDecompress;
import java.util.concurrent.ConcurrentHashMap;
import org.alex_melan.strata.format.StrataFormatException;

/**
 * An immutable zstd dictionary. Its {@linkplain #id() id} is read from the dictionary header, so a chunk can name the
 * dictionary it needs.
 *
 * <p>Construction digests the dictionary for both directions, so an unusable dictionary (no id, damaged tables) fails
 * once, up front, instead of surfacing from a later {@code encode} or {@code decode}. An instance that exists is
 * always usable. The digested forms ({@link ZstdDictCompress} per compression level, {@link ZstdDictDecompress}) are
 * cached and safe to share between threads, and so is this class.
 *
 * <p>There is no {@code close}: any thread may be using the native forms at any time, so they are released (by
 * zstd-jni's finalizers) when nothing refers to the dictionary any more. A process has a handful of dictionaries, and
 * uses each with one or two levels.
 */
public final class ZstdDictionary {

    /** The level digested at construction to validate the dictionary; other levels are digested on first use. */
    private static final int VALIDATION_LEVEL = 3;

    private final byte[] bytes;
    private final int id;
    private final ZstdDictDecompress decompressor;
    private final ConcurrentHashMap<Integer, ZstdDictCompress> compressors = new ConcurrentHashMap<>();

    /**
     * Prefer {@link #fromBytes(byte[])} for bytes read from disk: it reports the problem as a checked
     * {@link StrataFormatException}.
     *
     * @param bytes a zstd dictionary in the standard format (as produced by the zstd trainer); copied
     * @throws IllegalArgumentException if the bytes are not a usable zstd dictionary: they carry no dictionary id (id 0
     *     is reserved for "no dictionary" and could never be resolved when decoding), or the dictionary body is
     *     damaged so zstd cannot digest it
     */
    public ZstdDictionary(byte[] bytes) {
        this.bytes = bytes.clone();
        this.id = (int) Zstd.getDictIdFromDict(this.bytes);
        if (id == 0) {
            throw new IllegalArgumentException("Not a zstd dictionary with an id (" + bytes.length + " bytes)");
        }
        ZstdDictDecompress decompress = null;
        try {
            decompress = new ZstdDictDecompress(this.bytes);
            compressors.put(VALIDATION_LEVEL, new ZstdDictCompress(this.bytes, VALIDATION_LEVEL));
        } catch (RuntimeException e) { // zstd-jni reports a refused dictionary as IllegalStateException
            if (decompress != null) {
                decompress.close();
            }
            throw new IllegalArgumentException(
                    "Unusable zstd dictionary 0x" + Integer.toHexString(id) + " (" + bytes.length + " bytes): "
                            + e.getMessage(),
                    e);
        }
        this.decompressor = decompress;
    }

    /**
     * Like the constructor, but for bytes that may be damaged (a dictionary file read from disk).
     *
     * @throws StrataFormatException if the bytes are not a usable zstd dictionary
     */
    public static ZstdDictionary fromBytes(byte[] bytes) throws StrataFormatException {
        try {
            return new ZstdDictionary(bytes);
        } catch (IllegalArgumentException e) {
            throw new StrataFormatException(e.getMessage(), e);
        }
    }

    /** The dictionary id from its header; never 0. Ids may exceed {@link Integer#MAX_VALUE} and then read negative. */
    public int id() {
        return id;
    }

    /** A copy of the dictionary bytes, e.g. to store them with the world. */
    public byte[] bytes() {
        return bytes.clone();
    }

    ZstdDictCompress compressor(int level) {
        return compressors.computeIfAbsent(level, l -> new ZstdDictCompress(bytes, l));
    }

    ZstdDictDecompress decompressor() {
        return decompressor;
    }

    @Override
    public String toString() {
        return "ZstdDictionary[id=0x%08x, %d bytes]".formatted(id, bytes.length);
    }
}
