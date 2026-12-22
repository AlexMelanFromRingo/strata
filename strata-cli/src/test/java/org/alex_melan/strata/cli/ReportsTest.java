package org.alex_melan.strata.cli;

import static org.alex_melan.strata.cli.ConvertExportTest.NO_SYNC;
import static org.alex_melan.strata.cli.ConvertExportTest.POI;
import static org.alex_melan.strata.cli.ConvertExportTest.REGION;
import static org.alex_melan.strata.cli.ConvertExportTest.file;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import org.alex_melan.strata.format.StorageType;
import org.alex_melan.strata.format.container.RegionContainer;
import org.alex_melan.strata.format.dict.DictionaryStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** What the commands say about damage: once, about the right file, and never as if nothing had happened. */
class ReportsTest {

    @Test
    void statsReportsAnUnreadableMcaOnceAndStillCountsItsStrata(@TempDir Path w) throws IOException {
        TestWorlds.synthetic(w);
        assertThat(CliRun.of("convert", w, "--keep-original").exit()).isZero();
        CliRun sound = CliRun.of("stats", w);
        Files.write(file(w, REGION, -1, 0, "mca"), new byte[100]);

        CliRun stats = CliRun.of("stats", w);

        assertThat(stats.exit()).isEqualTo(1);
        assertThat(stats.err().lines()).singleElement().asString()
                .isEqualTo("error: " + REGION + "/r.-1.0.mca: truncated region header (100 of 8192 bytes)");
        assertThat(codecs(stats, "region")).as("every record is counted").isEqualTo(codecs(sound, "region"));
        assertThat(stats.out().lines().filter(l -> l.startsWith("region")).toList()).singleElement().asString()
                .containsPattern("^region\\s+4\\s+99\\s"); // 41 + 25 + 25 + 8
    }

    private static String codecs(CliRun stats, String type) {
        String row = stats.out().lines().filter(l -> l.startsWith(type)).findFirst().orElseThrow();
        return row.substring(row.indexOf("zstd"));
    }

    @Test
    void verifySaysThatTheWorldLostItsDictionary(@TempDir Path w) throws IOException {
        TestWorlds.synthetic(w);
        assertThat(CliRun.of("convert", w).err()).as("a new world gets its dictionaries without a word").isEmpty();
        assertThat(CliRun.of("verify", w).err()).isEmpty();
        try (Stream<Path> files = Files.list(w.resolve("strata/dicts"))) {
            for (Path file : files.filter(p -> p.getFileName().toString().startsWith("region-")).toList()) {
                Files.delete(file);
            }
        }

        CliRun verify = CliRun.of("verify", w);

        assertThat(verify.exit()).as("the bundled copy reads them: " + verify.all()).isZero();
        assertThat(verify.err().lines()).singleElement().asString().startsWith("warning: ")
                .contains("is missing from").contains("not self-contained");
    }

    @Test
    void trainDictMakesNoDefaultOfADictionaryThatSawOnlyAPartOfTheWorld(@TempDir Path w) throws IOException {
        TestWorlds.synthetic(w);
        DictionaryStore store = DictionaryStore.forWorld(w);
        int before = store.defaultFor(StorageType.CHUNK).orElseThrow().id();
        Files.write(file(w, REGION, -1, 0, "mca"), new byte[100]);

        CliRun train = CliRun.of("train-dict", w, "--type", "region", "--size", "8192", "--set-default");

        assertThat(train.exit()).isEqualTo(1);
        assertThat(train.out()).contains("Trained dictionary").doesNotContain("is now the default");
        assertThat(train.err()).contains("was not made the default");
        assertThat(DictionaryStore.forWorld(w).defaultFor(StorageType.CHUNK).orElseThrow().id()).isEqualTo(before);
    }

