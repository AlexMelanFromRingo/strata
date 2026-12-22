package org.alex_melan.strata.cli;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import org.alex_melan.strata.format.StorageType;
import org.alex_melan.strata.format.codec.ChunkCodec;
import org.alex_melan.strata.format.codec.CodecId;
import org.alex_melan.strata.format.codec.EncodedChunk;
import org.alex_melan.strata.format.codec.ZstdDictionary;
import org.alex_melan.strata.format.dict.DictionaryStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The dictionaries bundled in strata-format's jar (Task 14): its {@code index.properties} names one per storage type,
 * each is present next to it and loads, and a new world gets exactly those as its defaults. This test lives here and
 * not in strata-format, whose test resources hold a test-only {@code index.properties} at the same classpath path
 * that shadows the real one there.
 */
class BundledDictionariesTest {

    private static final String DIR = "org/alex_melan/strata/dicts/";

    private static byte[] resource(String name) throws IOException {
        try (InputStream in = DictionaryStore.class.getClassLoader().getResourceAsStream(DIR + name)) {
            assertThat(in).as("bundled resource " + DIR + name).isNotNull();
            return in.readAllBytes();
        }
    }

    @Test
    void indexNamesThreePresentLoadableDictionariesThatANewWorldGets(@TempDir Path world) throws IOException {
        Properties index = new Properties();
        index.load(new java.io.StringReader(new String(resource("index.properties"), StandardCharsets.ISO_8859_1)));
        DictionaryStore store = DictionaryStore.forWorld(world);
        Set<Integer> ids = new HashSet<>();
        byte[] sample = "{\"a strata test payload\": [1, 2, 3, 4, 5, 6, 7, 8, 9]}".repeat(50)
                .getBytes(StandardCharsets.UTF_8);

        for (StorageType type : StorageType.values()) {
            String id = index.getProperty(type.dirName());
            assertThat(id).as("index.properties names a dictionary for " + type.dirName()).matches("[0-9a-f]{8}");
            ZstdDictionary bundled = ZstdDictionary.fromBytes(resource(type.dirName() + "-" + id + ".zdict"));
            assertThat(bundled.id()).isEqualTo(Integer.parseUnsignedInt(id, 16));
            ids.add(bundled.id());

            Optional<ZstdDictionary> chosen = store.defaultFor(type);
            assertThat(chosen).as("default for " + type.dirName()).isPresent();
            assertThat(chosen.get().id()).isEqualTo(bundled.id());
            assertThat(world.resolve("strata/dicts/" + type.dirName() + "-" + id + ".zdict"))
                    .as("copied into the world").exists();
            assertThat(Files.readAllBytes(world.resolve("strata/dicts/" + type.dirName() + "-" + id + ".zdict")))
                    .isEqualTo(bundled.bytes());

            EncodedChunk encoded = ChunkCodec.encode(sample, 0, sample.length, CodecId.ZSTD, 3, bundled);
            assertThat(encoded.dictId()).isEqualTo(bundled.id());
            assertThat(ChunkCodec.decode(encoded, store)).isEqualTo(sample);
        }
        assertThat(ids).as("one dictionary per storage type").hasSize(3);
    }
}
