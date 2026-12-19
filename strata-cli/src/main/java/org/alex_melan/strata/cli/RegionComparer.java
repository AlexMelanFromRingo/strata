package org.alex_melan.strata.cli;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.alex_melan.strata.format.StrataFormatException;
import org.alex_melan.strata.format.anvil.AnvilRegionReader;
import org.alex_melan.strata.format.codec.ChunkCodec;
import org.alex_melan.strata.format.container.ChunkEntry;
import org.alex_melan.strata.format.container.ContainerOptions;
import org.alex_melan.strata.format.container.RegionContainer;

/**
 * Proves that a {@code .strata} file holds exactly the chunks of an {@code .mca} file: the same slots, the same
 * bytes, the same timestamps. Both files are read from disk by new readers, so what is compared is what is stored,
 * not what a writer meant to store.
 */
final class RegionComparer {

    private RegionComparer() {}

    /**
     * @param mca the region file in Anvil format; must exist
     * @param strata the container file; a file that does not exist is an empty region
     * @param strataLabel how reports name the {@code .strata} file (it may be compared as a temporary file)
     * @return one line per difference or unreadable chunk, each naming the file and the chunk; empty if the files
     *     hold the same chunks. Tombstones and missing slots count alike: "no chunk".
     * @throws IOException if a file cannot be read for reasons other than its contents
     */
    static List<String> compare(WorldContext ctx, Path mca, Path strata, int regionX, int regionZ, String strataLabel)
            throws IOException {
        String mcaLabel = ctx.label(mca);
        String mcaName = String.valueOf(mca.getFileName());
        List<String> problems = new ArrayList<>();
        AnvilRegionReader reader;
        try {
            reader = AnvilRegionReader.open(mca);
        } catch (StrataFormatException e) {
            return List.of(mcaLabel + ": " + Text.chunkReason(e, mca, 0, 0));
        }
        try (reader) {
            RegionContainer container;
            try {
                container = RegionContainer.open(strata, regionX, regionZ, ContainerOptions.DEFAULT);
            } catch (StrataFormatException e) {
                return List.of(strataLabel + ": " + Text.chunkReason(e, strata, 0, 0));
            }
            try (container) {
                for (int index = 0; index < 1024; index++) {
                    compareChunk(ctx, reader, container, mca, strata, index, mcaLabel, mcaName, strataLabel, problems);
                }
            }
        }
        return problems;
    }

    private static void compareChunk(WorldContext ctx, AnvilRegionReader reader, RegionContainer container, Path mca,
            Path strata, int index, String mcaLabel, String mcaName, String strataLabel, List<String> problems)
            throws IOException {
        int x = index & 31;
        int z = index >> 5;
        boolean inMca = reader.has(x, z);
        ChunkEntry entry = container.entry(x, z).orElse(null);
        boolean inStrata = entry != null && !entry.tombstone();
        if (!inMca && !inStrata) {
            return;
        }
        String where = strataLabel + " " + Text.chunk(index) + ": ";
        if (!inStrata) {
            problems.add(where + (entry == null ? "missing" : "deleted") + " but present in " + mcaName);
            return;
        }
        if (entry.corrupted()) {
            problems.add(where + "corrupted record (the chunk cannot be read)");
            return;
        }
        if (!inMca) {
            problems.add(where + "present, but not in " + mcaName);
            return;
        }
        byte[] expected;
        try {
            expected = reader.readRaw(x, z);
        } catch (StrataFormatException e) {
            problems.add(mcaLabel + " " + Text.chunk(index) + ": " + Text.chunkReason(e, mca, x, z));
            return;
        }
        byte[] actual;
        try {
            actual = ChunkCodec.decode(container.read(x, z), ctx.dictionaries());
        } catch (StrataFormatException e) {
            problems.add(where + Text.chunkReason(e, strata, x, z));
            return;
        }
        if (expected == null || !Arrays.equals(expected, actual)) {
            problems.add(where + "the stored bytes differ from the ones in " + mcaName);
        } else if (reader.timestamp(x, z) != entry.timestamp()) {
            problems.add(where + "the timestamp (" + entry.timestamp() + ") differs from the one in " + mcaName
                    + " (" + reader.timestamp(x, z) + ")");
        }
    }
}
