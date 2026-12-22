package org.alex_melan.strata.plugin;

import java.io.IOException;
import java.util.Arrays;
import java.util.Objects;
import java.util.Optional;
import org.alex_melan.strata.format.StorageType;
import org.alex_melan.strata.format.StrataFormatException;
import org.alex_melan.strata.format.codec.ChunkCodec;
import org.alex_melan.strata.format.codec.CodecId;
import org.alex_melan.strata.format.codec.DictionaryResolver;
import org.alex_melan.strata.format.codec.EncodedChunk;
import org.alex_melan.strata.format.codec.ZstdDictionary;
import org.jspecify.annotations.Nullable;

/**
 * Encodes the NBT of one storage type of one world: zstd at the configured level, with the world's default dictionary
 * for the type (resolved once, when the world's backend is created). Runs on Paper's compression pool (the adapter's
 * {@code RegionFileVersion}) or in {@link RegionBridge#openWrite}. Thread-safe.
 *
 * <p>Nothing it produces reaches the disk unless it is known to be lossless: with {@code verify-writes} every result is
 * decoded and compared with the input before it is returned (spec 6.4). Every failure is a
 * {@link StrataFormatException}, so the caller (Paper) treats it as a failed save and the region keeps the previous
 * version of the chunk.
 */
public final class ChunkEncoder {

    /** Paper's limit for the NBT of one chunk (spec 6.5); larger chunks are refused. */
    public static final int MAX_RAW_BYTES = 500 * 1024 * 1024;

    /** {@link #MAX_RAW_BYTES} for messages. */
    public static final String LIMIT = MAX_RAW_BYTES / (1024 * 1024) + " MiB";

    /** The compression step; tests replace it to simulate a broken codec. */
    @FunctionalInterface
    interface Codec {
        EncodedChunk encode(byte[] raw, int off, int len);
    }

    private final StorageType type;
    private final int level;
    private final @Nullable ZstdDictionary dictionary;
    private final boolean verifyWrites;
    private final WorldMetrics metrics;
    private final Codec codec;
    private final DictionaryResolver ownDictionary;

    ChunkEncoder(StorageType type, int level, @Nullable ZstdDictionary dictionary, boolean verifyWrites,
            WorldMetrics metrics) {
        this(type, level, dictionary, verifyWrites, metrics,
                (raw, off, len) -> ChunkCodec.encode(raw, off, len, CodecId.ZSTD, level, dictionary));
    }

    ChunkEncoder(StorageType type, int level, @Nullable ZstdDictionary dictionary, boolean verifyWrites,
            WorldMetrics metrics, Codec codec) {
        this.type = Objects.requireNonNull(type, "type");
        this.level = level;
        this.dictionary = dictionary;
        this.verifyWrites = verifyWrites;
        this.metrics = Objects.requireNonNull(metrics, "metrics");
        this.codec = Objects.requireNonNull(codec, "codec");
        // Verification decodes with exactly the dictionary that was used, never with a lookup that could differ.
        this.ownDictionary = id -> dictionary != null && id == dictionary.id() ? Optional.of(dictionary)
                : Optional.empty();
    }

    /**
     * Encodes {@code raw[off, off + len)}.
     *
     * @throws StrataFormatException if {@code len} exceeds {@link #MAX_RAW_BYTES} ("chunk exceeds 500 MiB", checked
     *     before anything else, so nothing that large is allocated), if the codec fails, or if {@code verify-writes}
     *     finds that the result does not decode to exactly the input ("verify-writes ...")
     * @throws IndexOutOfBoundsException if the range does not lie within {@code raw}
     */
    public EncodedChunk encode(byte[] raw, int off, int len) throws IOException {
        if (len > MAX_RAW_BYTES) {
            metrics.recordError();
            throw new StrataFormatException("chunk exceeds " + LIMIT + " (" + Integer.toUnsignedString(len)
                    + " bytes of " + type.dirName() + " NBT), Paper's limit for one chunk; it was not written and the"
                    + " region keeps its previous version");
        }
        Objects.checkFromIndexSize(off, len, raw.length);
        long start = System.nanoTime();
        EncodedChunk chunk;
        try {
            chunk = codec.encode(raw, off, len);
        } catch (RuntimeException e) { // ZstdException and anything else from native code: a failed save, not a crash
            metrics.recordError();
            throw new StrataFormatException("encoding " + len + " bytes of " + type.dirName() + " NBT failed: "
                    + e.getMessage(), e);
        }
        if (verifyWrites) {
            verify(raw, off, len, chunk);
        }
        metrics.recordEncode(System.nanoTime() - start);
        return chunk;
    }

    private void verify(byte[] raw, int off, int len, EncodedChunk chunk) throws StrataFormatException {
        byte[] decoded;
        try {
            decoded = ChunkCodec.decode(chunk, ownDictionary);
        } catch (StrataFormatException | RuntimeException e) {
            metrics.recordError();
            throw new StrataFormatException("verify-writes: the encoded " + type.dirName() + " chunk does not decode ("
                    + e.getMessage() + "); it was not written", e);
        }
        if (!Arrays.equals(decoded, 0, decoded.length, raw, off, off + len)) {
            metrics.recordError();
            throw new StrataFormatException("verify-writes mismatch: the encoded " + type.dirName() + " chunk decodes"
                    + " to " + decoded.length + " bytes that differ from the " + len + " bytes given; it was not"
                    + " written");
        }
    }

    public StorageType type() {
        return type;
    }

    public int level() {
        return level;
    }

    /** Id of the dictionary in use, 0 for none. */
    public int dictId() {
        return dictionary == null ? 0 : dictionary.id();
    }

    public boolean verifyWrites() {
        return verifyWrites;
    }
}
