package org.alex_melan.strata.cli;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.IntStream;
import org.alex_melan.strata.format.StrataFormatException;
import org.alex_melan.strata.format.anvil.AnvilRegionReader;
import org.alex_melan.strata.format.anvil.RegionCoords;
import org.alex_melan.strata.format.anvil.RegionFileNames;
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
 *
 * <p>The header of an {@code .mca} may turn out to be damaged only when a chunk is read (ruling R24, see
 * {@link AnvilRegionReader}). What the view said about its slots until then is wrong, so the read throws
 * {@link WorldContext.HeaderDamagedException}, and the command starts over with a new view
 * ({@link WorldContext#startingOver}), which locates the chunks by reading the whole file.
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
    /** The header of the {@code .mca} was known to be damaged when the view was opened: its chunks were located. */
    private final boolean headerDamaged;

    private MergedRegion(WorldContext ctx, @Nullable Path mca, @Nullable Path strata,
            @Nullable AnvilRegionReader reader, @Nullable RegionContainer container) {
        this.ctx = ctx;
        this.mca = mca;
        this.strata = strata;
        this.reader = reader;
        this.container = container;
        this.headerDamaged = reader != null && reader.headerWarning().isPresent();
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
                    reader = ctx.openMca(mca);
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
                // Crash damage after the last checkpoint was skipped: those chunks read as their previous versions.
                container.recoveryWarning().ifPresent(warning -> ctx.reporter()
                        .warningOnce(warning.replace(String.valueOf(strata), ctx.label(strata))));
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

    /**
     * What the {@code .strata} holds besides the records in its index, if a crash left something: damage that was
     * skipped, or an incomplete record at the end. The chunks written there read as their previous versions.
     */
    @Nullable String strataDropped() throws IOException {
        if (container == null || strata == null) {
            return null;
        }
        String warning = container.recoveryWarning().orElse(null);
        long tail = Files.size(strata) - container.fileBytes();
        return warning != null || tail <= 0 ? warning
                : strata + ": the last " + tail + " bytes are what is left of records that were being written";
    }

    /**
     * What is wrong with the header of the {@code .mca}, if it is damaged, so that the chunks had to be located in the
     * file (R24); else null.
     */
    @Nullable String mcaHeaderDamage() {
        return headerDamaged && reader != null ? reader.headerWarning().orElse(null) : null;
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
            requireKnownHeader(mcaReader, mca);
            if (raw == null) {
                throw problem(Source.MCA, index, "the chunk disappeared while it was read", null);
            }
            return new Chunk(raw, mcaReader.timestamp(x, z), Source.MCA);
        } catch (ChunkProblem p) {
            throw p;
        } catch (StrataFormatException e) {
            requireKnownHeader(mcaReader, mca);
            throw problem(Source.MCA, index, Text.chunkReason(e, mca, x, z), e);
        }
    }

    /** Throws if the header turned out to be damaged by this read: what the view said before is wrong then. */
    private void requireKnownHeader(AnvilRegionReader mcaReader, Path file) throws IOException {
        if (!headerDamaged && mcaReader.headerWarning().isPresent()) {
            throw ctx.headerDamaged(file, mcaReader.headerWarning().get());
        }
    }

    /**
     * How the {@code .mca} stores the chunk of a slot (its compression, and whether the stream is in a {@code .mcc}
     * file), or null if its header does not list the slot.
     *
     * @throws ChunkProblem if the stub of the chunk is damaged
     */
    AnvilRegionReader.@Nullable Storage mcaStorage(int index) throws IOException {
        AnvilRegionReader mcaReader = reader;
        if (mcaReader == null || mca == null) {
            return null;
        }
        try {
            return mcaReader.storage(index & 31, index >> 5);
        } catch (StrataFormatException e) {
            throw problem(Source.MCA, index, Text.chunkReason(e, mca, index & 31, index >> 5), e);
        }
    }

    /**
     * Where the {@code .mca} of the region is or would be: next to the {@code .strata} if there is no {@code .mca}.
     * {@code .mcc} files are named after the chunk and sit in the same folder.
     */
    Path mcaPath() {
        if (mca != null) {
            return mca;
        }
        Path file = Objects.requireNonNull(strata, "a region has an .mca or a .strata");
        RegionCoords region = RegionFileNames.parse(String.valueOf(file.getFileName()), "strata").orElseThrow();
        return file.resolveSibling(RegionFileNames.name(region.x(), region.z(), "mca"));
    }

    /** The {@code .mcc} file of the chunk at a slot: {@code c.<chunkX>.<chunkZ>.mcc} next to the {@code .mca}. */
    Path mccPath(int index) {
        Path name = mcaPath();
        RegionCoords region = RegionFileNames.parse(String.valueOf(name.getFileName()), "mca").orElseThrow();
        int chunkX = Math.addExact(Math.multiplyExact(region.x(), 32), index & 31);
        int chunkZ = Math.addExact(Math.multiplyExact(region.z(), 32), index >> 5);
        return name.resolveSibling("c." + chunkX + "." + chunkZ + ".mcc");
    }

    /**
     * The slots that the header of the {@code .mca} lists as external, with how they are stored. A slot whose stub is
     * damaged is left out: reading it reports the damage, which stops the region before anything is replaced.
     */
    Map<Integer, AnvilRegionReader.Storage> externalSlots() throws IOException {
        Map<Integer, AnvilRegionReader.Storage> external = new TreeMap<>();
        for (int index : mcaIndexes()) {
            try {
                AnvilRegionReader.Storage storage = mcaStorage(index);
                if (storage != null && storage.external()) {
                    external.put(index, storage);
                }
            } catch (ChunkProblem p) {
                // reported by the read of that chunk
            }
        }
        return external;
    }

    /** What an {@code .mcc} file of the region is (ruling R17-c). */
    enum MccKind {
        /** The header of the {@code .mca} lists its slot as external: in use, and goes with the {@code .mca}. */
        REFERENCED,
        /**
         * Dead data: the header lists its slot as internal (a stale artifact: vanilla writes the header before it
         * deletes the {@code .mcc} of a chunk that shrank), or the slot is not listed and a {@code .strata} record or
         * tombstone covers the chunk (the leftover of an interrupted export or convert). It may be deleted after the
         * proof.
         */
        DEAD,
        /**
         * Needed: the slot is not listed in the header and the {@code .strata} has nothing for the chunk. After damage
         * to the header the file may be the only copy of the chunk. So is one beside a header that is known to be
         * damaged, if the chunk that was located is not the one in this file: nothing proves that this file is older.
         */
        STRAY,
        /**
         * The header lists the slot, but its stub cannot be read (or the header is damaged, and the chunk was not found
         * in the file): whether the file is in use, and with which compression, cannot be told. Kept, unless the
         * region's files were copied to the quarantine ({@code --quarantine-unreadable}).
         */
        UNDETERMINED
    }

    /** One {@code .mcc} file of the region, what it is, and why. */
    record Mcc(Path file, MccKind kind, String reason) {}

    /**
     * The {@code .mcc} files of the region. A file whose slot has a stub that cannot be read is
     * {@link MccKind#UNDETERMINED}, and then {@code determined} is false: reading the chunks, which every command does
     * before it changes anything, reports each damaged chunk and stops the region, unless the damage is in chunks no
     * server reads and the region's files were quarantined.
     */
    record MccFiles(List<Mcc> files, boolean determined) {
        List<Mcc> ofKind(MccKind kind) {
            return files.stream().filter(m -> m.kind() == kind).toList();
        }

        Set<String> names(MccKind kind) {
            Set<String> names = new HashSet<>();
            ofKind(kind).forEach(m -> names.add(String.valueOf(m.file().getFileName())));
            return names;
        }
    }

    /** The slot ({@code localZ * 32 + localX}) of the chunk that an {@code .mcc} file is named after. */
    private static int slotOf(Path mcc) {
        RegionCoords chunk =
                RegionFileNames.parseExternalChunkName(String.valueOf(mcc.getFileName())).orElseThrow();
        return Math.floorMod(chunk.z(), 32) * 32 + Math.floorMod(chunk.x(), 32);
    }

    /** The slots that have an {@code .mcc} file in the folder, whatever it is ({@link MccKind}). */
    Set<Integer> mccSlots() throws IOException {
        Set<Integer> slots = new HashSet<>();
        for (Path file : ctx.externalFiles(mcaPath())) {
            slots.add(slotOf(file));
        }
        return slots;
    }

    /**
     * Sorts every {@code c.<x>.<z>.mcc} file of the region (found by its coordinates) into {@link MccKind}s, by the
     * current header of the {@code .mca} and the current entries of the {@code .strata}.
     */
    MccFiles mccFiles() throws IOException {
        Path name = mcaPath();
        List<Path> files = ctx.externalFiles(name);
        List<Mcc> classified = new ArrayList<>();
        for (Path file : files) {
            int index = slotOf(file);
            AnvilRegionReader.Storage storage;
            try {
                storage = mcaStorage(index);
            } catch (ChunkProblem p) {
                classified.add(new Mcc(file, MccKind.UNDETERMINED, "the stub of " + Text.chunk(index) + " in the header"
                        + " of " + name.getFileName() + " cannot be read (" + p.getMessage() + ")"));
                continue;
            }
            ChunkEntry entry = strataEntry(index);
            boolean covered = entry != null && !entry.corrupted();
            if (headerDamaged && !covered && storage != null && !storage.external()) {
                classified.add(new Mcc(file, MccKind.STRAY, "that header is damaged, and the chunk was found inside"
                        + " the .mca, which may be an older version"));
                continue;
            }
            if (storage != null) {
                String header = "the header of " + name.getFileName() + " lists " + Text.chunk(index);
                classified.add(storage.external()
                        ? new Mcc(file, MccKind.REFERENCED, header + " as external")
                        : new Mcc(file, MccKind.DEAD, header + " as internal, so it is a stale leftover of a chunk"
                                + " that shrank"));
                continue;
            }
            if (covered) {
                classified.add(new Mcc(file, MccKind.DEAD, "the .strata has a "
                        + (entry.tombstone() ? "tombstone" : "record") + " for " + Text.chunk(index)
                        + " and the .mca does not list it as external, so it is the leftover of an interrupted"
                        + " export or convert"));
            } else {
                classified.add(new Mcc(file, MccKind.STRAY, entry != null
                        ? "the .strata entry for its chunk is corrupted"
                        : "the .strata has no record or tombstone for its chunk"));
            }
        }
        return new MccFiles(classified, classified.stream().noneMatch(m -> m.kind() == MccKind.UNDETERMINED));
    }

    /**
     * Refuses the region if an {@code .mcc} may be the only copy of a chunk ({@link MccKind#STRAY}): a command that
     * would delete or replace the region's files reports it instead and keeps every file, as the plugin does.
     *
     * @throws RegionFailure naming each such file
     */
    void requireNoStray(MccFiles files) throws IOException {
        List<String> lines = strayLines(files, "so nothing was changed");
        if (!lines.isEmpty()) {
            throw new RegionFailure(lines);
        }
    }

    /** One report line per {@link MccKind#STRAY} file; {@code consequence} says what that means for the command. */
    List<String> strayLines(MccFiles files, String consequence) {
        List<String> lines = new ArrayList<>();
        Path name = mcaPath();
        for (Mcc mcc : files.ofKind(MccKind.STRAY)) {
            lines.add(ctx.label(mcc.file()) + ": "
                    + (mca != null
                            ? "no chunk of " + name.getFileName() + " lists it as external in the header"
                            : "there is no " + name.getFileName())
                    + ", and " + mcc.reason() + (mca != null ? " (a damaged header?)" : "")
                    + "; it may be the only copy of a chunk, "
                    + consequence);
        }
        return lines;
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
