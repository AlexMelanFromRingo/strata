package org.alex_melan.strata.format.codec;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.alex_melan.strata.format.StorageType;
import org.alex_melan.strata.format.MissingDictionaryException;
import org.alex_melan.strata.format.StrataFormatException;
import org.alex_melan.strata.format.codec.dense.DenseModels;
import org.alex_melan.strata.format.nbt.CompoundTag;
import org.alex_melan.strata.format.nbt.NbtEquality;
import org.alex_melan.strata.format.nbt.NbtIo;
import org.alex_melan.strata.format.testutil.SampleNbt;
import org.alex_melan.strata.format.testutil.TestDicts;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class ChunkCodecTest {

    private static final DictionaryResolver NO_DICTIONARIES = id -> Optional.empty();

    @Test
    void zstdWithDictRoundTripsBytesExactly() throws Exception {
        byte[] raw = SampleNbt.chunkLike(42);
        ZstdDictionary dict = TestDicts.trained(StorageType.CHUNK);

        EncodedChunk e = ChunkCodec.encode(raw, 0, raw.length, CodecId.ZSTD, 3, dict);

        assertThat(e.codec()).isEqualTo(CodecId.ZSTD);
        assertThat(e.dictId()).isEqualTo(dict.id());
        assertThat(e.rawLength()).isEqualTo(raw.length);
        assertThat(ChunkCodec.decode(e, id -> Optional.of(dict))).isEqualTo(raw);
    }

    @ParameterizedTest
    @EnumSource(StorageType.class)
    void zstdWithDictRoundTripsEveryStorageType(StorageType type) throws Exception {
        ZstdDictionary dict = TestDicts.trained(type);
        for (int seed = 10_000; seed < 10_005; seed++) {
            byte[] raw = SampleNbt.forType(type, seed);

            EncodedChunk e = ChunkCodec.encode(raw, 0, raw.length, CodecId.ZSTD, 3, dict);

            assertThat(ChunkCodec.decode(e, id -> Optional.of(dict))).isEqualTo(raw);
        }
    }

    @Test
    void dictionaryShrinksHeldOutChunk() {
        byte[] raw = SampleNbt.chunkLike(10_000); // not in the training set (seeds 0..199)
        ZstdDictionary dict = TestDicts.trained(StorageType.CHUNK);

        EncodedChunk withDict = ChunkCodec.encode(raw, 0, raw.length, CodecId.ZSTD, 3, dict);
        EncodedChunk withoutDict = ChunkCodec.encode(raw, 0, raw.length, CodecId.ZSTD, 3, null);

        assertThat(withDict.body().length).isLessThan(withoutDict.body().length);
        assertThat(withDict.body().length).isLessThan(raw.length / 2);
    }

    @Test
    void zstdWithoutDictUsesDictIdZeroAndRoundTrips() throws Exception {
        byte[] raw = SampleNbt.chunkLike(7);

        EncodedChunk e = ChunkCodec.encode(raw, 0, raw.length, CodecId.ZSTD, 3, null);

        assertThat(e.codec()).isEqualTo(CodecId.ZSTD);
        assertThat(e.dictId()).isZero();
        assertThat(e.body().length).isLessThan(raw.length);
        assertThat(ChunkCodec.decode(e, NO_DICTIONARIES)).isEqualTo(raw);
    }

    @Test
    void everyZstdLevelRoundTripsWithAndWithoutDict() throws Exception {
        byte[] raw = SampleNbt.chunkLike(11);
        ZstdDictionary dict = TestDicts.trained(StorageType.CHUNK);

        for (int level : new int[] {1, 3, 6, 19}) {
            EncodedChunk plain = ChunkCodec.encode(raw, 0, raw.length, CodecId.ZSTD, level, null);
            EncodedChunk withDict = ChunkCodec.encode(raw, 0, raw.length, CodecId.ZSTD, level, dict);

            assertThat(ChunkCodec.decode(plain, NO_DICTIONARIES)).as("level %d", level).isEqualTo(raw);
            assertThat(ChunkCodec.decode(withDict, id -> Optional.of(dict))).as("level %d dict", level).isEqualTo(raw);
        }
    }

    @Test
    void encodeCompressesOnlyTheRequestedSlice() throws Exception {
        byte[] data = SampleNbt.chunkLike(3);
        byte[] padded = new byte[data.length + 100];
        Arrays.fill(padded, (byte) 0x77);
        System.arraycopy(data, 0, padded, 40, data.length);

        for (CodecId codec : List.of(CodecId.RAW, CodecId.ZSTD)) {
            EncodedChunk e = ChunkCodec.encode(padded, 40, data.length, codec, 3, null);

            assertThat(e.rawLength()).as("%s", codec).isEqualTo(data.length);
            assertThat(ChunkCodec.decode(e, NO_DICTIONARIES)).as("%s", codec).isEqualTo(data);
        }
    }

    @Test
    void encodeRejectsSliceOutsideTheArray() {
        byte[] raw = new byte[10];

        assertThatThrownBy(() -> ChunkCodec.encode(raw, 5, 6, CodecId.RAW, 3, null))
                .isInstanceOf(IndexOutOfBoundsException.class);
        assertThatThrownBy(() -> ChunkCodec.encode(raw, -1, 2, CodecId.ZSTD, 3, null))
                .isInstanceOf(IndexOutOfBoundsException.class);
    }

    @Test
    void rawCodecStoresBytesVerbatim() throws Exception {
        byte[] raw = SampleNbt.chunkLike(1);

        EncodedChunk e = ChunkCodec.encode(raw, 0, raw.length, CodecId.RAW, 3, null);

        assertThat(e.codec()).isEqualTo(CodecId.RAW);
        assertThat(e.dictId()).isZero();
        assertThat(e.rawLength()).isEqualTo(raw.length);
        assertThat(e.body()).isEqualTo(raw);
        assertThat(e.body()).isNotSameAs(raw);
        assertThat(ChunkCodec.decode(e, NO_DICTIONARIES)).isEqualTo(raw);
    }

    @Test
    void rawCodecIgnoresDictionary() throws Exception {
        byte[] raw = SampleNbt.chunkLike(2);
        ZstdDictionary dict = TestDicts.trained(StorageType.CHUNK);

        EncodedChunk e = ChunkCodec.encode(raw, 0, raw.length, CodecId.RAW, 3, dict);

        assertThat(e.dictId()).isZero();
        assertThat(ChunkCodec.decode(e, NO_DICTIONARIES)).isEqualTo(raw);
    }

    @Test
    void zeroLengthPayloadRoundTrips() throws Exception {
        byte[] raw = new byte[0];
        ZstdDictionary dict = TestDicts.trained(StorageType.CHUNK);

        for (CodecId codec : List.of(CodecId.RAW, CodecId.ZSTD)) {
            EncodedChunk plain = ChunkCodec.encode(raw, 0, 0, codec, 3, null);
            EncodedChunk withDict = ChunkCodec.encode(raw, 0, 0, codec, 3, dict);

            assertThat(plain.rawLength()).as("%s", codec).isZero();
            assertThat(ChunkCodec.decode(plain, NO_DICTIONARIES)).as("%s", codec).isEmpty();
            assertThat(ChunkCodec.decode(withDict, id -> Optional.of(dict))).as("%s dict", codec).isEmpty();
        }
    }

    @Test
    void decodedBytesAreACopyOfRawBody() throws Exception {
        byte[] raw = {1, 2, 3, 4};
        EncodedChunk e = ChunkCodec.encode(raw, 0, raw.length, CodecId.RAW, 3, null);

        byte[] decoded = ChunkCodec.decode(e, NO_DICTIONARIES);
        decoded[0] = 99;

        assertThat(e.body()).containsExactly(1, 2, 3, 4);
    }

    @Test
    void missingDictionaryIsAnErrorNotEmpty() {
        byte[] raw = SampleNbt.chunkLike(42);
        ZstdDictionary dict = TestDicts.trained(StorageType.CHUNK);
        EncodedChunk e = ChunkCodec.encode(raw, 0, raw.length, CodecId.ZSTD, 3, dict);

        assertThatThrownBy(() -> ChunkCodec.decode(e, NO_DICTIONARIES))
                .isInstanceOf(StrataFormatException.class)
                .isInstanceOfSatisfying(MissingDictionaryException.class,
                        m -> assertThat(m.dictId()).isEqualTo(dict.id()))
                .hasMessageContaining("dictionary")
                .hasMessageContaining(Integer.toHexString(dict.id()));
    }

    @Test
    void aDictionaryThatCannotBeLoadedIsAMissingDictionaryToo() {
        byte[] raw = SampleNbt.chunkLike(42);
        ZstdDictionary dict = TestDicts.trained(StorageType.CHUNK);
        EncodedChunk e = ChunkCodec.encode(raw, 0, raw.length, CodecId.ZSTD, 3, dict);

        assertThatThrownBy(() -> ChunkCodec.decode(e, id -> {
            throw new java.io.UncheckedIOException(new StrataFormatException("damaged dictionary file"));
        }))
                .isInstanceOf(MissingDictionaryException.class)
                .hasMessageContaining("damaged dictionary file")
                .hasRootCauseInstanceOf(StrataFormatException.class);
    }

    @Test
    void aDamagedChunkBodyIsNotAMissingDictionary() {
        byte[] raw = SampleNbt.chunkLike(42);
        ZstdDictionary dict = TestDicts.trained(StorageType.CHUNK);
        EncodedChunk e = ChunkCodec.encode(raw, 0, raw.length, CodecId.ZSTD, 3, dict);
        byte[] body = e.body();
        body[body.length / 2] ^= 0x5A;
        EncodedChunk damaged = new EncodedChunk(e.codec(), e.dictId(), e.rawLength(), body);

        assertThatThrownBy(() -> ChunkCodec.decode(damaged, id -> Optional.of(dict)))
                .isInstanceOf(StrataFormatException.class)
                .isNotInstanceOf(MissingDictionaryException.class);
    }

    @Test
    void zstdFrameThatNeedsADictionaryFailsWhenChunkSaysNone() {
        byte[] raw = SampleNbt.chunkLike(42);
        ZstdDictionary dict = TestDicts.trained(StorageType.CHUNK);
        EncodedChunk withDict = ChunkCodec.encode(raw, 0, raw.length, CodecId.ZSTD, 3, dict);
        EncodedChunk lying = new EncodedChunk(CodecId.ZSTD, 0, raw.length, withDict.body());

        assertThatThrownBy(() -> ChunkCodec.decode(lying, NO_DICTIONARIES)).isInstanceOf(StrataFormatException.class);
    }

    @Test
    void resolverReturningAnotherDictionaryIsAnError() {
        byte[] raw = SampleNbt.chunkLike(42);
        ZstdDictionary chunkDict = TestDicts.trained(StorageType.CHUNK);
        ZstdDictionary otherDict = TestDicts.trained(StorageType.POI);
        EncodedChunk e = ChunkCodec.encode(raw, 0, raw.length, CodecId.ZSTD, 3, chunkDict);

        assertThatThrownBy(() -> ChunkCodec.decode(e, id -> Optional.of(otherDict)))
                .isInstanceOf(StrataFormatException.class)
                .hasMessageContaining("dictionary")
                .hasMessageContaining(Integer.toHexString(chunkDict.id()));
    }

    @Test
    void resolverFailingWithUncheckedIoExceptionIsAFormatException() {
        byte[] raw = SampleNbt.chunkLike(42);
        ZstdDictionary dict = TestDicts.trained(StorageType.CHUNK);
        EncodedChunk e = ChunkCodec.encode(raw, 0, raw.length, CodecId.ZSTD, 3, dict);
        IOException disk = new IOException("disk on fire");

        // A resolver cannot throw checked exceptions, so a dictionary it cannot read arrives as UncheckedIOException.
        // decode() promises StrataFormatException only (never a stray RuntimeException), and never "empty data".
        assertThatThrownBy(() -> ChunkCodec.decode(e, id -> {
                    throw new UncheckedIOException(disk);
                }))
                .isInstanceOf(StrataFormatException.class)
                .hasMessageContaining("dictionary")
                .hasMessageContaining(Integer.toHexString(dict.id()))
                .hasMessageContaining("disk on fire")
                .hasCause(disk);
    }

    @Test
    void corruptedBodyIsAnError() {
        byte[] raw = SampleNbt.chunkLike(42);
        ZstdDictionary dict = TestDicts.trained(StorageType.CHUNK);
        EncodedChunk e = ChunkCodec.encode(raw, 0, raw.length, CodecId.ZSTD, 3, dict);

        // Invert one whole byte at a spread of positions: frame header, middle of the data, the checksum at the end.
        for (int pos : new int[] {0, 3, 4, 5, 9, e.body().length / 3, e.body().length / 2, e.body().length - 1}) {
            byte[] damaged = e.body().clone();
            damaged[pos] ^= (byte) 0xFF;
            EncodedChunk bad = new EncodedChunk(e.codec(), e.dictId(), e.rawLength(), damaged);

            assertThatThrownBy(() -> ChunkCodec.decode(bad, id -> Optional.of(dict)))
                    .as("inverted body byte %d", pos)
                    .isInstanceOf(StrataFormatException.class);
        }
    }

    @Test
    void aSingleFlippedBitNeverYieldsDifferentBytes() throws Exception {
        byte[] raw = SampleNbt.chunkLike(42);
        ZstdDictionary dict = TestDicts.trained(StorageType.CHUNK);
        EncodedChunk e = ChunkCodec.encode(raw, 0, raw.length, CodecId.ZSTD, 3, dict);

        int failures = 0;
        for (int pos = 0; pos < e.body().length; pos++) {
            byte[] damaged = e.body().clone();
            damaged[pos] ^= (byte) (1 << (pos % 8));
            EncodedChunk bad = new EncodedChunk(e.codec(), e.dictId(), e.rawLength(), damaged);
            try {
                // A flip may be harmless (unused or redundant bits), but then the decoded bytes must be intact.
                assertThat(ChunkCodec.decode(bad, id -> Optional.of(dict))).as("body byte %d", pos).isEqualTo(raw);
            } catch (StrataFormatException expected) {
                failures++;
            }
        }
        assertThat(failures).isGreaterThan(e.body().length * 99 / 100);
    }

    @Test
    void truncatedBodyIsAnError() {
        byte[] raw = SampleNbt.chunkLike(42);
        EncodedChunk e = ChunkCodec.encode(raw, 0, raw.length, CodecId.ZSTD, 3, null);
        EncodedChunk truncated = new EncodedChunk(
                e.codec(), e.dictId(), e.rawLength(), Arrays.copyOf(e.body(), e.body().length - 7));

        assertThatThrownBy(() -> ChunkCodec.decode(truncated, NO_DICTIONARIES))
                .isInstanceOf(StrataFormatException.class);
    }

    @Test
    void emptyZstdBodyIsAnError() {
        ZstdDictionary dict = TestDicts.trained(StorageType.CHUNK);

        for (int dictId : new int[] {0, dict.id()}) {
            for (int rawLength : new int[] {0, 1, 16_000}) {
                EncodedChunk empty = new EncodedChunk(CodecId.ZSTD, dictId, rawLength, new byte[0]);

                assertThatThrownBy(() -> ChunkCodec.decode(empty, id -> Optional.of(dict)))
                        .as("dictId 0x%x rawLength %d", dictId, rawLength)
                        .isInstanceOf(StrataFormatException.class)
                        .hasMessageContaining("empty");
            }
        }
    }

    @Test
    void tinyGarbageBodiesOnlyEverRaiseStrataFormatException() {
        ZstdDictionary dict = TestDicts.trained(StorageType.CHUNK);
        Random rnd = new Random(1234);
        byte[] zstdMagic = {0x28, (byte) 0xB5, 0x2F, (byte) 0xFD};

        for (int len = 0; len <= 40; len++) {
            for (int variant = 0; variant < 6; variant++) {
                int v = variant;
                byte[] body = new byte[len];
                switch (variant) {
                    case 0 -> { }
                    case 1 -> Arrays.fill(body, (byte) 0xFF);
                    case 2 -> {
                        // A frame header start followed by zeros: valid prefix, then truncated or nonsensical.
                        System.arraycopy(zstdMagic, 0, body, 0, Math.min(len, zstdMagic.length));
                    }
                    default -> rnd.nextBytes(body);
                }
                for (int dictId : new int[] {0, dict.id()}) {
                    EncodedChunk bad = new EncodedChunk(CodecId.ZSTD, dictId, 100, body);

                    assertThatThrownBy(() -> ChunkCodec.decode(bad, id -> Optional.of(dict)))
                            .as("%d-byte body, variant %d, dictId 0x%x", body.length, v, dictId)
                            .isInstanceOf(StrataFormatException.class);
                }
            }
        }
    }

    @Test
    void rawLengthMismatchIsAnError() {
        byte[] raw = SampleNbt.chunkLike(42);
        ZstdDictionary dict = TestDicts.trained(StorageType.CHUNK);
        EncodedChunk zstd = ChunkCodec.encode(raw, 0, raw.length, CodecId.ZSTD, 3, dict);
        EncodedChunk rawChunk = ChunkCodec.encode(raw, 0, raw.length, CodecId.RAW, 3, null);

        for (int delta : new int[] {1, -1}) {
            EncodedChunk zstdBad = new EncodedChunk(zstd.codec(), zstd.dictId(), zstd.rawLength() + delta, zstd.body());
            EncodedChunk rawBad = new EncodedChunk(rawChunk.codec(), 0, rawChunk.rawLength() + delta, rawChunk.body());

            assertThatThrownBy(() -> ChunkCodec.decode(zstdBad, id -> Optional.of(dict)))
                    .as("zstd rawLength%+d", delta)
                    .isInstanceOf(StrataFormatException.class)
                    .hasMessageContaining("rawLength");
            assertThatThrownBy(() -> ChunkCodec.decode(rawBad, NO_DICTIONARIES))
                    .as("raw rawLength%+d", delta)
                    .isInstanceOf(StrataFormatException.class)
                    .hasMessageContaining("rawLength");
        }
    }

    /** A forged length must be refused before the array for it is allocated. */
    @Test
    void aFrameThatDoesNotNameItsSizeIsAnError() throws Exception {
        java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
        try (var out = new com.github.luben.zstd.ZstdOutputStream(bytes)) { // a stream cannot know its size up front
            out.write(new byte[1000]);
        }
        byte[] body = bytes.toByteArray();
        assertThat(com.github.luben.zstd.Zstd.getFrameContentSize(body)).isNegative();

        for (int rawLength : new int[] {1000, Integer.MAX_VALUE}) {
            EncodedChunk chunk = new EncodedChunk(CodecId.ZSTD, 0, rawLength, body);
            assertThatThrownBy(() -> ChunkCodec.decode(chunk, NO_DICTIONARIES))
                    .isInstanceOf(StrataFormatException.class)
                    .hasMessageContaining("size");
        }
    }

    @Test
    void aFrameThatNamesMoreThanAChunkCanHoldIsAnError() {
        // magic, descriptor (8-byte content size, single segment), content size 2^31 - 1, one empty last raw block
        byte[] body = java.nio.ByteBuffer.allocate(16).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                .putInt(0xFD2FB528).put((byte) 0xE0).putLong(Integer.MAX_VALUE).put(new byte[] {1, 0, 0}).array();
        assertThat(com.github.luben.zstd.Zstd.getFrameContentSize(body)).isEqualTo(Integer.MAX_VALUE);

        EncodedChunk chunk = new EncodedChunk(CodecId.ZSTD, 0, Integer.MAX_VALUE, body);
        assertThatThrownBy(() -> ChunkCodec.decode(chunk, NO_DICTIONARIES))
                .isInstanceOf(StrataFormatException.class)
                .hasMessageContaining("500 MiB");
    }

    @Test
    void whatCouldNotBeDecodedIsNotEncoded() {
        ChunkCodec.requireEncodable(ChunkCodec.MAX_RAW_LENGTH);
        assertThatThrownBy(() -> ChunkCodec.requireEncodable(ChunkCodec.MAX_RAW_LENGTH + 1))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("500 MiB");
    }

    @Test
    void rawChunkClaimingADictionaryIsAnError() {
        EncodedChunk bad = new EncodedChunk(CodecId.RAW, 0x1234, 3, new byte[] {1, 2, 3});

        assertThatThrownBy(() -> ChunkCodec.decode(bad, NO_DICTIONARIES)).isInstanceOf(StrataFormatException.class);
    }

    @Test
    void sharedDictionaryIsSafeAcrossThreads() throws Exception {
        ZstdDictionary dict = TestDicts.trained(StorageType.CHUNK);
        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Future<Boolean>> results = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                int base = 20_000 + t * 100;
                results.add(pool.submit(() -> {
                    for (int i = 0; i < 25; i++) {
                        byte[] raw = SampleNbt.chunkLike(base + i);
                        int level = 1 + i % 4;
                        EncodedChunk e = ChunkCodec.encode(raw, 0, raw.length, CodecId.ZSTD, level, dict);
                        if (!Arrays.equals(raw, ChunkCodec.decode(e, id -> Optional.of(dict)))) {
                            return false;
                        }
                    }
                    return true;
                }));
            }
            for (Future<Boolean> result : results) {
                assertThat(result.get()).isTrue();
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void denseChunksRoundTripByContentAndNameTheirModel() throws Exception {
        byte[] raw = SampleNbt.chunkLike(3);

        EncodedChunk e = ChunkCodec.encodeDense(raw, OptionalLong.of(3)).orElseThrow();

        assertThat(e.codec()).isEqualTo(CodecId.DENSE);
        assertThat(e.dictId()).isEqualTo(DenseModels.newest().id());
        assertThat(e.rawLength()).isEqualTo(raw.length);
        byte[] decoded = ChunkCodec.decode(e, NO_DICTIONARIES);
        assertThat(decoded).hasSameSizeAs(raw);
        assertThat(NbtEquality.semanticEquals(parse(decoded), parse(raw))).isTrue();
        assertThat(ChunkEnvelope.unwrap(ByteBuffer.wrap(ChunkEnvelope.wrap(e)))).isEqualTo(e);
    }

    private static CompoundTag parse(byte[] raw) throws IOException {
        return NbtIo.readNamedRoot(new DataInputStream(new ByteArrayInputStream(raw)));
    }

    @Test
    void whatIsNoNbtHasNoDenseForm() throws Exception {
        assertThat(ChunkCodec.encodeDense(new byte[] {1, 2, 3}, OptionalLong.empty())).isEmpty();
        assertThatThrownBy(() -> ChunkCodec.encode(new byte[3], 0, 3, CodecId.DENSE, 3, null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void denserReturnsOnlyWhatIsSmaller() throws Exception {
        byte[] raw = SampleNbt.chunkLike(3);
        EncodedChunk stored = ChunkCodec.encode(raw, 0, raw.length, CodecId.RAW, 3, null);
        EncodedChunk dense = ChunkCodec.denser(stored, NO_DICTIONARIES, OptionalLong.empty()).orElseThrow();

        assertThat(dense.body().length).isLessThan(raw.length);
        assertThat(ChunkCodec.denser(dense, NO_DICTIONARIES, OptionalLong.empty())).isEmpty();
        byte[] tiny = {10, 0, 0, 0}; // an empty compound
        EncodedChunk empty = ChunkCodec.encode(tiny, 0, tiny.length, CodecId.RAW, 3, null);
        assertThat(ChunkCodec.denser(empty, NO_DICTIONARIES, OptionalLong.empty())).isEmpty();
        EncodedChunk damaged = new EncodedChunk(CodecId.ZSTD, 0, 5, new byte[] {1});
        assertThatThrownBy(() -> ChunkCodec.denser(damaged, NO_DICTIONARIES, OptionalLong.empty()))
                .isInstanceOf(StrataFormatException.class);
    }

    @Test
    void anUnknownDenseModelIsMissingAndNotDamage() {
        EncodedChunk chunk = new EncodedChunk(CodecId.DENSE, 5, 100, new byte[20]);
        assertThatThrownBy(() -> ChunkCodec.decode(chunk, NO_DICTIONARIES))
                .isInstanceOf(MissingDictionaryException.class);
    }

    @Test
    void knowsWhetherADictionaryOrModelCanBeLoaded() throws Exception {
        ZstdDictionary dict = TestDicts.trained(StorageType.CHUNK);
        DictionaryResolver one = id -> id == dict.id() ? Optional.of(dict) : Optional.empty();
        assertThat(ChunkCodec.canResolve(CodecId.RAW, 0, NO_DICTIONARIES)).isTrue();
        assertThat(ChunkCodec.canResolve(CodecId.ZSTD, 0, NO_DICTIONARIES)).isTrue();
        assertThat(ChunkCodec.canResolve(CodecId.ZSTD, dict.id(), one)).isTrue();
        assertThat(ChunkCodec.canResolve(CodecId.ZSTD, 5, one)).isFalse();
        assertThat(ChunkCodec.canResolve(CodecId.ZSTD, 5, id -> {
            throw new UncheckedIOException(new IOException("damaged"));
        })).isFalse();
        assertThat(ChunkCodec.canResolve(CodecId.DENSE, DenseModels.newest().id(), NO_DICTIONARIES)).isTrue();
        assertThat(ChunkCodec.canResolve(CodecId.DENSE, dict.id(), one)).isFalse();
    }
}
