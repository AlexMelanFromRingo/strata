package org.alex_melan.strata.cli;

import static org.alex_melan.strata.cli.ConvertExportTest.NO_SYNC;
import static org.alex_melan.strata.cli.ConvertExportTest.REGION;
import static org.alex_melan.strata.cli.ConvertExportTest.file;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.TreeMap;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.alex_melan.strata.format.codec.CodecId;
import org.alex_melan.strata.format.codec.EncodedChunk;
import org.alex_melan.strata.format.container.RegionContainer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** {@code session.lock} between two processes: the CLI and a server, whichever comes first. */
class SessionLockTest {

    /** Every file of the world with its content's hash; the lock itself cannot be read everywhere while it is held. */
    private static TreeMap<String, Integer> files(Path w) throws IOException {
        TreeMap<String, Integer> files = new TreeMap<>();
        try (Stream<Path> walk = Files.walk(w)) {
            for (Path p : walk.filter(Files::isRegularFile).filter(p -> !p.endsWith("session.lock")).toList()) {
                files.put(w.relativize(p).toString(), Arrays.hashCode(Files.readAllBytes(p)));
            }
        }
        return files;
    }

    /** A world with an {@code .mca} to convert, a damaged {@code .strata} and a (senseless) quarantined record. */
    private static Path world(Path w) throws IOException {
        TestWorlds.writeLevelDat(w);
        Path dir = w.resolve(REGION);
        TestWorlds.writeMca(dir, 0, 0, 5, 1L, false);
        Path strata = file(w, REGION, 1, 0, "strata");
        try (RegionContainer region = RegionContainer.open(strata, 1, 0, NO_SYNC)) {
            region.write(0, 0, new EncodedChunk(CodecId.RAW, 0, 3, new byte[3]), 1);
        }
        Files.createDirectories(w.resolve("strata/quarantine"));
        Files.write(w.resolve("strata/quarantine/region-r.1.0-0-1.rec"), new byte[40]);
        return strata;
    }

    @Test
    void whileAServerHoldsTheWorldNoCommandChangesAnything(@TempDir Path w) throws IOException {
        Path strata = world(w);
        Path lock = Files.writeString(w.resolve("session.lock"), "\u2603");
        TreeMap<String, Integer> before = files(w);

        try (OtherProcess server = OtherProcess.holding(lock)) {
            for (Object[] command : new Object[][] {
                    {"convert", w}, {"convert", w, "--keep-original"}, {"export", w}, {"export", w, "--keep-strata"},
                    {"train-dict", w, "--type", "region", "--size", "8192"}, {"salvage", w}, {"salvage", w, "--apply"},
                    {"salvage", strata, "--apply"}, {"restore-quarantine", w},
                    {"restore-quarantine", w, "region-r.1.0-0-1.rec", "--apply"}, {"verify", w}, {"stats", w}}) {
                CliRun run = CliRun.of(command);
                assertThat(run.exit()).as(String.join(" ", String.valueOf(command[0]), run.all())).isEqualTo(1);
                assertThat(run.err()).contains("in use").contains("session.lock");
                assertThat(run.err().contains("--allow-live")).as(run.all())
                        .isEqualTo(command[0].equals("verify") || command[0].equals("stats"));
                assertThat(files(w)).as(String.valueOf(command[0])).isEqualTo(before);
            }
            for (String command : List.of("verify", "stats")) {
                CliRun run = CliRun.of(command, w, "--allow-live");
                assertThat(run.err()).as(run.all()).contains("reading anyway");
                assertThat(files(w)).isEqualTo(before);
            }
            assertThat(OtherProcess.probe(lock)).as("the commands did not disturb the server's lock")
                    .isEqualTo("held");
        }
        CliRun after = CliRun.of("convert", w);
        assertThat(after.exit()).as(after.all()).isZero();
    }

    /** No server can start on the world from the first change to the last. */
    @Test
    void aServerCannotStartWhileACommandChangesTheWorld(@TempDir Path w) throws IOException {
        for (boolean lockFileExists : new boolean[] {true, false}) {
            Path sub = w.resolve("w" + lockFileExists);
            TestWorlds.writeLevelDat(sub);
            TestWorlds.writeMca(sub.resolve(REGION), 0, 0, 5, 1L, true);
            Path lock = sub.resolve("session.lock");
            if (lockFileExists) {
                Files.writeString(lock, "\u2603");
            }
            List<String> seen = new ArrayList<>();
            Consumer<Path> probe = file -> {
                try {
                    seen.add(OtherProcess.probe(lock));
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            };

            CliRun convert = CliRun.with(cli -> {
                ConvertCommand command = CliRun.command(cli, "convert", ConvertCommand.class);
                command.beforeProof = probe;
                command.afterMcaDeleted = probe;
            }, "convert", sub);
            assertThat(convert.exit()).as(convert.all()).isZero();
            CliRun export = CliRun.with(cli -> CliRun.command(cli, "export", ExportCommand.class).beforeProof = probe,
                    "export", sub);
            assertThat(export.exit()).as(export.all()).isZero();

            assertThat(seen).hasSize(3).containsOnly("held");
            if (lockFileExists) {
                assertThat(OtherProcess.probe(lock)).isEqualTo("free");
            } else {
                assertThat(lock).doesNotExist();
            }
        }
    }
}