    @Test
    void crashDamageIsReportedWithThePathInTheWorld(@TempDir Path w) throws IOException {
        TestWorlds.synthetic(w);
        assertThat(CliRun.of("convert", w).exit()).isZero();
        Path strata = file(w, REGION, -1, 0, "strata");
        byte[] bytes = Files.readAllBytes(strata);
        bytes[25] ^= 1; // the file header fails its checksum
        Files.write(strata, bytes);

        CliRun verify = CliRun.of("verify", w);

        assertThat(verify.exit()).isZero();
        assertThat(verify.err()).startsWith("warning: " + REGION + "/r.-1.0.strata: ").doesNotContain(w.toString());
    }

    @Test
    void anMccWithoutAnMcaIsNotBlamedOnAHeader(@TempDir Path w) throws IOException {
        TestWorlds.synthetic(w);
        assertThat(CliRun.of("convert", w).exit()).isZero();
        Files.write(w.resolve(REGION).resolve("c.33.33.mcc"), new byte[] {1}); // region (1, 1) has no file at all
        Files.write(w.resolve(REGION).resolve("c.0.0.mcc"), new byte[] {1});
        try (RegionContainer container = RegionContainer.open(file(w, REGION, 0, 0, "strata"), 0, 0, NO_SYNC)) {
            assertThat(container.entry(0, 0)).isEmpty();
        }

        CliRun convert = CliRun.of("convert", w);

        assertThat(convert.exit()).isEqualTo(1);
        assertThat(convert.err()).contains(REGION + "/c.0.0.mcc: there is no r.0.0.mca")
                .doesNotContain("a damaged header");
    }

    /** What was not removed is said, and the summary does not claim the contrary. */
    @Test
    void convertSaysWhichOriginalsAreLeft(@TempDir Path w) throws IOException {
        TestWorlds.synthetic(w);
        assertThat(CliRun.of("convert", w, "--keep-original").exit()).isZero();

        CliRun convert = CliRun.with(cli -> CliRun.command(cli, "convert", ConvertCommand.class).deleter = file -> {
            if (List.of(POI + "/r.0.0.mca", REGION + "/c.5.7.mcc")
                    .contains(w.relativize(file).toString().replace('\\', '/'))) {
                throw new IOException("busy");
            }
            return Files.deleteIfExists(file);
        }, "convert", w);

        assertThat(convert.exit()).isEqualTo(1);
        assertThat(convert.err()).contains(POI + "/r.0.0.mca: nothing needs this file any more, but it was not removed")
                .contains(REGION + "/c.5.7.mcc: no longer needed, but it could not be removed: busy");
        assertThat(convert.out()).contains("2 regions are in .strata files, but their originals were not all removed")
                .doesNotContain("their originals were removed");
        CliRun again = CliRun.of("convert", w);
        assertThat(again.exit()).as(again.all()).isZero();
        assertThat(TestWorlds.files(w, ".mcc")).isEmpty();
        assertThat(TestWorlds.files(w, ".mca")).isEmpty();
    }

    /** A region that was converted before and only has an .mcc left (its deletion failed): the same, and the retry. */
    @Test
    void aStrataOnlyRegionWhoseLeftoverCannotBeDeletedIsReportedAndFinishedLater(@TempDir Path w) throws IOException {
        TestWorlds.synthetic(w);
        Path mcc = w.resolve(REGION).resolve("c.5.7.mcc");
        byte[] bytes = Files.readAllBytes(mcc);
        assertThat(CliRun.of("convert", w).exit()).isZero();
        Files.write(mcc, bytes);

        CliRun convert = CliRun.with(cli -> CliRun.command(cli, "convert", ConvertCommand.class).deleter = file -> {
            throw new IOException("busy");
        }, "convert", w);

        assertThat(convert.exit()).isEqualTo(1);
        assertThat(convert.err()).contains(REGION + "/c.5.7.mcc: no longer needed, but it could not be removed: busy");
        assertThat(mcc).hasBinaryContent(bytes);
        assertThat(CliRun.of("verify", w).exit()).isZero();
        CliRun again = CliRun.of("convert", w);
        assertThat(again.exit()).as(again.all()).isZero();
        assertThat(mcc).doesNotExist();
    }
}
