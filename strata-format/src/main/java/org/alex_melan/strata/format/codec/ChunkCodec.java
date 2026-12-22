package org.alex_melan.strata.format.codec;

import com.github.luben.zstd.Zstd;
import com.github.luben.zstd.ZstdCompressCtx;
import com.github.luben.zstd.ZstdDictDecompress;
import com.github.luben.zstd.ZstdException;
import java.io.UncheckedIOException;
import java.util.Arrays;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import org.alex_melan.strata.format.MissingDictionaryException;
import org.alex_melan.strata.format.StrataFormatException;
import org.alex_melan.strata.format.codec.dense.DenseCodec;
import org.alex_melan.strata.format.codec.dense.DenseModel;
import org.alex_melan.strata.format.codec.dense.DenseModels;
import org.alex_melan.strata.format.nbt.NbtEquality;
import org.jspecify.annotations.Nullable;

/**
 * Encodes chunk payloads (uncompressed NBT bytes) into {@link EncodedChunk}s and back. Lossless: decoding returns
 * exactly the bytes that were encoded, or fails with a {@link StrataFormatException}; it never returns partial,
 * empty or substitute data. Only {@link CodecId#DENSE} may return the keys of a compound in another order, with the
 * same content otherwise ({@link NbtEquality#semanticEquals}).
 *
 * <p>Zstd frames are written with a content checksum, and dense chunks with a checksum of the decoded bytes, so a
 * damaged body is always detected on decode instead of silently yielding different bytes. All methods are stateless
 * and thread-safe.
 */
public final class ChunkCodec {

    /**
     * The zstd level used unless one is configured ({@code zstd-level} in the plugin's {@code config.yml},
     * {@code strata-cli convert --level}): the highest level whose encoding of a chunk with the bundled dictionary takes
     * no longer than Paper's deflate (level 6) on the same chunks, p50 on one thread (spec 3, goal 4), with a margin
     * that also covers the decode of {@code verify-writes}. Measured in {@code docs/research/2026-12-stage1-results.md}
     * (Task 14): level 9 ties deflate-6 and would save only 0.3-0.4 % more.
     */
    public static final int DEFAULT_LEVEL = 8;

    /**
     * The longest chunk, 500 MiB: Paper's own limit. Nothing longer is encoded, and a longer or unknown length in a
     * chunk that is decoded is damage, or a forged file that is meant to exhaust the memory: nothing is allocated for
     * it.
     */
    public static final int MAX_RAW_LENGTH = 500 * 1024 * 1024;

    private ChunkCodec() {}

    /**
     * Encodes {@code raw[off, off + len)}.
     *
     * @param level zstd compression level, with a dictionary, too (it is digested once for each level that is used);
     *     ignored for {@link CodecId#RAW}
     * @param dict dictionary to compress with, or {@code null} for none; ignored for {@link CodecId#RAW}
     * @throws IndexOutOfBoundsException if the range does not lie within {@code raw}
     * @throws IllegalArgumentException if {@code len} exceeds {@link #MAX_RAW_LENGTH}, or for {@link CodecId#DENSE},
     *     which cannot take just any bytes: see {@link #encodeDense}
     */
    public static EncodedChunk encode(
            byte[] raw, int off, int len, CodecId codec, int level, @Nullable ZstdDictionary dict) {
        Objects.checkFromIndexSize(off, len, raw.length);
        requireEncodable(len);
        return switch (codec) {
            case RAW -> new EncodedChunk(CodecId.RAW, 0, len, Arrays.copyOfRange(raw, off, off + len));
            case ZSTD -> encodeZstd(raw, off, len, level, dict);
            case DENSE -> throw new IllegalArgumentException("the dense codec has its own method");
        };
    }

