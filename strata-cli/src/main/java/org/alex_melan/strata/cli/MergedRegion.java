package org.alex_melan.strata.cli;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;
import org.alex_melan.strata.format.StrataFormatException;
import org.alex_melan.strata.format.anvil.AnvilRegionReader;
import org.alex_melan.strata.format.codec.ChunkCodec;
import org.alex_melan.strata.format.codec.EncodedChunk;
import org.alex_melan.strata.format.container.ChunkEntry;
import org.alex_melan.strata.format.container.RegionContainer;
import org.jspecify.annotations.Nullable;

/**
 * A region as a server with Strata reads it in LAZY mode, which is the normal state of a world that the plugin is
 * migrating: a region may have an {@code .mca} file and a {@code .strata} file at the same time. Per slot (the plugin's
 * {@code RegionBridge} rules, controller ruling R17):
 *
 * <ol>
 *   <li>a live Strata chunk record wins;
 *   <li>a Strata tombstone hides the chunk, even if the {@code .mca} still has one;
 *   <li>otherwise the chunk of the {@code .mca} is used, if it has one.
 * </ol>
 *
 * <p>A Strata record that is corrupted or does not decode is a problem, never a reason to fall back to the {@code .mca}
 * (that would show an older chunk), and an {@code .mca} chunk that cannot be read is a problem, never "no chunk". Both
 * files are opened read-only; either may be missing ({@code .strata} only, {@code .mca} only). A view must not be
 * used while a command replaces one of its files; the commands close it first.
 */
final class MergedRegion implements AutoCloseable {

    /** Where the chunk of a slot comes from. */
    enum Source {
        STRATA,
        MCA
    }

    /** A chunk of the merged view: its NBT bytes, the time it was written, and the file it was read from. */
    record Chunk(byte[] raw, int timestamp, Source source) {}

    /**
     * A chunk that cannot be read. {@link #line()} is a complete report line, {@code <file> chunk (x,z): <reason>}; the
     * message is the reason alone.
     */
    static final class ChunkProblem extends StrataFormatException {
        private static final long serialVersionUID = 1L;

        private final String line;

        ChunkProblem(String line, String reason, @Nullable Throwable cause) {
            super(reason, cause);
            this.line = line;
        }

        String line() {
            return line;
        }
    }

    /**
     * What reading everything found. {@code errors} are chunks that a server reads (so that it would fail to read);
     * {@code notes} are {@code .mca} chunks that the {@code .strata} covers, which a server never reads but which
     * removing or replacing the {@code .mca} would throw away.
     */
    record Validation(List<String> errors, List<String> notes) {
        List<String> all() {
            List<String> all = new ArrayList<>(errors);
            all.addAll(notes);
            return all;
        }
    }

    private static final int CHUNKS = 1024;

    private final WorldContext ctx;
    private final @Nullable Path mca;
    private final @Nullable Path strata;
    private final @Nullable AnvilRegionReader reader;
    private final @Nullable RegionContainer container;

    private MergedRegion(WorldContext ctx, @Nullable Path mca, @Nullable Path strata,
            @Nullable AnvilRegionReader reader, @Nullable RegionContainer container) {
        this.ctx = ctx;
        this.mca = mca;
        this.strata = strata;
        this.reader = reader;
        this.container = container;
    }

    /**
     * Opens the files that are given; a missing file is passed as null.
     *
     * @throws RegionFailure if a file is unusable as a region file (a truncated {@code .mca} header, a {@code .strata}
     *     whose header and records are damaged beyond recovery); nothing is opened then
     * @throws IOException on an I/O failure
     */
    static MergedRegion open(WorldContext ctx, @Nullable Path mca, @Nullable Path strata, int regionX, int regionZ)
            throws IOException {
        AnvilRegionReader reader = null;
        RegionContainer container = null;
        try {
            if (mca != null) {
                try {
                    reader = AnvilRegionReader.open(mca);
                } catch (StrataFormatException e) {
                    throw new RegionFailure(ctx.label(mca) + ": " + Text.chunkReason(e, mca, 0, 0));
                }
            }
            if (strata != null) {
                try {
                    container = RegionContainer.openReadOnly(strata, regionX, regionZ);
                } catch (StrataFormatException e) {
                    throw new RegionFailure(ctx.label(strata) + ": " + Text.chunkReason(e, strata, 0, 0));
                }
            }
            return new MergedRegion(ctx, mca, strata, reader, container);
        } catch (Throwable t) {
            if (reader != null) {
                Disk.closeQuietly(reader, t);
            }
            if (container != null) {
                Disk.closeQuietly(container, t);
            }
            throw t;
        }
    }

    boolean hasMca() {
        return reader != null;
    }

    boolean hasStrata() {
        return container != null;
    }

    /** Slots ({@code localZ * 32 + localX}) that the header of the {@code .mca} lists, ascending. */
    int[] mcaIndexes() {
        return reader == null ? new int[0] : reader.presentIndexes().toArray();
    }

    boolean mcaHas(int index) {
        return reader != null && reader.has(index & 31, index >> 5);
    }

