package org.alex_melan.strata.format.codec;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.Optional;
import org.alex_melan.strata.format.StorageType;
import org.alex_melan.strata.format.StrataFormatException;
import org.alex_melan.strata.format.testutil.SampleNbt;
import org.alex_melan.strata.format.testutil.TestDicts;
import org.junit.jupiter.api.Test;

class ChunkEnvelopeTest {

    @Test
    void envelopeRoundTrip() throws Exception {
        byte[] raw = SampleNbt.chunkLike(5);
        ZstdDictionary dict = TestDicts.trained(StorageType.CHUNK);
        EncodedChunk e = ChunkCodec.encode(raw, 0, raw.length, CodecId.ZSTD, 3, dict);

        EncodedChunk back = ChunkEnvelope.unwrap(ByteBuffer.wrap(ChunkEnvelope.wrap(e)));

        assertThat(back.codec()).isEqualTo(e.codec());
        assertThat(back.dictId()).isEqualTo(e.dictId());
        assertThat(back.rawLength()).isEqualTo(e.rawLength());
        assertThat(back.body()).isEqualTo(e.body());
        assertThat(back).isEqualTo(e);
        assertThat(ChunkCodec.decode(back, id -> Optional.of(dict))).isEqualTo(raw);
    }

    @Test
    void layoutIsMagicCodecDictIdRawLengthBodyBigEndian() throws Exception {
        EncodedChunk e = new EncodedChunk(CodecId.ZSTD, 0xCAFEBABE, 0x01020304, new byte[] {10, 20, 30});

        byte[] wrapped = ChunkEnvelope.wrap(e);

        assertThat(wrapped).containsExactly(
                0x5A, 0x01, 0xCA, 0xFE, 0xBA, 0xBE, 0x01, 0x02, 0x03, 0x04, 10, 20, 30);
        assertThat(ChunkEnvelope.unwrap(ByteBuffer.wrap(wrapped))).isEqualTo(e);
    }

    @Test
    void rawChunkWithEmptyBodyRoundTrips() throws Exception {
        EncodedChunk e = new EncodedChunk(CodecId.RAW, 0, 0, new byte[0]);

        byte[] wrapped = ChunkEnvelope.wrap(e);

        assertThat(wrapped).hasSize(10);
        assertThat(ChunkEnvelope.unwrap(ByteBuffer.wrap(wrapped))).isEqualTo(e);
    }

    @Test
    void unwrapReadsFromPositionToLimitRegardlessOfByteOrder() throws Exception {
        EncodedChunk e = new EncodedChunk(CodecId.ZSTD, 77, 5, new byte[] {1, 2, 3, 4});
        byte[] wrapped = ChunkEnvelope.wrap(e);
        byte[] surrounded = new byte[wrapped.length + 9];
        Arrays.fill(surrounded, (byte) 0xEE);
        System.arraycopy(wrapped, 0, surrounded, 5, wrapped.length);
        ByteBuffer buf = ByteBuffer.wrap(surrounded).order(ByteOrder.LITTLE_ENDIAN);
        buf.position(5).limit(5 + wrapped.length);

        EncodedChunk back = ChunkEnvelope.unwrap(buf);

        assertThat(back).isEqualTo(e);
        assertThat(buf.position()).isEqualTo(5 + wrapped.length);
        assertThat(buf.order()).isEqualTo(ByteOrder.LITTLE_ENDIAN);
    }

    @Test
    void envelopeWithBadMagicIsAnError() {
        byte[] wrapped = ChunkEnvelope.wrap(new EncodedChunk(CodecId.RAW, 0, 2, new byte[] {1, 2}));
        wrapped[0] = 0x5B;

        assertThatThrownBy(() -> ChunkEnvelope.unwrap(ByteBuffer.wrap(wrapped)))
                .isInstanceOf(StrataFormatException.class)
                .hasMessageContaining("magic");
    }

    @Test
    void envelopeWithUnknownCodecIsAnError() {
        byte[] wrapped = ChunkEnvelope.wrap(new EncodedChunk(CodecId.RAW, 0, 2, new byte[] {1, 2}));
        wrapped[1] = 2; // reserved for the dense codec, not implemented

        assertThatThrownBy(() -> ChunkEnvelope.unwrap(ByteBuffer.wrap(wrapped)))
                .isInstanceOf(StrataFormatException.class)
                .hasMessageContaining("codec");
    }

    @Test
    void truncatedHeaderIsAnError() {
        byte[] wrapped = ChunkEnvelope.wrap(new EncodedChunk(CodecId.RAW, 0, 0, new byte[0]));

        for (int len = 0; len < wrapped.length; len++) {
            ByteBuffer truncated = ByteBuffer.wrap(wrapped, 0, len);
            assertThatThrownBy(() -> ChunkEnvelope.unwrap(truncated))
                    .as("%d bytes", len)
                    .isInstanceOf(StrataFormatException.class);
        }
    }

    @Test
    void rawLengthAboveIntMaxIsAnError() {
        byte[] wrapped = ChunkEnvelope.wrap(new EncodedChunk(CodecId.RAW, 0, 0, new byte[0]));
        ByteBuffer.wrap(wrapped).putInt(6, 0x8000_0000);

        assertThatThrownBy(() -> ChunkEnvelope.unwrap(ByteBuffer.wrap(wrapped)))
                .isInstanceOf(StrataFormatException.class)
                .hasMessageContaining("rawLength");
    }

    @Test
    void headerOnlyZstdEnvelopeUnwrapsButDoesNotDecode() throws Exception {
        // 10 bytes: a corrupt or truncated record that kept its header but lost the whole zstd body.
        byte[] headerOnly = ChunkEnvelope.wrap(new EncodedChunk(CodecId.RAW, 0, 0, new byte[0]));
        headerOnly[1] = (byte) CodecId.ZSTD.id();
        ByteBuffer.wrap(headerOnly).putInt(6, 16_000);

        EncodedChunk chunk = ChunkEnvelope.unwrap(ByteBuffer.wrap(headerOnly));

        assertThat(chunk.codec()).isEqualTo(CodecId.ZSTD);
        assertThat(chunk.body()).isEmpty();
        assertThatThrownBy(() -> ChunkCodec.decode(chunk, id -> Optional.empty()))
                .isInstanceOf(StrataFormatException.class);
    }

    @Test
    void encodedChunkComparesByContent() {
        EncodedChunk a = new EncodedChunk(CodecId.ZSTD, 1, 4, new byte[] {1, 2, 3});
        EncodedChunk same = new EncodedChunk(CodecId.ZSTD, 1, 4, new byte[] {1, 2, 3});

        assertThat(a).isEqualTo(same).hasSameHashCodeAs(same);
        assertThat(a).hasToString(same.toString());
        assertThat(a).isNotEqualTo(new EncodedChunk(CodecId.ZSTD, 1, 4, new byte[] {1, 2, 4}));
        assertThat(a).isNotEqualTo(new EncodedChunk(CodecId.ZSTD, 2, 4, new byte[] {1, 2, 3}));
        assertThat(a).isNotEqualTo(new EncodedChunk(CodecId.ZSTD, 1, 5, new byte[] {1, 2, 3}));
        assertThat(a).isNotEqualTo(new EncodedChunk(CodecId.RAW, 1, 4, new byte[] {1, 2, 3}));
    }
}
