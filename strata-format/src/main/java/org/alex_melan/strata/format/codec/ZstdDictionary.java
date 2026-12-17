package org.alex_melan.strata.format.codec;

import com.github.luben.zstd.Zstd;
import com.github.luben.zstd.ZstdDictCompress;
import com.github.luben.zstd.ZstdDictDecompress;
import java.util.concurrent.ConcurrentHashMap;

/**
 * An immutable zstd dictionary. Its {@linkplain #id() id} is read from the dictionary header, so a chunk can name the
 * dictionary it needs.
 *
 * <p>The native digested forms ({@link ZstdDictCompress} per compression level, {@link ZstdDictDecompress}) are built
 * on first use and cached; they are safe to share between threads, and so is this class.
 */
public final class ZstdDictionary {

    private final byte[] bytes;
    private final int id;
    private final ConcurrentHashMap<Integer, ZstdDictCompress> compressors = new ConcurrentHashMap<>();
    private volatile ZstdDictDecompress decompressor;

    /**
     * @param bytes a zstd dictionary in the standard format (as produced by the zstd trainer); copied
     * @throws IllegalArgumentException if the bytes carry no dictionary id (not a zstd dictionary, or id 0, which is
     *     reserved for "no dictionary" and could never be resolved when decoding)
     */
    public ZstdDictionary(byte[] bytes) {
        this.bytes = bytes.clone();
        this.id = (int) Zstd.getDictIdFromDict(this.bytes);
        if (id == 0) {
            throw new IllegalArgumentException("Not a zstd dictionary with an id (" + bytes.length + " bytes)");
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
        ZstdDictDecompress result = decompressor;
        if (result == null) {
            synchronized (this) {
                result = decompressor;
                if (result == null) {
                    result = new ZstdDictDecompress(bytes);
                    decompressor = result;
                }
            }
        }
        return result;
    }

    @Override
    public String toString() {
        return "ZstdDictionary[id=0x%08x, %d bytes]".formatted(id, bytes.length);
    }
}
