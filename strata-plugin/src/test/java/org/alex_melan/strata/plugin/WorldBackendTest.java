package org.alex_melan.strata.plugin;

import static org.alex_melan.strata.plugin.TestSupport.NOW;
import static org.alex_melan.strata.plugin.TestSupport.config;
import static org.alex_melan.strata.plugin.TestSupport.payload;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import org.alex_melan.strata.format.StorageType;
import org.alex_melan.strata.format.StrataFormatException;
import org.alex_melan.strata.format.codec.ChunkCodec;
import org.alex_melan.strata.format.codec.EncodedChunk;
import org.alex_melan.strata.format.codec.ZstdDictionary;
import org.alex_melan.strata.format.dict.DictionaryStore;
import org.alex_melan.strata.plugin.TestSupport.CapturedLog;
import org.alex_melan.strata.plugin.TestSupport.FakeShutdown;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WorldBackendTest {

    @TempDir
    Path tmp;

    private final CapturedLog log = new CapturedLog();

    private StrataBackend strata(Mode mode) {
        return new StrataBackend(config(mode), log.logger(), new FakeShutdown(), () -> NOW);
    }

    @Test
    void theDefaultDictionaryIsResolvedOncePerType() throws IOException {
        Path world = Files.createDirectories(tmp.resolve("world"));
        ZstdDictionary dict = TestSupport.trainDictionary(1_000);
        DictionaryStore.forWorld(world).install(StorageType.CHUNK, dict, true);

        WorldBackend backend = strata(Mode.LAZY).world(world);
        ChunkEncoder encoder = backend.encoder(StorageType.CHUNK);
        assertThat(encoder.dictId()).isEqualTo(dict.id());
        // the world names no default for entities and poi: the dictionaries bundled in the jar are used
        DictionaryStore bundled = DictionaryStore.forWorld(Files.createDirectories(tmp.resolve("other")));
        for (StorageType type : new StorageType[] {StorageType.ENTITIES, StorageType.POI}) {
            assertThat(backend.encoder(type).dictId()).as(type.dirName()).isNotZero()
                    .isEqualTo(bundled.defaultFor(type).orElseThrow().id());
        }

        // The choice is not re-read per chunk: changing the world's default afterwards does not change the encoder.
        Files.delete(world.resolve("strata/dicts/default.properties"));
        assertThat(backend.encoder(StorageType.CHUNK)).isSameAs(encoder);
        byte[] raw = payload(5, 2_000);
        EncodedChunk chunk = backend.encoder(StorageType.CHUNK).encode(raw, 0, raw.length);
        assertThat(chunk.dictId()).isEqualTo(dict.id());
        assertThat(ChunkCodec.decode(chunk, backend.dictionaries())).isEqualTo(raw);
    }

    @Test
    void aBrokenDefaultDictionaryChoiceFailsTheWorld() throws IOException {
        Path world = Files.createDirectories(tmp.resolve("world"));
        Files.createDirectories(world.resolve("strata/dicts"));
        Files.writeString(world.resolve("strata/dicts/default.properties"), "region=0bad1d\n");

        assertThatThrownBy(() -> strata(Mode.LAZY).world(world)).isInstanceOf(StrataFormatException.class);
    }

    @Test
    void oneBackendPerWorldRoot() throws IOException {
        Path world = Files.createDirectories(tmp.resolve("world"));
        StrataBackend strata = strata(Mode.STRATA_ONLY);

        WorldBackend a = strata.world(world);
        WorldBackend b = strata.world(tmp.resolve("world/region/.."));

        assertThat(b).isSameAs(a);
        assertThat(a.mode()).isEqualTo(Mode.STRATA_ONLY);
        assertThat(strata.existingWorld(world)).containsSame(a);
        assertThat(strata.existingWorld(tmp.resolve("other"))).isEmpty();
        assertThat(strata.worlds()).containsExactly(a);
    }

    @Test
    void worldRootIsTheNearestFolderWithLevelDat() throws IOException {
        Path world = Files.createDirectories(tmp.resolve("world"));
        Files.writeString(world.resolve("level.dat"), "x");
        Path nether = Files.createDirectories(world.resolve("dimensions/minecraft/the_nether"));
        Path legacy = Files.createDirectories(tmp.resolve("world_nether"));
        Files.writeString(legacy.resolve("level.dat"), "x");
        Path legacyDim = Files.createDirectories(legacy.resolve("DIM-1"));

        assertThat(StrataBackend.worldRootOf(world)).isEqualTo(world.toAbsolutePath().normalize());
        assertThat(StrataBackend.worldRootOf(nether)).isEqualTo(world.toAbsolutePath().normalize());
        assertThat(StrataBackend.worldRootOf(legacyDim)).isEqualTo(legacy.toAbsolutePath().normalize());
    }

    @Test
    void aNewWorldWithoutLevelDatIsFoundByItsSessionLock() throws IOException {
        Path world = Files.createDirectories(tmp.resolve("fresh"));
        Files.writeString(world.resolve("session.lock"), "");
        Path end = Files.createDirectories(world.resolve("dimensions/minecraft/the_end"));
        Path lonely = Files.createDirectories(tmp.resolve("lonely/dimensions/x/y"));

        assertThat(StrataBackend.worldRootOf(end)).isEqualTo(world.toAbsolutePath().normalize());
        assertThat(StrataBackend.worldRootOf(lonely)).isEqualTo(lonely.toAbsolutePath().normalize());
    }

    @Test
    void encodersUseTheConfiguredLevelAndVerification() throws IOException {
        Path world = Files.createDirectories(tmp.resolve("world"));
        StrataConfig cfg = new StrataConfig(Mode.LAZY, 12, false, 256, 0.25, 262_144, java.util.List.of("*"),
                Compatibility.FINGERPRINT, CorruptChunkPolicy.QUARANTINE);
        WorldBackend backend = new StrataBackend(cfg, log.logger(), new FakeShutdown(), () -> NOW).world(world);

        ChunkEncoder encoder = backend.encoder(StorageType.POI);
        assertThat(encoder.level()).isEqualTo(12);
        assertThat(encoder.verifyWrites()).isFalse();
        assertThat(encoder.type()).isEqualTo(StorageType.POI);
        assertThat(Optional.ofNullable(backend.dictionaries())).isPresent();
    }
}