    /**
     * Encodes a chunk with {@link CodecId#DENSE} and the newest model: a fraction of the size of zstd, but many times
     * slower. The result has been decoded again and compared with {@code raw}.
     *
     * @param raw the uncompressed NBT of a chunk (of a {@code region} file)
     * @param worldSeed the seed of the world, if it is known: it explains the bedrock and where the deepslate begins. A
     *     wrong one does no harm
     * @return empty if the dense codec cannot represent the chunk
     * @throws StrataFormatException if this copy of Strata has no usable model
     * @throws IllegalStateException if the dense codec fails on this chunk or does not give it back: a bug. The chunk
     *     must stay as it is
     */
    public static Optional<EncodedChunk> encodeDense(byte[] raw, OptionalLong worldSeed) throws StrataFormatException {
        if (raw.length > MAX_RAW_LENGTH) {
            return Optional.empty();
        }
        DenseModel model = DenseModels.newest();
        byte[] body = DenseCodec.encode(raw, model, worldSeed.isPresent() ? worldSeed.getAsLong() : null);
        return Optional.ofNullable(body).map(b -> new EncodedChunk(CodecId.DENSE, model.id(), raw.length, b));
    }

    /**
     * The same chunk with {@link CodecId#DENSE}; empty if that would not make it smaller.
     *
     * @param chunk a chunk (of a {@code region} file) as it is stored
     * @throws StrataFormatException if {@code chunk} cannot be decoded (see {@link #decode}), or as
     *     {@link #encodeDense}
     * @throws IllegalStateException as {@link #encodeDense}
     */
    public static Optional<EncodedChunk> denser(EncodedChunk chunk, DictionaryResolver dicts, OptionalLong worldSeed)
            throws StrataFormatException {
        if (chunk.codec() == CodecId.DENSE) {
            return Optional.empty();
        }
        return encodeDense(decode(chunk, dicts), worldSeed)
                .filter(dense -> dense.body().length < chunk.body().length);
    }

    /**
     * Whether the dictionary or model that a stored chunk names can be loaded; true if it names none.
     *
     * @param codec the chunk's codec
     * @param dictId the id that the chunk names, as in {@link EncodedChunk#dictId()}
     */
    public static boolean canResolve(CodecId codec, int dictId, DictionaryResolver dicts) {
        try {
            return switch (codec) {
                case RAW -> true;
                case ZSTD -> dictId == 0 || dicts.resolve(dictId).isPresent();
                case DENSE -> DenseModels.byId(dictId).id() == dictId;
            };
        } catch (UncheckedIOException | IllegalArgumentException | StrataFormatException e) {
            return false;
        }
    }

    /**
     * Decodes a chunk back to its original bytes (a fresh array the caller may modify); see the class description for
     * what that means for {@link CodecId#DENSE}.
     *
     * @param dicts supplies the zstd dictionary named by {@code chunk.dictId()}; only consulted when there is one. An
     *     {@link UncheckedIOException} it throws (a dictionary that exists but cannot be loaded) is reported as a
     *     {@code StrataFormatException} whose cause is the underlying {@code IOException}
     * @throws StrataFormatException if the chunk is malformed or corrupt, or the decoded length differs from
     *     {@code chunk.rawLength()}; a {@link MissingDictionaryException} if the dictionary or model it names cannot be
     *     resolved (missing, unloadable, or the resolver returned another one)
     */
    public static byte[] decode(EncodedChunk chunk, DictionaryResolver dicts) throws StrataFormatException {
        return switch (chunk.codec()) {
            case RAW -> decodeRaw(chunk);
            case ZSTD -> decodeZstd(chunk, dicts);
            case DENSE -> decodeDense(chunk);
        };
    }

    static void requireEncodable(int len) {
        if (len > MAX_RAW_LENGTH) {
            throw new IllegalArgumentException("chunk of " + len + " bytes exceeds the limit of 500 MiB");
        }
    }

    private static EncodedChunk encodeZstd(byte[] raw, int off, int len, int level, @Nullable ZstdDictionary dict) {
        byte[] buffer = new byte[Math.toIntExact(Zstd.compressBound(len))];
        int written;
        try (ZstdCompressCtx ctx = new ZstdCompressCtx()) {
            ctx.setChecksum(true);
            if (dict == null) {
                ctx.setLevel(level);
            } else {
                ctx.loadDict(dict.compressor(level));
            }
            written = ctx.compressByteArray(buffer, 0, buffer.length, raw, off, len);
        }
        return new EncodedChunk(CodecId.ZSTD, dict == null ? 0 : dict.id(), len, Arrays.copyOf(buffer, written));
    }

