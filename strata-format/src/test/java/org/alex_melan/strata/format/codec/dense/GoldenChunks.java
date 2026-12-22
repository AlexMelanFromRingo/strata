package org.alex_melan.strata.format.codec.dense;

import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;
import org.alex_melan.strata.format.codec.dense.TestChunks.Shape;
import org.alex_melan.strata.format.nbt.CompoundTag;
import org.junit.jupiter.params.provider.Arguments;

/**
 * Writes {@code golden-unusual-<model id>.bin}: invented chunks that together use every part of the dense format. Needed
 * once for every new model, before the first release with it, and never again: the file proves that later builds still
 * read what that release wrote.
 *
 * <pre>java -cp (test runtime class path of strata-format) org.alex_melan.strata.format.codec.dense.GoldenChunks DIR</pre>
 */
final class GoldenChunks {

    private GoldenChunks() {}

    public static void main(String[] args) throws IOException {
        DenseModel model = DenseModels.newest();
        List<byte[]> raws = new ArrayList<>();
        for (CompoundTag chunk : chunks()) {
            raws.add(TestChunks.bytes(chunk));
        }
        Path file = Path.of(args[0], String.format("golden-unusual-%08x.bin", model.id()));
        try (DataOutputStream out = new DataOutputStream(Files.newOutputStream(file))) {
            out.writeInt(raws.size());
            for (byte[] raw : raws) {
                byte[] body = Objects.requireNonNull(DenseCodec.encode(raw, model, TestChunks.WORLD_SEED));
                out.writeInt(raw.length);
                out.writeInt(body.length);
                out.write(body);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static List<CompoundTag> chunks() {
        List<CompoundTag> chunks = new ArrayList<>();
        DenseCodecTest.shapes().forEach(shape -> {
            for (int seed = 100; seed < 103; seed++) {
                chunks.add(TestChunks.chunk(seed, shape));
            }
        });
        for (Arguments unusual : DenseCodecTest.unusualChunks().toList()) {
            CompoundTag chunk = TestChunks.chunk(7, Shape.SMALL);
            ((Consumer<CompoundTag>) unusual.get()[1]).accept(chunk);
            chunks.add(chunk);
        }
        return chunks;
    }
}
