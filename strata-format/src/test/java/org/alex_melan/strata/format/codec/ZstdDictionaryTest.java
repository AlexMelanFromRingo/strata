package org.alex_melan.strata.format.codec;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Optional;
import java.util.Random;
import org.alex_melan.strata.format.StorageType;
import org.alex_melan.strata.format.StrataFormatException;
import org.alex_melan.strata.format.testutil.SampleNbt;
import org.alex_melan.strata.format.testutil.TestDicts;
import org.junit.jupiter.api.Test;

class ZstdDictionaryTest {

    @Test
    void dictionaryWithoutAnIdIsRejected() {
        // Not a zstd dictionary (no magic number), so it has no id and could never be resolved on decode.
        assertThatThrownBy(() -> new ZstdDictionary(new byte[] {1, 2, 3, 4, 5, 6, 7, 8}))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void dictionaryIsImmutableAndReportsItsId() {
        ZstdDictionary dict = TestDicts.trained(StorageType.CHUNK);
        byte[] bytes = dict.bytes();
        byte original = bytes[100];
        bytes[100] ^= 0x55;

        assertThat(dict.id()).isNotZero();
        assertThat(dict.bytes()[100]).isEqualTo(original);
        assertThat(new ZstdDictionary(dict.bytes()).id()).isEqualTo(dict.id());
    }

    /** Valid zstd dictionary magic and a non-zero id, followed by bytes that are not a dictionary. */
    private static byte[] magicAndIdThenGarbage(int totalLength) {
        byte[] real = TestDicts.trained(StorageType.CHUNK).bytes();
        byte[] bytes = new byte[totalLength];
        System.arraycopy(real, 0, bytes, 0, Math.min(8, totalLength));
        for (int i = 8; i < totalLength; i++) {
            bytes[i] = (byte) (0xA5 ^ i);
        }
        return bytes;
    }

    @Test
    void dictionaryWithValidHeaderButGarbageBodyIsRejectedAtConstruction() {
        for (int length : new int[] {8, 9, 64, 1000, 20_000}) {
            byte[] bytes = magicAndIdThenGarbage(length);

            assertThatThrownBy(() -> new ZstdDictionary(bytes))
                    .as("%d bytes", length)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("dictionary");
        }
    }

    @Test
    void fromBytesReportsUnusableDictionariesAsStrataFormatException() throws Exception {
        assertThatThrownBy(() -> ZstdDictionary.fromBytes(magicAndIdThenGarbage(1000)))
                .isInstanceOf(StrataFormatException.class)
                .hasMessageContaining("dictionary")
                .hasCauseInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ZstdDictionary.fromBytes(new byte[] {1, 2, 3}))
                .isInstanceOf(StrataFormatException.class);
        assertThatThrownBy(() -> ZstdDictionary.fromBytes(new byte[0])).isInstanceOf(StrataFormatException.class);

        ZstdDictionary good = TestDicts.trained(StorageType.CHUNK);
        assertThat(ZstdDictionary.fromBytes(good.bytes()).id()).isEqualTo(good.id());
    }

    @Test
    @org.junit.jupiter.api.Tag("exhaustive")
    void aDictionaryThatConstructsAlwaysEncodesAndDecodesWhateverTheDamage() throws Exception {
        // Damage the tables at the front of a real dictionary. Either it is rejected up front with an
        // IllegalArgumentException, or it is fully usable for both directions: nothing else may ever escape.
        byte[] real = TestDicts.trained(StorageType.CHUNK).bytes();
        byte[] raw = SampleNbt.chunkLike(321);
        Random rnd = new Random(7);
        int accepted = 0;
        int rejected = 0;

        for (int i = 0; i < 300; i++) {
            byte[] damaged = real.clone();
            int hits = 1 + rnd.nextInt(3);
            for (int h = 0; h < hits; h++) {
                damaged[8 + rnd.nextInt(900)] ^= (byte) (1 + rnd.nextInt(255));
            }
            ZstdDictionary dict;
            try {
                dict = new ZstdDictionary(damaged);
            } catch (IllegalArgumentException e) {
                rejected++;
                continue;
            }
            accepted++;
            EncodedChunk e = ChunkCodec.encode(raw, 0, raw.length, CodecId.ZSTD, 1 + i % 5, dict);
            assertThat(ChunkCodec.decode(e, id -> Optional.of(dict))).as("damage #%d", i).isEqualTo(raw);
        }
        assertThat(rejected).as("damage rejected at construction").isPositive();
        assertThat(accepted).as("damage that still yields a usable dictionary").isPositive();
    }
}
