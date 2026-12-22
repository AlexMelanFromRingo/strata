package org.alex_melan.strata.format.codec.dense;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import org.alex_melan.strata.format.MissingDictionaryException;
import org.alex_melan.strata.format.StrataFormatException;
import org.alex_melan.strata.format.codec.dense.DenseModelTrainer.Sample;
import org.alex_melan.strata.format.codec.dense.TestChunks.Shape;
import org.junit.jupiter.api.Test;

class DenseModelTest {

    @Test
    void theBundledModelIsWhatItsNameSays() throws StrataFormatException {
        DenseModel model = DenseModels.newest();
        assertThat(model.id()).isNotZero();
        assertThat(DenseModels.byId(model.id())).isSameAs(model);
        assertThat(DenseModel.load(model.toBytes()).id()).isEqualTo(model.id());
        DenseModels.loadAll();
        assertThat(DenseModels.newest()).isSameAs(model);
    }

    @Test
    void anUnknownModelIsMissingAndNotDamage() {
        assertThatThrownBy(() -> DenseModels.byId(0x12345678))
                .isInstanceOf(MissingDictionaryException.class)
                .hasMessageContaining("12345678")
                .hasMessageContaining("newer version");
    }

    @Test
    void damagedFilesAreRefused() throws StrataFormatException {
        byte[] file = DenseModels.newest().toBytes();
        assertThatThrownBy(() -> DenseModel.load(new byte[0])).isInstanceOf(StrataFormatException.class);
        assertThatThrownBy(() -> DenseModel.load(new byte[100])).isInstanceOf(StrataFormatException.class);
        assertThatThrownBy(() -> DenseModel.load(Arrays.copyOf(file, file.length / 2)))
                .isInstanceOf(StrataFormatException.class);
        Random rnd = new Random(1);
        int id = DenseModels.newest().id();
        for (int i = 0; i < 20; i++) {
            byte[] damaged = file.clone();
            damaged[i < 12 ? i : rnd.nextInt(file.length)] ^= 1;
            try {
                assertThat(DenseModel.load(damaged).id()).as("damage that still loads changes the id").isNotEqualTo(id);
            } catch (StrataFormatException e) {
                // refused, just as well
            }
        }
    }

    @Test
    void trainingGivesTheSameModelWhateverTheNumberOfThreads() throws IOException {
        String states = """
                minecraft:air\t3\t0\t0\t0
                minecraft:cave_air\t3\t0\t0\t0
                minecraft:stone\t5\t15\t0\t0
                minecraft:deepslate[axis=y]\t5\t15\t0\t0
                minecraft:dirt\t5\t15\t0\t0
                minecraft:bedrock\t5\t15\t0\t0
                minecraft:grass_block[snowy=false]\t5\t15\t0\t0""";
        List<Sample> samples = new ArrayList<>();
        for (int seed = 0; seed < 25; seed++) {
            samples.add(new Sample(
                    TestChunks.bytes(TestChunks.chunk(seed, Shape.SMALL)), TestChunks.WORLD_SEED));
        }
        List<String> log = new ArrayList<>();
        DenseModel one = new DenseModelTrainer(states.getBytes("UTF-8"), 1, log::add).train(samples);
        DenseModel four = new DenseModelTrainer(states.getBytes("UTF-8"), 4, log::add).train(samples);

        assertThat(four.id()).isEqualTo(one.id());
        assertThat(log).isNotEmpty();

        byte[] raw = TestChunks.bytes(TestChunks.chunk(1000, Shape.SMALL));
        byte[] body = DenseCodec.encode(raw, one, TestChunks.WORLD_SEED);
        assertThat(body).isNotNull();
        assertThat(DenseCodec.decode(body, raw.length, DenseModel.load(one.toBytes()))).hasSize(raw.length);
        assertThat(body.length).isLessThan(DenseCodec.encode(raw, one, null).length);
    }
}
