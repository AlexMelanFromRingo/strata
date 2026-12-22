package org.alex_melan.strata.format.anvil;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Random;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AnvilWriterTest {

    private static final byte[] RAW = AnvilRoundTripTest.payload(new Random(31), 20_000);

    private static byte[] big() {
        byte[] big = new byte[1_500_000];
        new Random(32).nextBytes(big);
        return big;
    }

    private static java.util.List<String> names(Path dir) throws IOException {
        try (Stream<Path> files = Files.list(dir)) {
            return files.map(p -> p.getFileName().toString()).sorted().toList();
        }
    }

    @Test
    void writesToTmpAndMovesIntoPlaceOnClose(@TempDir Path d) throws IOException {
        Path mca = d.resolve("r.0.0.mca");
        try (AnvilRegionWriter w = AnvilRegionWriter.create(mca)) {
            w.write(1, 1, RAW, 5);
            assertThat(mca).doesNotExist();
            assertThat(d.resolve("r.0.0.mca.tmp")).exists();
        }
        assertThat(names(d)).containsExactly("r.0.0.mca");
    }

    @Test
    void anExistingFileIsReplacedOnlyAtClose(@TempDir Path d) throws IOException {
        Path mca = d.resolve("r.0.0.mca");
        try (AnvilRegionWriter w = AnvilRegionWriter.create(mca)) {
            w.write(0, 0, RAW, 1);
        }
        byte[] before = Files.readAllBytes(mca);
        byte[] other = AnvilRoundTripTest.payload(new Random(77), 4000);

        try (AnvilRegionWriter w = AnvilRegionWriter.create(mca)) {
            w.write(2, 2, other, 2);
            assertThat(Files.readAllBytes(mca)).as("live file untouched while writing").isEqualTo(before);
        }
        try (AnvilRegionReader r = AnvilRegionReader.open(mca)) {
            assertThat(r.has(0, 0)).isFalse();
            assertThat(r.readRaw(2, 2)).isEqualTo(other);
        }
    }

    @Test
    void closeIsIdempotentAndWritingAfterCloseFails(@TempDir Path d) throws IOException {
        Path mca = d.resolve("r.0.0.mca");
        AnvilRegionWriter w = AnvilRegionWriter.create(mca);
        w.write(0, 0, RAW, 1);
        w.close();
        w.close();
        assertThatThrownBy(() -> w.write(1, 0, RAW, 1)).isInstanceOf(IllegalStateException.class);
        assertThat(names(d)).containsExactly("r.0.0.mca");
    }

    @Test
    void rejectsBadArguments(@TempDir Path d) throws IOException {
        try (AnvilRegionWriter w = AnvilRegionWriter.create(d.resolve("r.0.0.mca"))) {
            assertThatThrownBy(() -> w.write(32, 0, RAW, 1)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> w.write(0, -1, RAW, 1)).isInstanceOf(IllegalArgumentException.class);
            w.write(4, 4, RAW, 1);
            assertThatThrownBy(() -> w.write(4, 4, RAW, 2))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("(4, 4)");
        }
        // Mistakes of the caller do not poison the writer: the region was still written.
        assertThat(d.resolve("r.0.0.mca")).exists();
        assertThatThrownBy(() -> AnvilRegionWriter.create(d.resolve("backup.mca")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AnvilRegionWriter.create(d.resolve("r.0.0.mca.tmp")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AnvilRegionWriter.create(d.resolve("missing-dir").resolve("r.0.0.mca")))
                .isInstanceOf(IOException.class);
    }

    @Test
    void abortDiscardsEverythingAndKeepsTheOldFile(@TempDir Path d) throws IOException {
        Path mca = d.resolve("r.0.0.mca");
        try (AnvilRegionWriter w = AnvilRegionWriter.create(mca)) {
            w.write(0, 0, RAW, 1);
        }
        byte[] before = Files.readAllBytes(mca);

        AnvilRegionWriter w = AnvilRegionWriter.create(mca);
        w.write(1, 1, RAW, 2);
        w.write(2, 2, big(), 3);
        w.abort();
        w.close(); // no effect after abort

        assertThat(Files.readAllBytes(mca)).isEqualTo(before);
        assertThat(names(d)).containsExactly("r.0.0.mca");
    }

    @Test
    void failedWriteLeavesNoRegionBehind(@TempDir Path d) throws IOException {
        Path mca = d.resolve("r.0.0.mca");
        // The external chunk file cannot be created: its temp path is taken by a directory.
        Files.createDirectory(d.resolve("c.5.7.mcc.tmp"));

        AnvilRegionWriter w = AnvilRegionWriter.create(mca);
        w.write(0, 0, RAW, 1);
        assertThatThrownBy(() -> w.write(5, 7, big(), 2)).isInstanceOf(IOException.class);
        assertThatThrownBy(w::close).isInstanceOf(IOException.class).hasMessageContaining("r.0.0.mca");

        assertThat(mca).doesNotExist();
        assertThat(names(d)).containsExactly("c.5.7.mcc.tmp"); // only what the test put there
    }

    @Test
    void failedWriteKeepsAnExistingRegion(@TempDir Path d) throws IOException {
        Path mca = d.resolve("r.0.0.mca");
        try (AnvilRegionWriter w = AnvilRegionWriter.create(mca)) {
            w.write(0, 0, RAW, 1);
        }
        byte[] before = Files.readAllBytes(mca);
        Files.createDirectory(d.resolve("c.5.7.mcc.tmp"));

        try (AnvilRegionWriter w = AnvilRegionWriter.create(mca)) {
            w.write(3, 3, RAW, 2);
            assertThatThrownBy(() -> w.write(5, 7, big(), 2)).isInstanceOf(IOException.class);
            assertThatThrownBy(w::close).isInstanceOf(IOException.class);
        }
        assertThat(Files.readAllBytes(mca)).isEqualTo(before);
        assertThat(names(d)).containsExactly("c.5.7.mcc.tmp", "r.0.0.mca");
    }

    @Test
    void failedCommitOfAnExternalFileLeavesNoRegionBehind(@TempDir Path d) throws IOException {
        Path mca = d.resolve("r.0.0.mca");
        // The final name of the external chunk is taken by a non-empty directory: the move at close fails.
        Path blocker = Files.createDirectory(d.resolve("c.5.7.mcc"));
        Files.writeString(blocker.resolve("keep"), "x");

        AnvilRegionWriter w = AnvilRegionWriter.create(mca);
        w.write(0, 0, RAW, 1);
        w.write(5, 7, big(), 2);
        assertThatThrownBy(w::close).isInstanceOf(IOException.class);

        assertThat(mca).doesNotExist();
        assertThat(names(d)).containsExactly("c.5.7.mcc");
        assertThat(blocker.resolve("keep")).exists();
    }

    @Test
    void externalFilesAreInPlaceBeforeTheRegionFile(@TempDir Path d) throws IOException {
        Path mca = d.resolve("r.0.0.mca");
        AnvilRegionWriter w = AnvilRegionWriter.create(mca);
        w.write(5, 7, big(), 2);
        assertThat(d.resolve("c.5.7.mcc")).doesNotExist(); // not before close
        w.close();
        assertThat(names(d)).containsExactly("c.5.7.mcc", "r.0.0.mca");
    }

    @Test
    void theExternalFilesAreOnDiskBeforeTheRegionFileThatRefersToThem(@TempDir Path d) throws IOException {
        Path mca = d.resolve("r.0.0.mca");
        java.util.List<java.util.List<String>> atEachForce = new java.util.ArrayList<>();
        AnvilRegionWriter w = AnvilRegionWriter.create(mca, (folder, options) -> {
            atEachForce.add(names(d));
            return java.nio.channels.FileChannel.open(folder, options);
        });
        w.write(5, 7, big(), 2);
        w.close();

        assertThat(atEachForce).containsExactly(
                java.util.List.of("c.5.7.mcc", "r.0.0.mca.tmp"), java.util.List.of("c.5.7.mcc", "r.0.0.mca"));
    }

    @Test
    void externalFilesListsOnlyThisRegionsChunks(@TempDir Path d) throws IOException {
        for (String other : new String[] {"c.32.0.mcc", "c.0.32.mcc", "c.-1.0.mcc", "c.0.0.mcc.tmp", "c.0.x.mcc", "r.0.0.mca"}) {
            Files.createFile(d.resolve(other));
        }
        Files.createFile(d.resolve("c.0.0.mcc"));
        Files.createFile(d.resolve("c.31.31.mcc"));

        assertThat(AnvilRegionReader.externalFiles(d.resolve("r.0.0.mca")))
                .containsExactly(d.resolve("c.0.0.mcc"), d.resolve("c.31.31.mcc"));
        assertThat(AnvilRegionReader.externalFiles(d.resolve("r.-1.0.mca"))).containsExactly(d.resolve("c.-1.0.mcc"));
        assertThat(AnvilRegionReader.externalFiles(d.resolve("r.5.5.mca"))).isEmpty();
    }
}
