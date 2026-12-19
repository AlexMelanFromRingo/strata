package org.alex_melan.strata.plugin;

import static org.alex_melan.strata.plugin.TestSupport.payload;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.luben.zstd.ZstdException;
import java.io.IOException;
import java.util.Arrays;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.alex_melan.strata.format.StorageType;
import org.alex_melan.strata.format.StrataFormatException;
import org.alex_melan.strata.format.codec.ChunkCodec;
import org.alex_melan.strata.format.codec.CodecId;
import org.alex_melan.strata.format.codec.EncodedChunk;
import org.alex_melan.strata.format.codec.ZstdDictionary;
import org.junit.jupiter.api.Test;

class ChunkEncoderTest {

    private final WorldMetrics metrics = new WorldMetrics();

    private ChunkEncoder encoder(boolean verify, ChunkEncoder.Codec codec) {
        return new ChunkEncoder(StorageType.CHUNK, 3, null, verify, metrics, codec);
    }

    @Test
    void encodesLosslesslyWithZstd() throws IOException {
        ChunkEncoder encoder = new ChunkEncoder(StorageType.CHUNK, 3, null, true, metrics);
        byte[] raw = payload(1, 20_000);

        EncodedChunk chunk = encoder.encode(raw, 0, raw.length);

        assertThat(chunk.codec()).isEqualTo(CodecId.ZSTD);
        assertThat(chunk.dictId()).isZero();
        assertThat(chunk.body().length).isLessThan(raw.length);
        assertThat(ChunkCodec.decode(chunk, id -> Optional.empty())).isEqualTo(raw);
        assertThat(metrics.snapshot().encodes()).isEqualTo(1);
    }

    @Test
    void encodesARangeOfTheArray() throws IOException {
        ChunkEncoder encoder = new ChunkEncoder(StorageType.CHUNK, 3, null, true, metrics);
        byte[] raw = payload(2, 5_000);

        EncodedChunk chunk = encoder.encode(raw, 100, 1_000);

        assertThat(chunk.rawLength()).isEqualTo(1_000);
        assertThat(ChunkCodec.decode(chunk, id -> Optional.empty())).isEqualTo(Arrays.copyOfRange(raw, 100, 1_100));
    }

    @Test
    void usesTheWorldDictionary() throws IOException {
        ZstdDictionary dict = TestSupport.trainDictionary(500);
        ChunkEncoder encoder = new ChunkEncoder(StorageType.CHUNK, 3, dict, true, metrics);
        byte[] raw = payload(9_999, 3_000);

        EncodedChunk chunk = encoder.encode(raw, 0, raw.length);

        assertThat(encoder.dictId()).isEqualTo(dict.id());
        assertThat(chunk.dictId()).isEqualTo(dict.id());
        assertThat(ChunkCodec.decode(chunk, id -> id == dict.id() ? Optional.of(dict) : Optional.empty()))
                .isEqualTo(raw);
    }

    @Test
    void verifyWritesCatchesBrokenCodec() {
        ChunkEncoder encoder = encoder(true, (raw, off, len) -> {
            EncodedChunk good = ChunkCodec.encode(raw, off, len, CodecId.ZSTD, 3, null);
            byte[] body = good.body().clone();
            body[body.length / 2] ^= 0x10; // damaged output: the zstd content checksum no longer matches
            return new EncodedChunk(good.codec(), good.dictId(), good.rawLength(), body);
        });
        byte[] raw = payload(3, 10_000);

        assertThatThrownBy(() -> encoder.encode(raw, 0, raw.length))
                .isInstanceOf(StrataFormatException.class)
                .hasMessageContaining("verify-writes");
        assertThat(metrics.snapshot().errors()).isEqualTo(1);
    }

    @Test
    void verifyWritesCatchesOutputThatDecodesToOtherBytes() {
        ChunkEncoder encoder = encoder(true, (raw, off, len) -> {
            byte[] other = Arrays.copyOfRange(raw, off, off + len);
            other[other.length - 1] ^= 1;
            return ChunkCodec.encode(other, 0, other.length, CodecId.ZSTD, 3, null);
        });
        byte[] raw = payload(4, 10_000);

        assertThatThrownBy(() -> encoder.encode(raw, 0, raw.length))
                .isInstanceOf(StrataFormatException.class)
                .hasMessageContaining("verify-writes mismatch");
    }

    @Test
    void withoutVerifyWritesTheOutputIsNotDecoded() throws IOException {
        AtomicInteger calls = new AtomicInteger();
        ChunkEncoder encoder = encoder(false, (raw, off, len) -> {
            calls.incrementAndGet();
            return new EncodedChunk(CodecId.ZSTD, 0, len, new byte[] {1, 2, 3}); // garbage, not checked
        });

        EncodedChunk chunk = encoder.encode(new byte[10], 0, 10);

        assertThat(chunk.body()).containsExactly(1, 2, 3);
        assertThat(calls).hasValue(1);
    }

    @Test
    void rejectsChunksOver500MiB() {
        AtomicInteger calls = new AtomicInteger();
        ChunkEncoder encoder = encoder(true, (raw, off, len) -> {
            calls.incrementAndGet();
            throw new AssertionError("must not encode");
        });

        // The limit is checked first: nothing of that size is allocated, not even the input.
        assertThatThrownBy(() -> encoder.encode(new byte[16], 0, ChunkEncoder.MAX_RAW_BYTES + 1))
                .isInstanceOf(StrataFormatException.class)
                .hasMessageContaining("500 MiB");
        assertThat(calls).hasValue(0);
        assertThat(ChunkEncoder.MAX_RAW_BYTES).isEqualTo(500 * 1024 * 1024);
    }

    @Test
    void wrapsUncheckedCodecFailures() {
        ChunkEncoder zstdFails = encoder(true, (raw, off, len) -> {
            throw new ZstdException(-1, "simulated native failure");
        });
        ChunkEncoder anythingFails = encoder(true, (raw, off, len) -> {
            throw new IllegalStateException("simulated bug");
        });

        assertThatThrownBy(() -> zstdFails.encode(new byte[10], 0, 10))
                .isInstanceOf(StrataFormatException.class)
                .hasMessageContaining("simulated native failure")
                .hasCauseInstanceOf(ZstdException.class);
        assertThatThrownBy(() -> anythingFails.encode(new byte[10], 0, 10))
                .isInstanceOf(StrataFormatException.class)
                .hasCauseInstanceOf(IllegalStateException.class);
    }

    @Test
    void rejectsARangeOutsideTheArray() {
        ChunkEncoder encoder = new ChunkEncoder(StorageType.CHUNK, 3, null, true, metrics);

        assertThatThrownBy(() -> encoder.encode(new byte[10], 5, 6)).isInstanceOf(IndexOutOfBoundsException.class);
    }
}