    /** The current Strata entry of a slot (a chunk, a tombstone or a corrupted record), if it has one. */
    @Nullable ChunkEntry strataEntry(int index) {
        return container == null ? null : container.entry(index & 31, index >> 5).orElse(null);
    }

    /** Whether the {@code .mca} has a chunk that the {@code .strata} has no entry for, not even a tombstone. */
    boolean hasUncoveredMcaChunks() {
        for (int index : mcaIndexes()) {
            if (strataEntry(index) == null) {
                return true;
            }
        }
        return false;
    }

    /** The slots that hold a chunk in the merged view (a corrupted record counts: a chunk that cannot be read). */
    int[] chunkIndexes() {
        return IntStream.range(0, CHUNKS).filter(index -> {
            ChunkEntry entry = strataEntry(index);
            return entry != null ? !entry.tombstone() : mcaHas(index);
        }).toArray();
    }

    /**
     * The chunk of a slot in the merged view.
     *
     * @return null if the slot has no chunk: no record and not in the {@code .mca}, or a tombstone
     * @throws ChunkProblem if the chunk exists but cannot be read
     * @throws IOException on an I/O failure
     */
    @Nullable Chunk read(int index) throws IOException {
        ChunkEntry entry = strataEntry(index);
        if (entry != null) {
            return entry.tombstone() ? null : readStrata(index, entry);
        }
        return mcaHas(index) ? readMca(index) : null;
    }

    /** The undecoded Strata record of a slot that has a live one (to copy it as it is). */
    EncodedChunk readRecord(int index) throws IOException {
        ChunkEntry entry = strataEntry(index);
        if (container == null || entry == null || entry.tombstone()) {
            throw new IllegalStateException("slot " + index + " has no Strata record");
        }
        if (entry.corrupted()) {
            throw problem(Source.STRATA, index, "corrupted record (the chunk cannot be read)", null);
        }
        try {
            EncodedChunk record = container.read(index & 31, index >> 5);
            if (record == null) {
                throw problem(Source.STRATA, index, "the region index lists a chunk, but the container returned none",
                        null);
            }
            return record;
        } catch (ChunkProblem p) {
            throw p;
        } catch (StrataFormatException e) {
            throw problem(Source.STRATA, index, Text.chunkReason(e, strata, index & 31, index >> 5), e);
        }
    }

    private Chunk readStrata(int index, ChunkEntry entry) throws IOException {
        EncodedChunk record = readRecord(index);
        try {
            return new Chunk(ChunkCodec.decode(record, ctx.dictionaries()), entry.timestamp(), Source.STRATA);
        } catch (StrataFormatException e) {
            throw problem(Source.STRATA, index, Text.chunkReason(e, strata, index & 31, index >> 5), e);
        }
    }

    /** The chunk of the {@code .mca} at a slot that its header lists, whether or not the {@code .strata} covers it. */
    Chunk readMca(int index) throws IOException {
        AnvilRegionReader mcaReader = reader;
        if (mcaReader == null || mca == null) {
            throw new IllegalStateException("there is no .mca file");
        }
        int x = index & 31;
        int z = index >> 5;
        try {
            byte[] raw = mcaReader.readRaw(x, z);
            if (raw == null) {
                throw problem(Source.MCA, index, "the chunk disappeared while it was read", null);
            }
            return new Chunk(raw, mcaReader.timestamp(x, z), Source.MCA);
        } catch (ChunkProblem p) {
            throw p;
        } catch (StrataFormatException e) {
            throw problem(Source.MCA, index, Text.chunkReason(e, mca, x, z), e);
        }
    }

    /**
     * Reads everything: every chunk of the merged view, and every chunk the header of the {@code .mca} lists (a
     * covered one that cannot be read goes to {@link Validation#notes}).
     */
    Validation validate() throws IOException {
        List<String> errors = new ArrayList<>();
        List<String> notes = new ArrayList<>();
        for (int index = 0; index < CHUNKS; index++) {
            ChunkEntry entry = strataEntry(index);
            boolean inMca = mcaHas(index);
            try {
                if (entry != null && !entry.tombstone()) {
                    read(index);
                } else if (entry == null && inMca) {
                    readMca(index);
                }
            } catch (ChunkProblem p) {
                errors.add(p.line());
            }
            if (entry != null && inMca) {
                try {
                    readMca(index);
                } catch (ChunkProblem p) {
                    notes.add(p.line());
                }
            }
        }
        return new Validation(errors, notes);
    }

    /** A problem with the chunk at {@code index} in the file of {@code source}, as a report line. */
    ChunkProblem problem(Source source, int index, String reason, @Nullable Throwable cause) {
        Path file = source == Source.STRATA ? strata : mca;
        String label = file == null ? source.name() : ctx.label(file);
        return new ChunkProblem(label + " " + Text.chunk(index) + ": " + reason, reason, cause);
    }

    @Override
    public void close() throws IOException {
        IOException failure = null;
        try {
            if (container != null) {
                container.close();
            }
        } catch (IOException e) {
            failure = e;
        }
        try {
            if (reader != null) {
                reader.close();
            }
        } catch (IOException e) {
            if (failure == null) {
                failure = e;
            } else {
                failure.addSuppressed(e);
            }
        }
        if (failure != null) {
            throw failure;
        }
    }
}
