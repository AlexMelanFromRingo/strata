package org.alex_melan.strata.cli;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import org.alex_melan.strata.cli.MergedRegion.Chunk;
import org.alex_melan.strata.cli.MergedRegion.ChunkProblem;
import org.alex_melan.strata.format.StrataFormatException;
import org.alex_melan.strata.format.anvil.AnvilRegionReader;
import org.alex_melan.strata.format.codec.ChunkCodec;
import org.alex_melan.strata.format.container.ChunkEntry;
import org.alex_melan.strata.format.container.RegionContainer;

/**
 * Proves that a file that a command has just written holds exactly the chunks of the merged view it was made from: the
 * same slots, byte-identical chunks, the same timestamps. The new file is read from disk by a new reader, and the
 * expected chunks are read again from the files they came from, so what is compared is what is stored, not what a
 * writer meant to store. Nothing is deleted or replaced before this has found nothing wrong.
 */
final class RegionProof {

    private RegionProof() {}

    /**
     * A new {@code .strata} file (still under its temporary name) against the view.
     *
     * <p>Besides the chunks, every chunk of the {@code .mca} must have an entry in the new file, a record or a
     * tombstone: while the {@code .mca} exists, an entry-less slot would show its old chunk again. So must every slot
     * that has an {@code .mcc} file and an entry in the old file: that entry is what makes the file dead data.
     *
     * @param label how reports name the new file (the name it will get)
     * @return one line per difference or unreadable chunk; empty if the file holds exactly the view
     */
    static List<String> proveStrata(WorldContext ctx, MergedRegion expected, Path file, int regionX, int regionZ,
            String label) throws IOException {
        RegionContainer container;
        try {
            container = RegionContainer.openReadOnly(file, regionX, regionZ);
        } catch (StrataFormatException e) {
            return List.of(label + ": " + Text.chunkReason(e, file, 0, 0));
        }
        List<String> problems = new ArrayList<>();
        Set<Integer> mccSlots = expected.mccSlots();
        try (container) {
            for (int index = 0; index < 1024; index++) {
                int x = index & 31;
                int z = index >> 5;
                String where = label + " " + Text.chunk(index) + ": ";
                Chunk want;
                try {
                    want = expected.read(index);
                } catch (ChunkProblem p) {
                    problems.add(p.line());
                    continue;
                }
                ChunkEntry entry = container.entry(x, z).orElse(null);
                if (expected.mcaHas(index) && entry == null) {
                    problems.add(where + "no record, not even a tombstone, for a chunk of the .mca");
                    continue;
                }
                if (entry == null && mccSlots.contains(index) && expected.strataEntry(index) != null) {
                    problems.add(where + "the entry that covers an .mcc file of this chunk is missing: without it the"
                            + " file would look like the only copy of the chunk");
                    continue;
                }
                Chunk have = null;
                if (entry != null && !entry.tombstone()) {
                    if (entry.corrupted()) {
                        problems.add(where + "corrupted record (the chunk cannot be read)");
                        continue;
                    }
                    try {
                        have = new Chunk(ChunkCodec.decode(container.read(x, z), ctx.dictionaries()), entry.timestamp(),
                                MergedRegion.Source.STRATA);
                    } catch (StrataFormatException e) {
                        problems.add(where + Text.chunkReason(e, file, x, z));
                        continue;
                    }
                }
                compare(problems, where, want, have);
            }
        }
        return problems;
    }

    /**
     * A new {@code .mca} file (in a staging folder, with its {@code .mcc} files beside it) against the view. Used for
     * an existing {@code .mca} as well, to see whether it already holds the view.
     *
     * @return one line per difference or unreadable chunk; empty if the file holds exactly the view
     */
    static List<String> proveMca(WorldContext ctx, MergedRegion expected, Path file, String label)
            throws IOException {
        AnvilRegionReader reader;
        try {
            reader = AnvilRegionReader.open(file);
        } catch (StrataFormatException e) {
            return List.of(label + ": " + Text.chunkReason(e, file, 0, 0));
        }
        List<String> problems = new ArrayList<>();
        try (reader) {
            for (int index = 0; index < 1024; index++) {
                int x = index & 31;
                int z = index >> 5;
                String where = label + " " + Text.chunk(index) + ": ";
                Chunk want;
                try {
                    want = expected.read(index);
                } catch (ChunkProblem p) {
                    problems.add(p.line());
                    continue;
                }
                Chunk have = null;
                if (reader.has(x, z)) {
                    try {
                        byte[] raw = reader.readRaw(x, z);
                        have = raw == null ? null : new Chunk(raw, reader.timestamp(x, z), MergedRegion.Source.MCA);
                    } catch (StrataFormatException e) {
                        problems.add(where + Text.chunkReason(e, file, x, z));
                        continue;
                    }
                }
                compare(problems, where, want, have);
            }
        }
        return problems;
    }

    private static void compare(List<String> problems, String where, Chunk want, Chunk have) {
        if (want == null && have == null) {
            return;
        }
        if (want == null) {
            problems.add(where + "holds a chunk that is deleted or does not exist in the merged region");
        } else if (have == null) {
            problems.add(where + "the chunk is missing");
        } else if (!Arrays.equals(want.raw(), have.raw())) {
            problems.add(where + "the stored bytes differ from the merged region's chunk (" + want.source() + ")");
        } else if (want.timestamp() != have.timestamp()) {
            problems.add(where + "the timestamp (" + have.timestamp() + ") differs from the merged region's ("
                    + want.timestamp() + ")");
        }
    }
}
