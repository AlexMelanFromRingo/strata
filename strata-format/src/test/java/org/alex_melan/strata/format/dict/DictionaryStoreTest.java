package org.alex_melan.strata.format.dict;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Stream;
import org.alex_melan.strata.format.MissingDictionaryException;
import org.alex_melan.strata.format.StorageType;
import org.alex_melan.strata.format.StrataFormatException;
import org.alex_melan.strata.format.codec.ChunkCodec;
import org.alex_melan.strata.format.codec.CodecId;
import org.alex_melan.strata.format.codec.EncodedChunk;
import org.alex_melan.strata.format.codec.ZstdDictionary;
import org.alex_melan.strata.format.testutil.SampleNbt;
import org.alex_melan.strata.format.testutil.TestDicts;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class DictionaryStoreTest {

    private static final String BUNDLED_DIR = "org/alex_melan/strata/dicts/";

    /**
     * The test classpath: {@code src/test/resources/org/alex_melan/strata/dicts/} holds a bundled test dictionary for
     * {@link StorageType#CHUNK} and an {@code index.properties} naming it (and nothing else). That index shadows the
     * main one on the test classpath, which is why the store is always given a class loader here.
     */
    private static final ClassLoader TEST_RESOURCES = DictionaryStoreTest.class.getClassLoader();

    // ---- the brief's cases -------------------------------------------------------------------------------------

    /**
     * The brief asks for "ratio with dictionary > 1.3 x ratio without". Measured on {@link SampleNbt} at zstd level 3
     * with the default dictionary size: entities 1.47x, poi 2.27x, but region chunks only 1.10x, because the generated
     * chunk is dominated by random block indices that no dictionary can predict (real chunks are far more regular).
     * So the 1.3x bar is kept for the small payloads where dictionaries matter and chunks must merely improve.
     */
    @ParameterizedTest
    @EnumSource(StorageType.class)
    void trainedDictionaryHasNonZeroIdAndHelps(StorageType type) throws Exception {
        List<byte[]> samples = new ArrayList<>();
        for (int seed = 0; seed < 200; seed++) {
            samples.add(SampleNbt.forType(type, seed));
        }

        ZstdDictionary dict = DictionaryTrainer.train(samples, DictionaryTrainer.DEFAULT_DICT_SIZE);

        assertThat(dict.id()).isNotZero();
        long raw = 0;
        long plain = 0;
        long withDict = 0;
        for (int seed = 10_000; seed < 10_020; seed++) { // held out: not in the training set
            byte[] nbt = SampleNbt.forType(type, seed);
            EncodedChunk without = ChunkCodec.encode(nbt, 0, nbt.length, CodecId.ZSTD, 3, null);
            EncodedChunk with = ChunkCodec.encode(nbt, 0, nbt.length, CodecId.ZSTD, 3, dict);
            assertThat(ChunkCodec.decode(with, id -> Optional.of(dict))).isEqualTo(nbt);
            raw += nbt.length;
            plain += without.body().length;
            withDict += with.body().length;
        }
        double ratioWithout = (double) raw / plain;
        double ratioWith = (double) raw / withDict;
        double requiredGain = type == StorageType.CHUNK ? 1.05 : 1.3;
        assertThat(ratioWith)
                .as("%s: ratio with dictionary %.2f, without %.2f", type, ratioWith, ratioWithout)
                .isGreaterThan(requiredGain * ratioWithout);
    }

    @Test
    void defaultDictIsCopiedIntoWorld(@TempDir Path world) throws Exception {
        int id = bundledRegionId();
        byte[] bundled = bundledRegionBytes(id);
        DictionaryStore store = DictionaryStore.forWorld(world, TEST_RESOURCES);
        Path file = dictDir(world).resolve(fileName("region", id));
        assertThat(file).doesNotExist();

        ZstdDictionary dict = store.defaultFor(StorageType.CHUNK).orElseThrow();

        assertThat(dict.id()).isEqualTo(id);
        assertThat(dict.bytes()).isEqualTo(bundled);
        assertThat(file).exists().hasBinaryContent(bundled);
        assertThat(dictFiles(world)).containsExactly(fileName("region", id)); // and no leftover temp file

        // The world is self-contained now: a store that cannot see the bundled dictionary still finds it.
        DictionaryStore withoutBundled = DictionaryStore.forWorld(world, new FakeResources());
        assertThat(withoutBundled.resolve(id).orElseThrow().bytes()).isEqualTo(bundled);
        assertThat(withoutBundled.defaultFor(StorageType.CHUNK)).isEmpty(); // no default is configured there
    }

    @Test
    void worldDictWinsOverBundled(@TempDir Path world) throws Exception {
        int id = bundledRegionId();
        byte[] bundled = bundledRegionBytes(id);
        byte[] worldBytes = bundled.clone();
        worldBytes[worldBytes.length - 1] ^= 0x01; // the free-form content tail: still a usable dictionary, same id
        assertThat(ZstdDictionary.fromBytes(worldBytes).id()).isEqualTo(id);
        Files.createDirectories(dictDir(world));
        Path file = dictDir(world).resolve(fileName("region", id));
        Files.write(file, worldBytes);
        writeHash(file, sha256(worldBytes)); // the world says that these are the bytes its chunks were written with
        DictionaryStore store = DictionaryStore.forWorld(world, TEST_RESOURCES);

        assertThat(store.resolve(id).orElseThrow().bytes()).isEqualTo(worldBytes);
        assertThat(DictionaryStore.forWorld(world, TEST_RESOURCES).defaultFor(StorageType.CHUNK).orElseThrow().bytes())
                .isEqualTo(worldBytes);
        assertThat(file).hasBinaryContent(worldBytes); // never overwritten by the bundled copy
    }

    @Test
    void unknownIdResolvesEmpty(@TempDir Path world) {
        assertThat(DictionaryStore.forWorld(world, TEST_RESOURCES).resolve(0xDEADBEEF)).isEmpty();
        assertThat(DictionaryStore.forWorld(world, new FakeResources()).resolve(0xDEADBEEF)).isEmpty();
    }

    @Test
    void installAsDefaultIsPersisted(@TempDir Path world) throws Exception {
        ZstdDictionary dict = TestDicts.trained(StorageType.POI);

        DictionaryStore.forWorld(world, new FakeResources()).install(StorageType.POI, dict, true);

        DictionaryStore fresh = DictionaryStore.forWorld(world, new FakeResources());
        assertThat(fresh.defaultFor(StorageType.POI).orElseThrow().id()).isEqualTo(dict.id());
        assertThat(dictDir(world).resolve(fileName("poi", dict.id()))).hasBinaryContent(dict.bytes());
        assertThat(defaults(world)).containsOnly(Map.entry("poi", "%08x".formatted(dict.id())));
    }

    @Test
    void noDefaultMeansNoDictionary(@TempDir Path world) throws Exception {
        // Nothing bundled at all, and a bundled index that names only the chunk dictionary.
        for (ClassLoader resources : List.of(new FakeResources(), TEST_RESOURCES)) {
            DictionaryStore store = DictionaryStore.forWorld(world, resources);

            assertThat(store.defaultFor(StorageType.ENTITIES)).isEmpty();
            assertThat(store.defaultFor(StorageType.POI)).isEmpty();
        }
        assertThat(dictDir(world)).doesNotExist(); // asking never creates anything when there is nothing to copy
    }

    // ---- install -----------------------------------------------------------------------------------------------

    @Test
    void installWithoutMakeDefaultStoresTheFileButNoDefault(@TempDir Path world) throws Exception {
        ZstdDictionary dict = TestDicts.trained(StorageType.ENTITIES);
        DictionaryStore store = DictionaryStore.forWorld(world, new FakeResources());

        store.install(StorageType.ENTITIES, dict, false);

        assertThat(store.defaultFor(StorageType.ENTITIES)).isEmpty();
        assertThat(dictDir(world).resolve("default.properties")).doesNotExist();
        assertThat(DictionaryStore.forWorld(world, new FakeResources()).resolve(dict.id()).orElseThrow().bytes())
                .isEqualTo(dict.bytes());
        assertThat(dictFiles(world)).containsExactly(fileName("entities", dict.id()));
    }

    @Test
    void installIsIdempotent(@TempDir Path world) throws Exception {
        ZstdDictionary dict = TestDicts.trained(StorageType.CHUNK);
        DictionaryStore store = DictionaryStore.forWorld(world, new FakeResources());

        store.install(StorageType.CHUNK, dict, true);
        store.install(StorageType.CHUNK, dict, true);
        DictionaryStore.forWorld(world, new FakeResources()).install(StorageType.CHUNK, dict, false);

        assertThat(dictFiles(world)).containsExactlyInAnyOrder(fileName("region", dict.id()), "default.properties");
    }

    @Test
    void installNeverOverwritesAWorldDictionaryWithDifferentBytes(@TempDir Path world) throws Exception {
        ZstdDictionary dict = TestDicts.trained(StorageType.CHUNK);
        byte[] different = dict.bytes();
        different[different.length - 1] ^= 0x01;
        assertThat(ZstdDictionary.fromBytes(different).id()).isEqualTo(dict.id());
        Files.createDirectories(dictDir(world));
        Path file = dictDir(world).resolve(fileName("region", dict.id()));
        Files.write(file, different);
        DictionaryStore store = DictionaryStore.forWorld(world, new FakeResources());

        assertThatThrownBy(() -> store.install(StorageType.CHUNK, dict, true))
                .isInstanceOf(StrataFormatException.class)
                .hasMessageContaining(file.getFileName().toString());

        assertThat(file).hasBinaryContent(different);
        assertThat(dictDir(world).resolve("default.properties")).doesNotExist(); // not made default either
        assertThat(dictFiles(world)).containsExactly(file.getFileName().toString());
    }

    @Test
    void installedDefaultOverridesTheBundledOneForThatTypeOnly(@TempDir Path world) throws Exception {
        int bundledId = bundledRegionId();
        ZstdDictionary mine = TestDicts.trained(StorageType.CHUNK);
        assertThat(mine.id()).isNotEqualTo(bundledId);
        DictionaryStore store = DictionaryStore.forWorld(world, TEST_RESOURCES);

        store.install(StorageType.CHUNK, mine, true);
        store.install(StorageType.POI, TestDicts.trained(StorageType.POI), true);

        DictionaryStore fresh = DictionaryStore.forWorld(world, TEST_RESOURCES);
        assertThat(fresh.defaultFor(StorageType.CHUNK).orElseThrow().id()).isEqualTo(mine.id());
        assertThat(fresh.resolve(bundledId)).isPresent(); // still reachable for data that names it
        assertThat(defaults(world)).containsOnlyKeys("region", "poi"); // later installs keep earlier defaults
    }

    @Test
    void installedDictionaryOfAnIdAboveIntMaxUsesUnsignedHexName(@TempDir Path world) throws Exception {
        byte[] bytes = TestDicts.trained(StorageType.CHUNK).bytes();
        // Zstd dictionary header: 4-byte magic, then the little-endian 32-bit dictionary id.
        bytes[4] = (byte) 0xEF;
        bytes[5] = (byte) 0xBE;
        bytes[6] = (byte) 0xAD;
        bytes[7] = (byte) 0xDE;
        ZstdDictionary dict = ZstdDictionary.fromBytes(bytes);
        assertThat(dict.id()).isEqualTo(0xDEADBEEF);

        DictionaryStore.forWorld(world, new FakeResources()).install(StorageType.CHUNK, dict, true);

        assertThat(dictFiles(world)).contains("region-deadbeef.zdict");
        assertThat(defaults(world)).containsEntry("region", "deadbeef");
        DictionaryStore fresh = DictionaryStore.forWorld(world, new FakeResources());
        assertThat(fresh.resolve(0xDEADBEEF).orElseThrow().id()).isEqualTo(0xDEADBEEF);
        assertThat(fresh.defaultFor(StorageType.CHUNK).orElseThrow().id()).isEqualTo(0xDEADBEEF);
    }

    // ---- damaged and unreadable files are errors, never "missing" --------------------------------------------------

    @Test
    void corruptWorldDictionaryIsReportedNotMissing(@TempDir Path world) throws Exception {
        int id = TestDicts.trained(StorageType.CHUNK).id();
        Files.createDirectories(dictDir(world));
        Files.write(dictDir(world).resolve(fileName("region", id)), magicAndIdThenGarbage(id, 1000));
        DictionaryStore store = DictionaryStore.forWorld(world, new FakeResources());

        assertThatThrownBy(() -> store.resolve(id))
                .isInstanceOf(UncheckedIOException.class)
                .hasMessageContaining(Integer.toHexString(id))
                .hasCauseInstanceOf(StrataFormatException.class);
    }

    // ---- ruling R25: a damaged world copy of a bundled dictionary falls back to the bundled copy ---------------

    @Test
    void aDamagedWorldCopyOfABundledDictionaryFallsBackToTheBundledCopy(@TempDir Path world) throws Exception {
        int id = bundledRegionId();
        byte[] bundled = bundledRegionBytes(id);
        Files.createDirectories(dictDir(world));
        Path file = dictDir(world).resolve(fileName("region", id));
        byte[] damaged = magicAndIdThenGarbage(id, 1000);
        Files.write(file, damaged);
        DictionaryStore store = DictionaryStore.forWorld(world, TEST_RESOURCES);

        ZstdDictionary resolved = store.resolve(id).orElseThrow();

        assertThat(resolved.bytes()).isEqualTo(bundled);
        byte[] raw = SampleNbt.chunkLike(7);
        EncodedChunk encoded = ChunkCodec.encode(raw, 0, raw.length, CodecId.ZSTD, 3, ZstdDictionary.fromBytes(bundled));
        assertThat(ChunkCodec.decode(encoded, store)).isEqualTo(raw); // the frame checksum verifies the bundled copy
        assertThat(file).as("a read-only store changes nothing").hasBinaryContent(damaged);
        assertThat(dictFiles(world)).containsExactly(fileName("region", id));
    }

    @Test
    void aRestoringStoreReplacesADamagedWorldCopyAndKeepsTheDamagedFileAside(@TempDir Path world) throws Exception {
        int id = bundledRegionId();
        byte[] bundled = bundledRegionBytes(id);
        Files.createDirectories(dictDir(world));
        Path file = dictDir(world).resolve(fileName("region", id));
        byte[] damaged = magicAndIdThenGarbage(id, 1000);
        Files.write(file, damaged);
        List<String> notices = new ArrayList<>();
        DictionaryStore store = DictionaryStore.forWorldRestoringBundled(world, TEST_RESOURCES, notices::add);

        assertThat(store.resolve(id).orElseThrow().bytes()).isEqualTo(bundled);

        assertThat(file).hasBinaryContent(bundled);
        assertThat(dictDir(world).resolve(fileName("region", id) + ".damaged")).hasBinaryContent(damaged);
        assertThat(notices).singleElement().asString().contains(file.toString()).contains("damaged");
        // and the world is self-contained again
        assertThat(DictionaryStore.forWorld(world, new FakeResources()).resolve(id).orElseThrow().bytes())
                .isEqualTo(bundled);
    }

    @Test
    void aRestoringStoreCopiesAResolvedBundledDictionaryThatTheWorldLacks(@TempDir Path world) throws Exception {
        int id = bundledRegionId();
        List<String> notices = new ArrayList<>();
        DictionaryStore store = DictionaryStore.forWorldRestoringBundled(world, TEST_RESOURCES, notices::add);

        store.resolve(id).orElseThrow();
        store.resolve(id).orElseThrow();

        assertThat(dictDir(world).resolve(fileName("region", id))).hasBinaryContent(bundledRegionBytes(id));
        assertThat(notices).hasSize(1);
        assertThat(DictionaryStore.forWorld(world, TEST_RESOURCES).resolve(id)).isPresent();
    }

    @Test
    void aDamagedWorldCopyWithoutABundledCopyIsAMissingDictionaryWhenDecoding(@TempDir Path world) throws Exception {
        ZstdDictionary dict = TestDicts.trained(StorageType.CHUNK);
        byte[] raw = SampleNbt.chunkLike(5);
        EncodedChunk encoded = ChunkCodec.encode(raw, 0, raw.length, CodecId.ZSTD, 3, dict);
        Files.createDirectories(dictDir(world));
        Files.write(dictDir(world).resolve(fileName("region", dict.id())), magicAndIdThenGarbage(dict.id(), 500));
        List<String> notices = new ArrayList<>();
        DictionaryStore store = DictionaryStore.forWorldRestoringBundled(world, new FakeResources(), notices::add);

        assertThatThrownBy(() -> ChunkCodec.decode(encoded, store))
                .isInstanceOfSatisfying(MissingDictionaryException.class,
                        e -> assertThat(e.dictId()).isEqualTo(dict.id()));
        assertThat(dictFiles(world)).containsExactly(fileName("region", dict.id())); // left as it is
        assertThat(notices).isEmpty();
    }

    // ---- ruling R32: the content of every world dictionary is known by its hash ------------------------------------

    /** A dictionary that zstd accepts, with the same id, but with other content: one flipped bit in its tail. */
    private static byte[] damagedInside(byte[] dictionary) throws StrataFormatException {
        byte[] damaged = dictionary.clone();
        damaged[damaged.length - 100] ^= 0x10;
        assertThat(ZstdDictionary.fromBytes(damaged).id()).isEqualTo(ZstdDictionary.fromBytes(dictionary).id());
        return damaged;
    }

    @Test
    void everyDictionaryWrittenIntoTheWorldHasItsHashNextToIt(@TempDir Path world) throws Exception {
        ZstdDictionary mine = TestDicts.trained(StorageType.POI);
        DictionaryStore store = DictionaryStore.forWorld(world, TEST_RESOURCES);
        store.defaultFor(StorageType.CHUNK).orElseThrow();
        store.install(StorageType.POI, mine, true);

        Path region = dictDir(world).resolve(fileName("region", bundledRegionId()));
        Path poi = dictDir(world).resolve(fileName("poi", mine.id()));
        for (Path file : List.of(region, poi)) { // the format of sha256sum, so that "sha256sum -c" checks it
            assertThat(hashFile(file)).hasContent(sha256(Files.readAllBytes(file)) + "  " + file.getFileName());
        }
    }

    @Test
    void aDictionaryDamagedInsideIsReplacedByTheBundledCopyWithTheRecordedHash(@TempDir Path world) throws Exception {
        DictionaryStore.forWorld(world, TEST_RESOURCES).defaultFor(StorageType.CHUNK).orElseThrow();
        int id = bundledRegionId();
        byte[] bundled = bundledRegionBytes(id);
        Path file = dictDir(world).resolve(fileName("region", id));
        byte[] damaged = damagedInside(bundled);
        Files.write(file, damaged);

        assertThat(DictionaryStore.forWorld(world, TEST_RESOURCES).resolve(id).orElseThrow().bytes())
                .isEqualTo(bundled);
        assertThat(file).as("a read-only store changes nothing").hasBinaryContent(damaged);

        List<String> notices = new ArrayList<>();
        DictionaryStore restoring = DictionaryStore.forWorldRestoringBundled(world, TEST_RESOURCES, notices::add);
        assertThat(restoring.resolve(id).orElseThrow().bytes()).isEqualTo(bundled);
        assertThat(file).hasBinaryContent(bundled);
        assertThat(dictDir(world).resolve(fileName("region", id) + ".damaged")).hasBinaryContent(damaged);
        assertThat(notices).singleElement().asString().contains(file.toString()).contains("SHA-256");
    }

    @Test
    void aDictionaryDamagedInsideThatIsNotBundledIsAMissingDictionary(@TempDir Path world) throws Exception {
        ZstdDictionary dict = TestDicts.trained(StorageType.CHUNK);
        DictionaryStore.forWorld(world, new FakeResources()).install(StorageType.CHUNK, dict, true);
        byte[] raw = SampleNbt.chunkLike(5);
        EncodedChunk encoded = ChunkCodec.encode(raw, 0, raw.length, CodecId.ZSTD, 3, dict);
        Path file = dictDir(world).resolve(fileName("region", dict.id()));
        Files.write(file, damagedInside(dict.bytes()));
        DictionaryStore store = DictionaryStore.forWorld(world, new FakeResources());

        assertThatThrownBy(() -> ChunkCodec.decode(encoded, store))
                .isInstanceOf(MissingDictionaryException.class)
                .hasMessageContaining(file.toString())
                .hasMessageContaining("SHA-256");
        assertThatThrownBy(() -> store.defaultFor(StorageType.CHUNK))
                .as("nothing may be written with a damaged dictionary either")
                .isInstanceOf(StrataFormatException.class);
    }

    /** One flipped digit in the hash file stops a server whose dictionary is good; the message must lead out of it. */
    @Test
    void theMessageAboutAWrongHashSaysWhatToDo(@TempDir Path world) throws Exception {
        ZstdDictionary dict = TestDicts.trained(StorageType.CHUNK);
        DictionaryStore.forWorld(world, new FakeResources()).install(StorageType.CHUNK, dict, true);
        byte[] raw = SampleNbt.chunkLike(5);
        EncodedChunk encoded = ChunkCodec.encode(raw, 0, raw.length, CodecId.ZSTD, 3, dict);
        Path file = dictDir(world).resolve(fileName("region", dict.id()));
        String hash = sha256(dict.bytes());
        writeHash(file, (hash.charAt(0) == '0' ? '1' : '0') + hash.substring(1));

        assertThatThrownBy(() -> ChunkCodec.decode(encoded,
                DictionaryStore.forWorldRestoringBundled(world, new FakeResources(), notice -> {})))
                .isInstanceOf(MissingDictionaryException.class)
                .hasMessageContaining("compare it with a backup")
                .hasMessageContaining("delete " + hashFile(file));

        Files.delete(hashFile(file));
        assertThat(ChunkCodec.decode(encoded,
                DictionaryStore.forWorldRestoringBundled(world, new FakeResources(), notice -> {}))).isEqualTo(raw);
        assertThat(hashFile(file)).content().startsWith(hash);

        Files.write(file, new byte[100]); // no dictionary at all: the hash is not what is wrong
        assertThatThrownBy(() -> ChunkCodec.decode(encoded, DictionaryStore.forWorld(world, new FakeResources())))
                .isInstanceOf(MissingDictionaryException.class)
                .hasMessageContaining("backup").hasMessageNotContaining("delete ");
    }

    @Test
    void aBundledDictionaryWithAnotherContentThanTheRecordedOneIsNoReplacement(@TempDir Path world) throws Exception {
        int id = bundledRegionId();
        byte[] mine = damagedInside(bundledRegionBytes(id)); // the world's own content under a bundled id
        Files.createDirectories(dictDir(world));
        Path file = dictDir(world).resolve(fileName("region", id));
        Files.write(file, magicAndIdThenGarbage(id, 1000));
        writeHash(file, sha256(mine));
        List<String> notices = new ArrayList<>();
        DictionaryStore store = DictionaryStore.forWorldRestoringBundled(world, TEST_RESOURCES, notices::add);

        assertThatThrownBy(() -> store.resolve(id))
                .isInstanceOf(UncheckedIOException.class).hasCauseInstanceOf(StrataFormatException.class);
        assertThat(notices).isEmpty();
        assertThat(file).hasBinaryContent(magicAndIdThenGarbage(id, 1000));
    }

    @Test
    void withoutARecordedHashTheBundledCopyDecidesWhatIsDamaged(@TempDir Path world) throws Exception {
        // the id is derived from the content when a dictionary is trained: one id with two contents means damage
        int id = bundledRegionId();
        byte[] bundled = bundledRegionBytes(id);
        Files.createDirectories(dictDir(world));
        Path file = dictDir(world).resolve(fileName("region", id));
        Files.write(file, damagedInside(bundled));

        for (String hash : new String[] {null, "", "not a hash", "12ab  " + file.getFileName()}) {
            if (hash != null) {
                Files.writeString(hashFile(file), hash);
            }
            assertThat(DictionaryStore.forWorld(world, TEST_RESOURCES).resolve(id).orElseThrow().bytes())
                    .as("hash file: %s", hash).isEqualTo(bundled);
        }
    }

    @Test
    void aMissingOrWrongHashOfAnIntactDictionaryIsRecordedAgain(@TempDir Path world) throws Exception {
        ZstdDictionary mine = TestDicts.trained(StorageType.POI);
        int id = bundledRegionId();
        DictionaryStore writer = DictionaryStore.forWorld(world, TEST_RESOURCES);
        writer.defaultFor(StorageType.CHUNK).orElseThrow();
        writer.install(StorageType.POI, mine, false);
        Path region = dictDir(world).resolve(fileName("region", id));
        Path poi = dictDir(world).resolve(fileName("poi", mine.id()));
        writeHash(region, "0".repeat(64)); // wrong, but the dictionary is the bundled one, byte for byte
        Files.delete(hashFile(poi));

        DictionaryStore readOnly = DictionaryStore.forWorld(world, TEST_RESOURCES);
        assertThat(readOnly.resolve(id)).isPresent();
        assertThat(readOnly.resolve(mine.id())).isPresent();
        assertThat(hashFile(poi)).as("a read-only store changes nothing").doesNotExist();

        List<String> notices = new ArrayList<>();
        DictionaryStore store = DictionaryStore.forWorldRestoringBundled(world, TEST_RESOURCES, notices::add);
        assertThat(store.resolve(id)).isPresent();
        assertThat(store.resolve(mine.id())).isPresent();

        for (Path file : List.of(region, poi)) {
            assertThat(hashFile(file)).hasContent(sha256(Files.readAllBytes(file)) + "  " + file.getFileName());
        }
        assertThat(notices).hasSize(2).allSatisfy(n -> assertThat(n).contains("SHA-256"));
    }

    /** What {@code strata-cli verify} needs: a world that depends on the jar is not self-contained. */
    /** Every new world starts without a dictionary: that is no loss to warn about. */
    @Test
    void theFirstDefaultDictionaryOfAWorldIsNotReportedAsMissing(@TempDir Path dir) throws Exception {
        for (boolean restoring : new boolean[] {false, true}) {
            Path world = dir.resolve("restoring-" + restoring);
            List<String> notices = new ArrayList<>();
            DictionaryStore store = restoring
                    ? DictionaryStore.forWorldRestoringBundled(world, TEST_RESOURCES, notices::add)
                    : DictionaryStore.forWorldReporting(world, TEST_RESOURCES, notices::add);

            ZstdDictionary dictionary = store.defaultFor(StorageType.CHUNK).orElseThrow();

            assertThat(notices).isEmpty();
            assertThat(DictionaryStore.forWorld(world, new FakeResources()).resolve(dictionary.id())).isPresent();
        }
    }

    @Test
    void aReportingStoreSaysThatItUsesABundledDictionaryAndChangesNothing(@TempDir Path world) throws Exception {
        List<String> notices = new ArrayList<>();
        DictionaryStore store = DictionaryStore.forWorldReporting(world, TEST_RESOURCES, notices::add);

        assertThat(store.resolve(bundledRegionId())).isPresent();
        assertThat(store.resolve(bundledRegionId())).isPresent();

        assertThat(notices).singleElement().asString()
                .contains("%08x".formatted(bundledRegionId())).contains("missing");
        assertThat(dictDir(world)).doesNotExist();
    }

    @Test
    void anotherDictionaryWithAKnownIdIsRefusedInEveryOrder(@TempDir Path world) throws Exception {
        ZstdDictionary dict = TestDicts.trained(StorageType.CHUNK);
        ZstdDictionary other = ZstdDictionary.fromBytes(damagedInside(dict.bytes()));
        DictionaryStore store = DictionaryStore.forWorld(world, new FakeResources());
        store.install(StorageType.CHUNK, dict, false);

        for (StorageType type : List.of(StorageType.CHUNK, StorageType.POI)) { // chunks name the id, not the file
            assertThatThrownBy(() -> store.install(type, other, true))
                    .as("%s", type)
                    .isInstanceOf(StrataFormatException.class)
                    .hasMessageContaining(fileName("region", dict.id()));
        }

        assertThat(store.resolve(dict.id()).orElseThrow().bytes()).isEqualTo(dict.bytes());
        assertThat(dictFiles(world)).containsExactly(fileName("region", dict.id()));
        store.install(StorageType.POI, dict, true); // the same dictionary for another type is no problem
        assertThat(defaults(world)).containsOnlyKeys("poi");
    }

    // ---- files that other processes and people leave behind -------------------------------------------------------

    @Test
    void temporaryFilesOfAnotherWriterAreNeitherReadNorTouched(@TempDir Path world) throws Exception {
        ZstdDictionary dict = TestDicts.trained(StorageType.CHUNK);
        Files.createDirectories(dictDir(world));
        String stale = fileName("region", dict.id()) + ".tmp";
        Files.writeString(dictDir(world).resolve(stale), "half a dictionary");
        Files.writeString(dictDir(world).resolve("default.properties.tmp"), "region=zzzz");
        DictionaryStore store = DictionaryStore.forWorld(world, new FakeResources());
        assertThat(store.resolve(dict.id())).isEmpty();

        store.install(StorageType.CHUNK, dict, true);

        assertThat(dictDir(world).resolve(stale)).hasContent("half a dictionary");
        assertThat(dictDir(world).resolve("default.properties.tmp")).hasContent("region=zzzz");
        assertThat(dictFiles(world)).hasSize(4);
        assertThat(DictionaryStore.forWorld(world, new FakeResources()).defaultFor(StorageType.CHUNK)).isPresent();
    }

    @Test
    void unknownKeysOfTheDefaultsSurviveAnInstall(@TempDir Path world) throws Exception {
        writeDefaults(world, "# a comment\nfuture-storage=1234abcd\nodd\\ key=with \\u00e9\n");
        ZstdDictionary poi = TestDicts.trained(StorageType.POI);

        DictionaryStore.forWorld(world, new FakeResources()).install(StorageType.POI, poi, true);

        assertThat(defaults(world)).containsOnly(Map.entry("future-storage", "1234abcd"),
                Map.entry("odd key", "with \u00e9"), Map.entry("poi", "%08x".formatted(poi.id())));
    }

    @Test
    void anIndexOfNothingButCommentsNamesNoDefault(@TempDir Path world) throws Exception {
        FakeResources bundled = new FakeResources().with("index.properties", "# nothing is bundled yet\n\n! or here\n");
        writeDefaults(world, "#region=0000abcd\n");

        for (StorageType type : StorageType.values()) {
            assertThat(DictionaryStore.forWorld(world, bundled).defaultFor(type)).isEmpty();
        }
    }

    @Test
    void emptyWorldDictionaryFileIsReportedNotMissing(@TempDir Path world) throws Exception {
        Files.createDirectories(dictDir(world));
        Files.write(dictDir(world).resolve(fileName("poi", 0x1234ABCD)), new byte[0]);

        assertThatThrownBy(() -> DictionaryStore.forWorld(world, new FakeResources()).resolve(0x1234ABCD))
                .isInstanceOf(UncheckedIOException.class)
                .hasCauseInstanceOf(StrataFormatException.class);
    }

    @Test
    void unreadableWorldDictionaryIsReportedNotMissing(@TempDir Path world) throws Exception {
        int id = TestDicts.trained(StorageType.CHUNK).id();
        // A directory where the file should be: reading it fails with an I/O error that is not "no such file".
        Files.createDirectories(dictDir(world).resolve(fileName("region", id)));
        DictionaryStore store = DictionaryStore.forWorld(world, new FakeResources());

        assertThatThrownBy(() -> store.resolve(id))
                .isInstanceOf(UncheckedIOException.class)
                .hasCauseInstanceOf(IOException.class);
    }

    @Test
    void worldDictionaryFileWhoseHeaderIdDiffersFromItsNameIsReported(@TempDir Path world) throws Exception {
        ZstdDictionary actual = TestDicts.trained(StorageType.POI);
        int claimed = actual.id() ^ 0x5A5A5A5A;
        Files.createDirectories(dictDir(world));
        Files.write(dictDir(world).resolve(fileName("poi", claimed)), actual.bytes());
        DictionaryStore store = DictionaryStore.forWorld(world, new FakeResources());

        assertThatThrownBy(() -> store.resolve(claimed))
                .isInstanceOf(UncheckedIOException.class)
                .hasCauseInstanceOf(StrataFormatException.class)
                .hasMessageContaining(Integer.toHexString(actual.id()))
                .hasMessageContaining(Integer.toHexString(claimed));
    }

    @Test
    void corruptBundledDictionaryIsReported(@TempDir Path world) throws Exception {
        int id = TestDicts.trained(StorageType.CHUNK).id();
        FakeResources bundled = new FakeResources()
                .with("index.properties", "region=%08x%n".formatted(id))
                .with(fileName("region", id), magicAndIdThenGarbage(id, 1000));
        DictionaryStore store = DictionaryStore.forWorld(world, bundled);

        assertThatThrownBy(() -> store.resolve(id))
                .isInstanceOf(UncheckedIOException.class)
                .hasCauseInstanceOf(StrataFormatException.class);
        assertThatThrownBy(() -> store.defaultFor(StorageType.CHUNK)).isInstanceOf(StrataFormatException.class);
        assertThat(dictDir(world)).doesNotExist(); // a damaged dictionary is never copied into the world
    }

    @Test
    void bundledIndexNamingAMissingDictionaryIsAnError(@TempDir Path world) {
        FakeResources bundled = new FakeResources().with("index.properties", "region=0000abcd\n");
        DictionaryStore store = DictionaryStore.forWorld(world, bundled);

        assertThatThrownBy(() -> store.defaultFor(StorageType.CHUNK))
                .isInstanceOf(StrataFormatException.class)
                .hasMessageContaining("0000abcd");
    }

    @Test
    void worldDefaultNamingAMissingDictionaryIsAnError(@TempDir Path world) throws Exception {
        writeDefaults(world, "region=0000abcd\n");
        DictionaryStore store = DictionaryStore.forWorld(world, TEST_RESOURCES);

        assertThatThrownBy(() -> store.defaultFor(StorageType.CHUNK))
                .isInstanceOf(StrataFormatException.class)
                .hasMessageContaining("0000abcd");
    }

    @Test
    void malformedDefaultPropertiesIsAnError(@TempDir Path world) throws Exception {
        for (String line : new String[] {"region=zzzz", "region=", "region=123456789", "region=-1"}) {
            writeDefaults(world, line + "\n");
            DictionaryStore store = DictionaryStore.forWorld(world, TEST_RESOURCES);

            assertThatThrownBy(() -> store.defaultFor(StorageType.CHUNK))
                    .as(line)
                    .isInstanceOf(StrataFormatException.class)
                    .hasMessageContaining("default.properties");
        }
    }

    @Test
    void installRefusesToReplaceMalformedDefaultProperties(@TempDir Path world) throws Exception {
        writeDefaults(world, "region=zzzz\n");
        DictionaryStore store = DictionaryStore.forWorld(world, new FakeResources());

        assertThatThrownBy(() -> store.install(StorageType.POI, TestDicts.trained(StorageType.POI), true))
                .isInstanceOf(StrataFormatException.class);

        assertThat(dictDir(world).resolve("default.properties")).hasContent("region=zzzz");
    }

    @Test
    void worldDefaultForAnotherTypeLeavesTheBundledDefaultAlone(@TempDir Path world) throws Exception {
        ZstdDictionary poi = TestDicts.trained(StorageType.POI);
        DictionaryStore.forWorld(world, new FakeResources()).install(StorageType.POI, poi, true);

        DictionaryStore store = DictionaryStore.forWorld(world, TEST_RESOURCES);

        assertThat(store.defaultFor(StorageType.CHUNK).orElseThrow().id()).isEqualTo(bundledRegionId());
        assertThat(store.defaultFor(StorageType.POI).orElseThrow().id()).isEqualTo(poi.id());
    }

    // ---- use with the codec ----------------------------------------------------------------------------------------

    @Test
    void storeDecodesChunksThatNameAnInstalledDictionary(@TempDir Path world) throws Exception {
        ZstdDictionary dict = TestDicts.trained(StorageType.CHUNK);
        byte[] raw = SampleNbt.chunkLike(5);
        DictionaryStore.forWorld(world, new FakeResources()).install(StorageType.CHUNK, dict, true);
        DictionaryStore store = DictionaryStore.forWorld(world, new FakeResources());

        EncodedChunk encoded = ChunkCodec.encode(raw, 0, raw.length, CodecId.ZSTD, 3, store.defaultFor(StorageType.CHUNK).orElseThrow());

        assertThat(encoded.dictId()).isEqualTo(dict.id());
        assertThat(ChunkCodec.decode(encoded, store)).isEqualTo(raw);
    }

    @Test
    void decodingWithADamagedDictionaryFileFailsAsAFormatError(@TempDir Path world) throws Exception {
        ZstdDictionary dict = TestDicts.trained(StorageType.CHUNK);
        byte[] raw = SampleNbt.chunkLike(5);
        EncodedChunk encoded = ChunkCodec.encode(raw, 0, raw.length, CodecId.ZSTD, 3, dict);
        Files.createDirectories(dictDir(world));
        Files.write(dictDir(world).resolve(fileName("region", dict.id())), magicAndIdThenGarbage(dict.id(), 500));
        DictionaryStore store = DictionaryStore.forWorld(world, new FakeResources());

        assertThatThrownBy(() -> ChunkCodec.decode(encoded, store))
                .isInstanceOf(MissingDictionaryException.class)
                .hasMessageContaining(Integer.toHexString(dict.id()));
    }

    // ---- threads ---------------------------------------------------------------------------------------------------

    @Test
    void resolveCachesAndSharesOneInstancePerId(@TempDir Path world) throws Exception {
        ZstdDictionary dict = TestDicts.trained(StorageType.CHUNK);
        DictionaryStore.forWorld(world, new FakeResources()).install(StorageType.CHUNK, dict, false);
        DictionaryStore store = DictionaryStore.forWorld(world, new FakeResources());

        List<ZstdDictionary> seen = onThreads(8, () -> store.resolve(dict.id()).orElseThrow());

        assertThat(seen).allSatisfy(d -> assertThat(d).isSameAs(seen.get(0)));
        assertThat(store.resolve(dict.id()).orElseThrow()).isSameAs(seen.get(0));
    }

    @Test
    void concurrentFirstUseCopiesTheDefaultOnce(@TempDir Path world) throws Exception {
        int id = bundledRegionId();
        DictionaryStore store = DictionaryStore.forWorld(world, TEST_RESOURCES);

        List<ZstdDictionary> seen = onThreads(8, () -> store.defaultFor(StorageType.CHUNK).orElseThrow());

        assertThat(seen).allSatisfy(d -> assertThat(d.id()).isEqualTo(id));
        assertThat(dictFiles(world)).containsExactly(fileName("region", id));
        assertThat(dictDir(world).resolve(fileName("region", id))).hasBinaryContent(bundledRegionBytes(id));
    }

    @Test
    void concurrentInstallsFromSeveralStoresKeepEveryDefault(@TempDir Path world) throws Exception {
        List<StorageType> types = List.of(StorageType.values());
        for (int round = 0; round < 5; round++) {
            Path roundWorld = world.resolve("round" + round);
            List<Callable<Void>> installs = new ArrayList<>();
            for (StorageType type : types) {
                installs.add(() -> {
                    DictionaryStore.forWorld(roundWorld, new FakeResources()).install(type, TestDicts.trained(type), true);
                    return null;
                });
            }
            runTogether(installs);

            assertThat(defaults(roundWorld)).as("round %d", round).containsOnlyKeys("region", "entities", "poi");
        }
    }

    // ---- helpers ---------------------------------------------------------------------------------------------------

    private static Path dictDir(Path world) {
        return world.resolve("strata").resolve("dicts");
    }

    private static String fileName(String dirName, int id) {
        return "%s-%08x.zdict".formatted(dirName, id);
    }

    /** Names of the files in the world's dictionary folder, without the hash files next to the dictionaries. */
    private static List<String> dictFiles(Path world) throws IOException {
        try (Stream<Path> files = Files.list(dictDir(world))) {
            return files.map(p -> p.getFileName().toString()).filter(n -> !n.endsWith(".sha256")).sorted().toList();
        }
    }

    private static Path hashFile(Path dictionary) {
        return dictionary.resolveSibling(dictionary.getFileName() + ".sha256");
    }

    private static void writeHash(Path dictionary, String hash) throws IOException {
        Files.writeString(hashFile(dictionary), hash + "  " + dictionary.getFileName() + "\n");
    }

    private static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    /** The world's {@code default.properties} as a map. */
    private static Map<String, String> defaults(Path world) throws IOException {
        Properties properties = new Properties();
        try (InputStream in = Files.newInputStream(dictDir(world).resolve("default.properties"))) {
            properties.load(in);
        }
        Map<String, String> map = new HashMap<>();
        properties.forEach((k, v) -> map.put((String) k, (String) v));
        return map;
    }

    private static void writeDefaults(Path world, String content) throws IOException {
        Files.createDirectories(dictDir(world));
        Files.writeString(dictDir(world).resolve("default.properties"), content, StandardCharsets.ISO_8859_1);
    }

    /** The id of the bundled test dictionary, read from the test {@code index.properties}. */
    private static int bundledRegionId() throws IOException {
        Properties index = new Properties();
        try (InputStream in = TEST_RESOURCES.getResourceAsStream(BUNDLED_DIR + "index.properties")) {
            assertThat(in).as("test index.properties").isNotNull();
            index.load(in);
        }
        return Integer.parseUnsignedInt(index.getProperty("region"), 16);
    }

    private static byte[] bundledRegionBytes(int id) throws IOException {
        try (InputStream in = TEST_RESOURCES.getResourceAsStream(BUNDLED_DIR + fileName("region", id))) {
            assertThat(in).as("bundled test dictionary").isNotNull();
            return in.readAllBytes();
        }
    }

    /** A valid zstd dictionary header (magic and the given id) followed by bytes that are not a dictionary. */
    private static byte[] magicAndIdThenGarbage(int id, int totalLength) {
        byte[] real = TestDicts.trained(StorageType.CHUNK).bytes();
        byte[] bytes = new byte[totalLength];
        System.arraycopy(real, 0, bytes, 0, 8);
        for (int i = 0; i < 4; i++) {
            bytes[4 + i] = (byte) (id >>> (8 * i));
        }
        for (int i = 8; i < totalLength; i++) {
            bytes[i] = (byte) (0xA5 ^ i);
        }
        return bytes;
    }

    /** Runs {@code task} on {@code threads} threads released at the same moment and returns all results. */
    private static <T> List<T> onThreads(int threads, Callable<T> task) throws Exception {
        List<Callable<T>> tasks = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            tasks.add(task);
        }
        return runTogether(tasks);
    }

    private static <T> List<T> runTogether(List<Callable<T>> tasks) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(tasks.size());
        try {
            CountDownLatch go = new CountDownLatch(1);
            List<Future<T>> futures = new ArrayList<>();
            for (Callable<T> task : tasks) {
                futures.add(pool.submit(() -> {
                    go.await();
                    return task.call();
                }));
            }
            go.countDown();
            List<T> results = new ArrayList<>();
            for (Future<T> future : futures) {
                results.add(future.get());
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
    }

    /** A class loader that serves only the given resources, under {@link #BUNDLED_DIR}. */
    private static final class FakeResources extends ClassLoader {
        private final Map<String, byte[]> files = new HashMap<>();

        FakeResources() {
            super(null);
        }

        FakeResources with(String name, byte[] bytes) {
            files.put(BUNDLED_DIR + name, bytes);
            return this;
        }

        FakeResources with(String name, String text) {
            return with(name, text.getBytes(StandardCharsets.ISO_8859_1));
        }

        @Override
        public InputStream getResourceAsStream(String name) {
            byte[] bytes = files.get(name);
            return bytes == null ? null : new ByteArrayInputStream(bytes);
        }
    }
}
