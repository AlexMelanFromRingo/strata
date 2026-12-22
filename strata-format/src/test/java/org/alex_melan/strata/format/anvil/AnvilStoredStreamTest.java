package org.alex_melan.strata.format.anvil;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Random;
import org.alex_melan.strata.format.StrataFormatException;
import org.alex_melan.strata.format.anvil.AnvilRegionReader.Storage;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link AnvilRegionWriter#writeStored} (a chunk carried over with its own compression) and
 * {@link AnvilRegionReader#storage} (how a chunk is stored, without reading it).
 */
class AnvilStoredStreamTest {

    private static final byte[] SMALL = AnvilRoundTripTest.payload(new Random(51), 20_000);

    private static byte[] big() {
        byte[] big = new byte[1_500_000];
        new Random(52).nextBytes(big);
        return big;
    }

    /** {@code raw} compressed as the stub version says. */
    private static byte[] compress(int version, byte[] raw) throws IOException {
        return switch (version) {
            case 1 -> McaBuilder.gzip(raw);
            case 2 -> McaBuilder.zlib(raw);
            case 3 -> raw;
            case 4 -> McaBuilder.lz4(raw);
            default -> throw new IllegalArgumentException("version " + version);
        };
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 3, 4})
    void aStoredStreamKeepsItsCompressionInTheSectors(int version, @TempDir Path d) throws IOException {
        Path mca = d.resolve("r.0.0.mca");
        byte[] stored = compress(version, SMALL);
        try (AnvilRegionWriter w = AnvilRegionWriter.create(mca)) {
            w.writeStored(3, 4, version, stored, 77);
        }

        try (AnvilRegionReader r = AnvilRegionReader.open(mca)) {
            assertThat(r.storage(3, 4)).isEqualTo(new Storage(version, false));
            assertThat(r.readRaw(3, 4)).isEqualTo(SMALL);
            assertThat(r.timestamp(3, 4)).isEqualTo(77);
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 3, 4})
    void aStoredStreamThatNeeds256SectorsGoesToAnMccFileByteForByte(int version, @TempDir Path d)
            throws IOException {
        Path mca = d.resolve("r.1.-1.mca");
        byte[] raw = big();
        byte[] stored = compress(version, raw);
        try (AnvilRegionWriter w = AnvilRegionWriter.create(mca)) {
            w.writeStored(5, 7, version, stored, 9);
        }

        Path mcc = d.resolve("c.37.-25.mcc"); // chunk (1 * 32 + 5, -1 * 32 + 7)
        assertThat(mcc).hasBinaryContent(stored);
        try (AnvilRegionReader r = AnvilRegionReader.open(mca)) {
            assertThat(r.storage(5, 7)).isEqualTo(new Storage(version, true));
            assertThat(r.readRaw(5, 7)).isEqualTo(raw);
        }
    }

    @Test
    void storedAndDeflatedChunksShareAFile(@TempDir Path d) throws IOException {
        Path mca = d.resolve("r.0.0.mca");
        byte[] other = AnvilRoundTripTest.payload(new Random(53), 5000);
        try (AnvilRegionWriter w = AnvilRegionWriter.create(mca)) {
            w.write(0, 0, other, 1);
            w.writeStored(1, 0, 4, compress(4, SMALL), 2);
        }

        try (AnvilRegionReader r = AnvilRegionReader.open(mca)) {
            assertThat(r.storage(0, 0)).isEqualTo(new Storage(2, false)); // write() deflates
            assertThat(r.storage(1, 0)).isEqualTo(new Storage(4, false));
            assertThat(r.storage(2, 0)).isNull();
            assertThat(r.readRaw(0, 0)).isEqualTo(other);
            assertThat(r.readRaw(1, 0)).isEqualTo(SMALL);
        }
    }

    @Test
    void writeStoredRejectsWhatWriteRejects(@TempDir Path d) throws IOException {
        Path mca = d.resolve("r.0.0.mca");
        try (AnvilRegionWriter w = AnvilRegionWriter.create(mca)) {
            byte[] stream = compress(3, SMALL);
            assertThatThrownBy(() -> w.writeStored(0, 0, 0, stream, 1)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> w.writeStored(0, 0, 5, stream, 1)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> w.writeStored(0, 0, 127, stream, 1))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> w.writeStored(32, 0, 3, stream, 1)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> w.writeStored(0, 0, 3, null, 1)).isInstanceOf(NullPointerException.class);
            w.writeStored(0, 0, 3, stream, 1);
            assertThatThrownBy(() -> w.writeStored(0, 0, 3, stream, 1)).isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> w.write(0, 0, SMALL, 1)).isInstanceOf(IllegalStateException.class);
        }
    }

    @Test
    void storageReportsAChunkWithoutReadingItsStream(@TempDir Path d) throws IOException {
        Path mca = new McaBuilder()
                .chunk(0, 0, 4, McaBuilder.lz4(SMALL), 1)
                .headerEntry(1, 0, 0, 1, 2) // sector 0 overlaps the header
                .headerEntry(2, 0, 9999, 1, 3) // beyond the end of the file
                .writeTo(d.resolve("r.0.0.mca"));

        try (AnvilRegionReader r = AnvilRegionReader.open(mca)) {
            assertThat(r.storage(0, 0)).isEqualTo(new Storage(4, false));
            assertThat(r.storage(5, 5)).isNull();
            assertThatThrownBy(() -> r.storage(1, 0)).isInstanceOf(StrataFormatException.class)
                    .hasMessageContaining("chunk (1, 0)");
            assertThatThrownBy(() -> r.storage(2, 0)).isInstanceOf(StrataFormatException.class);
        }
        assertThat(Files.size(mca)).isPositive();
    }
}
