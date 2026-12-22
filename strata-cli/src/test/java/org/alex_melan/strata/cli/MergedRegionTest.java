package org.alex_melan.strata.cli;

import static org.alex_melan.strata.cli.ConvertExportTest.NO_SYNC;
import static org.alex_melan.strata.cli.ConvertExportTest.POI;
import static org.alex_melan.strata.cli.ConvertExportTest.file;
import static org.alex_melan.strata.cli.ConvertExportTest.flipBodyByte;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import org.alex_melan.strata.cli.MergedRegion.Chunk;
import org.alex_melan.strata.cli.MergedRegion.ChunkProblem;
import org.alex_melan.strata.cli.MergedRegion.Source;
import org.alex_melan.strata.format.anvil.AnvilRegionReader;
import org.alex_melan.strata.format.codec.ChunkCodec;
import org.alex_melan.strata.format.codec.CodecId;
import org.alex_melan.strata.format.container.RegionContainer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The LAZY read rule of the plugin's {@code RegionBridge}, as the CLI reads a region that has both files. */
class MergedRegionTest {

    private static final int NEWER = 1_800_000_000;

    private static WorldContext context(Path w) throws IOException {
        return WorldContext.open(w, new PrintWriter(new StringWriter()), new PrintWriter(new StringWriter()));
    }

    private static int[] present(Path mca) throws IOException {
        try (AnvilRegionReader reader = AnvilRegionReader.open(mca)) {
            return reader.presentIndexes().toArray();
        }
    }

    private static byte[] mcaRaw(Path mca, int index) throws IOException {
        try (AnvilRegionReader reader = AnvilRegionReader.open(mca)) {
            return reader.readRaw(index & 31, index >> 5);
        }
    }

    private static int mcaTimestamp(Path mca, int index) throws IOException {
        try (AnvilRegionReader reader = AnvilRegionReader.open(mca)) {
            return reader.timestamp(index & 31, index >> 5);
        }
    }

    @Test
    void aStrataRecordWinsATombstoneHidesAndTheMcaFillsTheRest(@TempDir Path w) throws IOException {
        TestWorlds.synthetic(w);
        Path mca = file(w, POI, 0, 0, "mca");
        Path strata = file(w, POI, 0, 0, "strata");
        int[] slots = present(mca);
        int record = slots[0];
        int tombstone = slots[1];
        int mcaOnly = slots[2];
        int fresh = 0;
        while (Arrays.binarySearch(slots, fresh) >= 0) {
            fresh++;
        }
        byte[] newer = TestWorlds.payload(5);
        byte[] added = TestWorlds.payload(6);
        try (RegionContainer container = RegionContainer.open(strata, 0, 0, NO_SYNC)) {
            container.write(record & 31, record >> 5, ChunkCodec.encode(newer, 0, newer.length, CodecId.ZSTD, 3, null),
                    NEWER);
            container.delete(tombstone & 31, tombstone >> 5, NEWER + 1);
            container.write(fresh & 31, fresh >> 5, ChunkCodec.encode(added, 0, added.length, CodecId.RAW, 0, null),
                    NEWER + 2);
        }

        try (MergedRegion view = MergedRegion.open(context(w), mca, strata, 0, 0)) {
            assertThat(view.hasMca()).isTrue();
            assertThat(view.hasStrata()).isTrue();
            assertThat(view.mcaIndexes()).containsExactly(slots);
            assertThat(view.hasUncoveredMcaChunks()).isTrue();

            Chunk won = view.read(record);
            assertThat(won.raw()).isEqualTo(newer);
            assertThat(won.timestamp()).isEqualTo(NEWER);
            assertThat(won.source()).isEqualTo(Source.STRATA);
            assertThat(view.read(tombstone)).as("hidden by the tombstone").isNull();
            Chunk fromMca = view.read(mcaOnly);
            assertThat(fromMca.raw()).isEqualTo(mcaRaw(mca, mcaOnly));
            assertThat(fromMca.timestamp()).isEqualTo(mcaTimestamp(mca, mcaOnly));
            assertThat(fromMca.source()).isEqualTo(Source.MCA);
            Chunk added1 = view.read(fresh);
            assertThat(added1.raw()).isEqualTo(added);
            assertThat(added1.source()).isEqualTo(Source.STRATA);
            assertThat(view.read(1023)).as("nowhere").isNull();

            int expectedCount = slots.length - 1 + 1;
            assertThat(view.chunkIndexes()).hasSize(expectedCount).doesNotContain(tombstone).contains(fresh, record);
            assertThat(view.validate().all()).isEmpty();
        }
    }