    private static byte[] decodeRaw(EncodedChunk chunk) throws StrataFormatException {
        if (chunk.dictId() != 0) {
            throw new StrataFormatException(
                    "Raw chunk must not reference a dictionary (dictionary 0x" + hex(chunk.dictId()) + ")");
        }
        if (chunk.body().length != chunk.rawLength()) {
            throw new StrataFormatException("Raw chunk body has " + chunk.body().length
                    + " bytes but rawLength is " + chunk.rawLength());
        }
        return chunk.body().clone();
    }

    private static byte[] decodeDense(EncodedChunk chunk) throws StrataFormatException {
        if (chunk.rawLength() > MAX_RAW_LENGTH) {
            throw new StrataFormatException(
                    "Dense chunk of " + chunk.rawLength() + " bytes, more than the limit of 500 MiB");
        }
        return DenseCodec.decode(chunk.body(), chunk.rawLength(), DenseModels.byId(chunk.dictId()));
    }

    private static byte[] decodeZstd(EncodedChunk chunk, DictionaryResolver dicts) throws StrataFormatException {
        byte[] body = chunk.body();
        int rawLength = chunk.rawLength();
        int dictId = chunk.dictId();

        // Even an empty payload encodes to a frame of several bytes, so an empty body is always damage, and zstd-jni
        // would answer it with an ArrayIndexOutOfBoundsException instead of an error code.
        if (body.length == 0) {
            throw new StrataFormatException("Zstd chunk has an empty body");
        }

        ZstdDictDecompress dictionary = null;
        if (dictId != 0) {
            ZstdDictionary dict = resolveDictionary(dicts, dictId)
                    .orElseThrow(() -> new MissingDictionaryException(dictId,
                            "Missing zstd dictionary 0x" + hex(dictId) + " required to decode chunk"));
            if (dict.id() != dictId) {
                throw new MissingDictionaryException(dictId, "Resolver returned zstd dictionary 0x" + hex(dict.id())
                        + " where dictionary 0x" + hex(dictId) + " is required");
            }
            dictionary = dict.decompressor();
        }

        // Cheap header check before allocating rawLength bytes: a corrupt length must not cause a huge allocation.
        long frameSize = Zstd.getFrameContentSize(body, 0, body.length);
        if (frameSize < 0) { // the encoder always writes the size
            throw new StrataFormatException("Zstd frame is damaged: it does not name the size of its content");
        }
        if (frameSize != rawLength) {
            throw new StrataFormatException(
                    "Zstd frame holds " + frameSize + " bytes but rawLength is " + rawLength);
        }
        if (rawLength > MAX_RAW_LENGTH) {
            throw new StrataFormatException("Zstd frame holds " + frameSize + " bytes, more than the limit of 500 MiB");
        }

        byte[] out = new byte[rawLength];
        long decoded;
        try {
            decoded = dictionary == null
                    ? Zstd.decompressByteArray(out, 0, rawLength, body, 0, body.length)
                    : Zstd.decompressFastDict(out, 0, body, 0, body.length, dictionary);
        } catch (ZstdException e) {
            throw new StrataFormatException("Zstd decompression failed"
                    + (dictId != 0 ? " (dictionary 0x" + hex(dictId) + ")" : "") + ": " + e.getMessage(), e);
        }
        if (decoded != rawLength) {
            throw new StrataFormatException("Zstd frame decoded to " + decoded + " bytes but rawLength is " + rawLength);
        }
        return out;
    }

    /**
     * A resolver cannot throw checked exceptions, so one that fails to read a dictionary it knows about (damaged or
     * unreadable file) reports it as an {@link UncheckedIOException}. That is an error here, never "no data", and
     * decoding promises {@link StrataFormatException} rather than a stray runtime exception: a
     * {@link MissingDictionaryException}, since the dictionary cannot be resolved for any chunk that needs it
     * (ruling R25).
     */
    private static Optional<ZstdDictionary> resolveDictionary(DictionaryResolver dicts, int dictId)
            throws StrataFormatException {
        try {
            return dicts.resolve(dictId);
        } catch (UncheckedIOException e) {
            throw new MissingDictionaryException(dictId, "Cannot load zstd dictionary 0x" + hex(dictId)
                    + " required to decode chunk: " + e.getCause().getMessage(), e.getCause());
        }
    }

    private static String hex(int value) {
        return Integer.toHexString(value);
    }
}
