package org.alex_melan.strata.format.container;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Optional;
import org.alex_melan.strata.format.StorageType;
import org.alex_melan.strata.format.StrataFormatException;
import org.alex_melan.strata.format.codec.ChunkCodec;
import org.alex_melan.strata.format.codec.CodecId;
import org.alex_melan.strata.format.codec.DictionaryResolver;
import org.alex_melan.strata.format.codec.EncodedChunk;
import org.alex_melan.strata.format.codec.ZstdDictionary;
import org.alex_melan.strata.format.container.RecordCodec.RecordType;
import org.alex_melan.strata.format.testutil.SampleNbt;
import org.alex_melan.strata.format.testutil.TestDicts;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Ruling R31: a record in the quarantine proves itself, without the region file it came from. */
class RecordImageTest {

    private static final int HEADER = 32;

    /** The record of the chunk in slot (4, 2), cut out of a region file as the plugin does it. */
    private static byte[] record(Path dir, EncodedChunk chunk, int timestamp) throws IOException {
        Path file = dir.resolve("r.0.0.strata");
        Files.deleteIfExists(file);
        try (RegionContainer region = RegionContainer.open(file, 0, 0, ContainerOptions.DEFAULT)) {
            region.write(4, 2, chunk, timestamp);
            ChunkEntry e = region.entry(4, 2).orElseThrow();
            return Arrays.copyOfRange(Files.readAllBytes(file), (int) e.offset(),
                    (int) e.offset() + HEADER + e.bodyLength());
        }
    }

    @Test
    void aWholeRecordProvesItselfWithoutTheNonceOfItsFile(@TempDir Path dir) throws IOException {
        byte[] raw = SampleNbt.chunkLike(1);
        ZstdDictionary dict = TestDicts.trained(StorageType.CHUNK);
        for (EncodedChunk chunk : new EncodedChunk[] {
                ChunkCodec.encode(raw, 0, raw.length, CodecId.ZSTD, 3, dict),
                ChunkCodec.encode(raw, 0, raw.length, CodecId.ZSTD, 3, null),
                ChunkCodec.encode(raw, 0, raw.length, CodecId.RAW, 0, null)}) {
            RecordImage image = RecordImage.parse(record(dir, chunk, 77));

            assertThat(image).isEqualTo(new RecordImage(2 * 32 + 4, 77, chunk, true));
        }
    }

    /** One damaged byte anywhere: the chunk comes out as it was, or not at all. */
    @Test
    void noDamagedByteChangesTheChunk(@TempDir Path dir) throws IOException {
        byte[] raw = Arrays.copyOf(SampleNbt.chunkLike(1), 700);
        ZstdDictionary dict = TestDicts.trained(StorageType.CHUNK);
        DictionaryResolver dicts = id -> id == dict.id() ? Optional.of(dict) : Optional.empty();
        for (CodecId codec : new CodecId[] {CodecId.ZSTD, CodecId.RAW}) {
            byte[] record = record(dir, ChunkCodec.encode(raw, 0, raw.length, codec, 3, dict), 77);
            for (int at = 0; at < record.length; at++) {
                for (int mask : new int[] {1, 0x80, 0xFF}) {
                    byte[] damaged = record.clone();
                    damaged[at] ^= (byte) mask;
                    byte[] decoded;
                    try {
                        RecordImage image = RecordImage.parse(damaged);
                        assertThat(image.verified()).isFalse();
                        assertThat(image.index()).isEqualTo(-1);
                        decoded = ChunkCodec.decode(image.chunk(), dicts);
                    } catch (StrataFormatException e) {
                        assertThat(codec == CodecId.ZSTD && at < HEADER).as("byte %d: %s", at, e).isFalse();
                        continue;
                    }
                    assertThat(codec).as("a raw body has no checksum of its own").isEqualTo(CodecId.ZSTD);
                    assertThat(decoded).as("byte %d", at).isEqualTo(raw);
                }
            }
        }
    }

    @Test
    void whatIsNotTheWholeRecordOfAChunkIsRefused(@TempDir Path dir) throws IOException {
        byte[] raw = SampleNbt.chunkLike(1);
        byte[] record = record(dir, ChunkCodec.encode(raw, 0, raw.length, CodecId.RAW, 3, null), 77);
        for (int length : new int[] {0, 31, 32, 33, record.length - 1}) {
            assertThatThrownBy(() -> RecordImage.parse(Arrays.copyOf(record, length)))
                    .isInstanceOf(StrataFormatException.class)
                    .hasMessageContaining(length < 32 ? "cut short" : "check");
        }
        byte[] tombstone = RecordCodec.encodeRecordHeader(5, RecordType.TOMBSTONE, 0, 3, 0, 1, 0, new byte[0]);
        assertThatThrownBy(() -> RecordImage.parse(tombstone)).isInstanceOf(StrataFormatException.class)
                .hasMessageContaining("holds no chunk");
        byte[] newCodec = RecordCodec.encodeRecordHeader(5, RecordType.CHUNK, 99, 3, 0, 1, 0, new byte[0]);
        assertThatThrownBy(() -> RecordImage.parse(newCodec)).isInstanceOf(StrataFormatException.class)
                .hasMessageContaining("codec");
    }
}