    @Test
    void withoutAMcaItIsTheStrataAlone(@TempDir Path w) throws IOException {
        TestWorlds.synthetic(w);
        Path mca = file(w, POI, -1, 0, "mca");
        Path strata = file(w, POI, -1, 0, "strata");
        int[] slots = present(mca);
        try (RegionContainer container = RegionContainer.open(strata, -1, 0, NO_SYNC)) {
            byte[] raw = TestWorlds.payload(1);
            container.write(slots[0] & 31, slots[0] >> 5, ChunkCodec.encode(raw, 0, raw.length, CodecId.RAW, 0, null),
                    NEWER);
        }

        try (MergedRegion view = MergedRegion.open(context(w), null, strata, -1, 0)) {
            assertThat(view.hasMca()).isFalse();
            assertThat(view.chunkIndexes()).containsExactly(slots[0]);
            assertThat(view.read(slots[1])).isNull();
            assertThat(view.hasUncoveredMcaChunks()).isFalse();
        }
    }

    @Test
    void aCorruptedRecordIsAProblemNotAFallbackToTheMca(@TempDir Path w) throws IOException {
        TestWorlds.synthetic(w);
        Path mca = file(w, POI, 0, 0, "mca");
        Path strata = file(w, POI, 0, 0, "strata");
        int slot = present(mca)[0];
        byte[] newer = TestWorlds.payload(5);
        try (RegionContainer container = RegionContainer.open(strata, 0, 0, NO_SYNC)) {
            container.write(slot & 31, slot >> 5, ChunkCodec.encode(newer, 0, newer.length, CodecId.ZSTD, 3, null),
                    NEWER);
        }
        flipBodyByte(strata, 0, 0);

        try (MergedRegion view = MergedRegion.open(context(w), mca, strata, 0, 0)) {
            assertThatThrownBy(() -> view.read(slot)).isInstanceOf(ChunkProblem.class)
                    .satisfies(e -> assertThat(((ChunkProblem) e).line())
                            .startsWith(POI + "/r.0.0.strata chunk (" + (slot & 31) + "," + (slot >> 5) + "): "));
            assertThat(view.validate().errors()).hasSize(1);
        }
    }

    @Test
    void anUnreadableMcaChunkIsAProblemWhetherOrNotTheStrataCoversIt(@TempDir Path w) throws IOException {
        TestWorlds.synthetic(w);
        Path mca = file(w, POI, 0, 0, "mca");
        Path strata = file(w, POI, 0, 0, "strata");
        int[] slots = present(mca);
        int covered = slots[0];
        int uncovered = slots[1];
        byte[] newer = TestWorlds.payload(5);
        try (RegionContainer container = RegionContainer.open(strata, 0, 0, NO_SYNC)) {
            container.write(covered & 31, covered >> 5,
                    ChunkCodec.encode(newer, 0, newer.length, CodecId.ZSTD, 3, null), NEWER);
        }
        for (int index : new int[] {covered, uncovered}) {
            try (FileChannel channel = FileChannel.open(mca, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
                ByteBuffer entry = ByteBuffer.allocate(4);
                channel.read(entry, 4L * index);
                channel.write(ByteBuffer.allocate(4), (entry.getInt(0) >>> 8) * 4096L);
            }
        }

        try (MergedRegion view = MergedRegion.open(context(w), mca, strata, 0, 0)) {
            assertThat(view.read(covered).raw()).as("the strata record is what is read").isEqualTo(newer);
            assertThatThrownBy(() -> view.read(uncovered)).isInstanceOf(ChunkProblem.class);
            assertThatThrownBy(() -> view.readMca(covered)).isInstanceOf(ChunkProblem.class);
            MergedRegion.Validation validation = view.validate();
            assertThat(validation.errors()).as("the one a server would read").hasSize(1);
            assertThat(validation.errors().get(0)).contains("r.0.0.mca chunk (" + (uncovered & 31) + ",");
            assertThat(validation.notes()).as("the one that only removing the .mca would lose").hasSize(1);
            assertThat(validation.all()).hasSize(2);
        }
    }
}
