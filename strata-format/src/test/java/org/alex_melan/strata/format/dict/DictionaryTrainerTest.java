package org.alex_melan.strata.format.dict;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import org.alex_melan.strata.format.StrataFormatException;
import org.alex_melan.strata.format.codec.ZstdDictionary;
import org.alex_melan.strata.format.testutil.SampleNbt;
import org.junit.jupiter.api.Test;

class DictionaryTrainerTest {

    private static List<byte[]> chunkSamples(int count) {
        List<byte[]> samples = new ArrayList<>();
        for (int seed = 0; seed < count; seed++) {
            samples.add(SampleNbt.chunkLike(seed));
        }
        return samples;
    }

    @Test
    void defaultSizeIs110KiB() {
        assertThat(DictionaryTrainer.DEFAULT_DICT_SIZE).isEqualTo(112_640);
    }

    @Test
    void trainedDictionaryIsUsableAndNoLargerThanRequested() throws Exception {
        ZstdDictionary dict = DictionaryTrainer.train(chunkSamples(100), 16 * 1024);

        assertThat(dict.id()).isNotZero();
        assertThat(dict.bytes().length).isBetween(1024, 16 * 1024);
        assertThat(ZstdDictionary.fromBytes(dict.bytes()).id()).isEqualTo(dict.id());
    }

    @Test
    void trainingWithTheDefaultSizeNeedsNoSizeArgument() throws Exception {
        assertThat(DictionaryTrainer.train(chunkSamples(100)).id()).isNotZero();
    }

    @Test
    void trainingDoesNotChangeTheSamples() throws Exception {
        List<byte[]> samples = chunkSamples(50);
        List<byte[]> copies = samples.stream().map(byte[]::clone).toList();

        DictionaryTrainer.train(samples, 16 * 1024);

        assertThat(samples).hasSize(copies.size());
        for (int i = 0; i < samples.size(); i++) {
            assertThat(samples.get(i)).isEqualTo(copies.get(i));
        }
    }

    @Test
    void tooFewSamplesAreRejected() {
        for (int count : new int[] {0, 1, 9}) {
            assertThatThrownBy(() -> DictionaryTrainer.train(chunkSamples(count), 16 * 1024))
                    .as("%d samples", count)
                    .isInstanceOf(StrataFormatException.class)
                    .hasMessageContaining("samples");
        }
    }

    @Test
    void ordinaryZstdTrainerFailuresAreFormatExceptions() {
        // Far below what the zstd trainer accepts.
        assertThatThrownBy(() -> DictionaryTrainer.train(chunkSamples(50), 64))
                .isInstanceOf(StrataFormatException.class)
                .hasMessageContaining("training");
        // Nothing to learn from.
        List<byte[]> empties = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            empties.add(new byte[0]);
        }
        assertThatThrownBy(() -> DictionaryTrainer.train(empties, 16 * 1024)).isInstanceOf(StrataFormatException.class);
    }

    /** A chunk could not name such a dictionary: id 0 stands for "no dictionary". */
    @Test
    void aTrainingResultWithoutAnIdIsNotADictionary() {
        for (byte[] bytes : List.of(SampleNbt.chunkLike(1), new byte[0])) { // raw content, no zstd dictionary header
            assertThatThrownBy(() -> DictionaryTrainer.usable(bytes))
                    .isInstanceOf(StrataFormatException.class)
                    .hasMessageContaining("training")
                    .hasMessageContaining("id");
        }
    }

    @Test
    void nonPositiveDictionarySizeIsAProgrammingError() {
        assertThatThrownBy(() -> DictionaryTrainer.train(chunkSamples(20), 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> DictionaryTrainer.train(chunkSamples(20), -5))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
