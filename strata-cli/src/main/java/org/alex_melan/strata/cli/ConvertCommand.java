package org.alex_melan.strata.cli;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import org.alex_melan.strata.cli.MergedRegion.Chunk;
import org.alex_melan.strata.cli.MergedRegion.ChunkProblem;
import org.alex_melan.strata.cli.WorldScanner.RegionFiles;
import org.alex_melan.strata.cli.WorldScanner.StorageDir;
import org.alex_melan.strata.format.FolderSync;
import org.alex_melan.strata.format.StorageType;
import org.alex_melan.strata.format.codec.ChunkCodec;
import org.alex_melan.strata.format.codec.CodecId;
import org.alex_melan.strata.format.codec.EncodedChunk;
import org.alex_melan.strata.format.codec.ZstdDictionary;
import org.alex_melan.strata.format.container.ChunkEntry;
import org.alex_melan.strata.format.container.ContainerOptions;
import org.alex_melan.strata.format.container.RegionContainer;
import org.jspecify.annotations.Nullable;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParameterException;

/**
 * {@code strata convert <world>}: every {@code r.<x>.<z>.mca} is moved into {@code r.<x>.<z>.strata}.
 *
 * <h2>One region</h2>
 *
 * <p>A region that has both files is the normal state of a world that the plugin migrates in LAZY mode, so the region
 * is converted as the {@link MergedRegion} that a server with Strata reads: a live {@code .strata} record wins, a
 * tombstone hides the chunk, otherwise the {@code .mca} chunk is used. A region with an {@code .mca} only is the
 * special case without records.
 *
 * <ol>
 *   <li>If every chunk of the {@code .mca} already has an entry (a record or a tombstone) in the {@code .strata}, the
 *       {@code .mca} adds nothing to the region (a run that was interrupted after step 4, or {@code --keep-original}):
 *       every record and every {@code .mca} chunk is read once to prove that nothing unreadable would be thrown away,
 *       and the {@code .strata} stays as it is.
 *   <li>Otherwise a new {@code r.<x>.<z>.strata.tmp} is written with the records of the old {@code .strata} copied as
 *       they are, the chunks that only the {@code .mca} has encoded (zstd, the world's default dictionary), and the
 *       tombstones of deleted chunks that the {@code .mca} still has (they keep hiding it while it exists) or that
 *       have an {@code .mcc} file (it is dead data only while the tombstone covers it, so a crash before the file is
 *       deleted must not leave a file that may look like the only copy of a chunk). Chunks are read with the strict
 *       readers: a chunk that cannot be read in full stops the region, never becomes "no chunk".
 *   <li>The temporary file is closed (forced to disk), opened again with new readers and compared with the merged
 *       region it was made from: the same slots, byte-identical chunks, the same timestamps.
 *   <li>{@code ATOMIC_MOVE} it over the {@code .strata} (if the old one is still as it was) and sync the folder.
 *   <li>Only then delete the {@code .mca} and after it its {@code .mcc} files (not with {@code --keep-original}), and
 *       only if they are still as they were when the region was read. Each deletion is forced to disk before the next
 *       kind of file goes.
 * </ol>
 *
 * <p>Any failure before step 4 deletes the temporary file and touches nothing else; after step 4 the {@code .mca}
 * and {@code .mcc} files may remain, and the next run finishes the job. A {@code .strata} record that is corrupted or
 * does not decode, or an {@code .mca} chunk that cannot be read (covered by a record or not), is reported and the
 * region is left as it is. An {@code .mca} whose header lists no chunks is removed only if the file is empty
 * ({@link McaSafety}); otherwise it is an error, with {@code --keep-original}, too, because none of its chunks can be
 * converted.
 *
 * <p>The {@code .mcc} files of the region are sorted ({@link MergedRegion.MccKind}): the ones that the header lists as
 * external go with the {@code .mca}, dead data (the header lists the slot as internal, or a record or tombstone of
 * the {@code .strata} covers the chunk: the leftover of an interrupted run) goes with it after the proof, with an
 * {@code info:} line; one that the header does not list and the {@code .strata} knows nothing about may be the only
 * copy of a chunk whose header entry was damaged, so the region is reported and every file kept (not checked, but
 * warned about, with {@code --keep-original}, which deletes nothing). A region that only has a {@code .strata} but
 * still {@code .mcc} files (a convert that crashed between the two deletions) is cleaned the same way. A
 * {@code .strata} that already covers every chunk of the {@code .mca}, and its entry in the folder, are forced to disk
 * before the {@code .mca} goes.
 *
 * <p>With {@code --quarantine-unreadable} (ruling R28), an {@code .mca} whose only problems are chunks that the
 * {@code .strata} covers (a record or a tombstone: no server reads them), or whose header is cut short while the region
 * has no {@code .mcc} file, does not stop its region: the file and its {@code .mcc} files are first copied, forced to
 * disk, into {@code <world>/strata/quarantine/} ({@link McaQuarantine}). Without the option such a region is refused,
 * and the refusal names the option.
 *
 * <p>With {@code --dense}, the {@code .strata} file of each region is recompressed when the region is done, whether it
 * was converted by this run or an earlier one ({@link Densifier}).
 *
 * <p>An {@code .mca} whose header proved to be damaged (ruling R24) is always copied there, with its {@code .mcc}
 * files, before it is deleted: where its chunks are was partly guessed.
 *
 * <h2>The world guard</h2>
 *
 * <p>A folder that Paper 26.x has yet to import into its main world is refused ({@link SeparateWorld}).
 *
 * <p>Before the first region, the world is armed ({@link org.alex_melan.strata.format.guard.WorldGuard}, spec 6.6): a
 * server without Strata refuses to open it from then on. If it cannot be armed (a damaged {@code level.dat}), nothing
 * is converted. After the run it stays armed if it holds {@code .strata} files and is disarmed again if it holds none
 * (a world whose region files were all empty). A region that fails is reported and skipped; the others are still
 * converted, and the exit code is 1.
 */
@Command(name = "convert", mixinStandardHelpOptions = true, sortOptions = false,
        description = "Converts the .mca region files of a world to .strata files (the server must be stopped).",
        footer = {"",
                "Every region is proven (decoded again from disk and compared byte for byte with what it was made"
                        + " from) before its .mca and .mcc files are deleted. A region that has both an .mca and a"
                        + " .strata file (a world that the plugin is migrating) is merged: the newer .strata records"
                        + " win. A region that cannot be read or proven is reported and left as it was; the exit code"
                        + " is then 1. Run the command again after fixing the cause: regions that were already"
                        + " converted are not touched."})
final class ConvertCommand extends WorldCommand {

    /** The container's own fsyncs would dominate: the file is forced once, when it is closed. */
    private static final ContainerOptions TEMPORARY_FILE = new ContainerOptions(false, 256, 0.25, 262_144);

    @Option(names = "--keep-original", description = "Do not delete the .mca/.mcc files after they are proven.")
    boolean keepOriginal;

    @Option(names = "--level", paramLabel = "<n>",
            description = "zstd compression level, 1 to 22 (default: ${DEFAULT-VALUE}).")
    int level = ChunkCodec.DEFAULT_LEVEL;

    @Option(names = "--no-dict", description = "Do not use the world's default dictionaries.")
    boolean noDict;

    @Option(names = "--quarantine-unreadable",
            description = "An .mca whose only unreadable chunks are ones the .strata replaces (or whose header is cut"
                    + " short, without .mcc files) is copied to strata/quarantine/ and then removed, instead of"
                    + " stopping its region.")
    boolean quarantineUnreadable;

    @Option(names = "--dense",
            description = "Afterwards store the chunks much more densely, as recompress does: several times slower,"
                    + " about a third of the size.")
    boolean dense;

    @Option(names = "--threads", paramLabel = "<n>",
            description = "With --dense: how many chunks to work on at a time (default: the number of processors).")
    int threads = Runtime.getRuntime().availableProcessors();

    /** For tests: called with the closed temporary file right before it is proven against the merged region. */
    Consumer<Path> beforeProof = tmp -> {};

    /** For tests: how the {@code .strata} that replaces an {@code .mca} is forced to disk before that goes. */
    Disk.FileSync sync = Disk::force;

    /** For tests: how new and deleted files of a folder are forced to disk. */
    Disk.FileSync folderSync = FolderSync::force;

    /** For tests: how an original that nothing needs any more is deleted. */
    Disk.Deleter deleter = Files::deleteIfExists;

    /** For tests: called with the {@code .mca} right after it was deleted and before its {@code .mcc} files go. */
    Consumer<Path> afterMcaDeleted = mca -> {};

    private final Set<StorageType> unusableDictionary = EnumSet.noneOf(StorageType.class);
    private @Nullable McaQuarantine quarantine;
    private int converted;
    private int completed;
    private int alreadyConverted;
    private int emptyFiles;
    private int failed;
    private int originalsLeft;
    private long chunks;
    private long mcaBytes;
    private long strataBytes;

    @Override
    void checkArguments() {
        if (level < 1 || level > 22) {
            throw new ParameterException(spec.commandLine(), "--level must be between 1 and 22, not " + level);
        }
        RecompressCommand.requireThreads(this, threads);
    }

    @Override
    void run(WorldContext ctx) {
        Optional<Path> mainWorld = SeparateWorld.mainWorldOf(ctx.root());
        if (mainWorld.isPresent()) {
            ctx.reporter().error("this folder is not the main world of its server ("
                    + mainWorld.get().getFileName() + " is): Paper 26.x moves such a world into the main one, and"
                    + " could not do that any more if it were converted. Start the server with Paper 26.x once, then"
                    + " convert " + mainWorld.get().getFileName() + ". If this is a world of its own, move the folder"
                    + " away from that server first. Nothing was converted");
            return;
        }
        quarantine = new McaQuarantine(ctx, "convert");
        ctx.removeTemporaryFiles();
        List<RegionFiles> regions = new ArrayList<>();
        for (StorageDir storage : ctx.storageDirs()) {
            try {
                regions.addAll(WorldScanner.regions(storage));
            } catch (IOException e) {
                ctx.reporter().error(ctx.label(storage.dir()) + ": cannot list the folder: " + Text.message(e));
            }
        }
        // Protected before the first .strata file is moved into place, so that no interruption can leave converted
        // regions in a world that a server without Strata would open (spec 6.6).
        if (!regions.isEmpty() && !WorldProtection.armBeforeConverting(ctx)) {
            return;
        }
        try (Densifier densifier = new Densifier(ctx, threads, "convert")) {
            for (RegionFiles region : regions) {
                if (convertRegion(ctx, region) && dense) {
                    densifier.region(region); // region by region: a big world needs little extra space on the disk
                }
            }
            printSummary(ctx);
            if (dense) {
                densifier.printSummary();
            }
        }
        WorldProtection.settle(ctx);
    }

    /** @return whether the region is converted now; if not, its files are as they were */
    private boolean convertRegion(WorldContext ctx, RegionFiles region) {
        Path mca = region.mca();
        Path strata = region.strata();
        try {
            if (mca == null) {
                settleStrataOnly(ctx, region, strata);
            } else {
                ctx.startingOver(() -> {
                    convertMerged(ctx, region, mca, strata);
                    return null;
                });
            }
            return true;
        } catch (RegionFailure f) {
            failed++;
            ctx.reporter().errors(f.lines());
        } catch (IOException | RuntimeException e) {
            failed++;
            ctx.reporter().error(ctx.label(mca != null ? mca : strata) + ": " + Text.message(e));
        }
        return false;
    }

    /**
     * A region that is converted already ({@code .strata} only). Only {@code .mcc} files can be left of it, by a
     * convert that crashed between the deletion of the {@code .mca} and that of its {@code .mcc} files: they are dead
     * data if a record or tombstone covers their chunk, and are deleted after every record has been read once. One that
     * the {@code .strata} knows nothing about may be the only copy of a chunk and stops the region.
     */
    private void settleStrataOnly(WorldContext ctx, RegionFiles region, Path strata) throws IOException {
        if (ctx.externalFiles(region.mcaPath()).isEmpty()) {
            alreadyConverted++;
            return;
        }
        try (MergedRegion view = MergedRegion.open(ctx, null, strata, region.x(), region.z())) {
            MergedRegion.MccFiles mccFiles = view.mccFiles();
            if (keepOriginal) {
                if (!mccFiles.ofKind(MergedRegion.MccKind.STRAY).isEmpty()) {
                    ctx.reporter().warning(String.join("; ", view.strayLines(mccFiles, "so it is kept")));
                }
                alreadyConverted++;
                return;
            }
            view.requireNoStray(mccFiles);
            List<String> problems = view.validate().all();
            if (!problems.isEmpty()) {
                throw new RegionFailure(problems);
            }
            alreadyConverted++;
            if (!McaSafety.removeLeftovers(ctx, mccFiles, Set.of(), false, deleter, folderSync)) {
                originalsLeft++;
            }
        }
    }

    /** One region that has an {@code .mca} and maybe a {@code .strata}; see the class description. */
    private void convertMerged(WorldContext ctx, RegionFiles region, Path mca, @Nullable Path strata)
            throws IOException {
        Path target = region.strataPath();
        Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
        FileStates before = FileStates.of(mca, ctx.externalFiles(mca));
        String strataBefore = strata == null ? null : Disk.stamp(strata);
        Files.deleteIfExists(tmp); // left by a run that crashed, or by the first attempt at this region

        if (McaQuarantine.truncatedWithoutMcc(mca, before)) {
            // Nothing in it can be read: with --quarantine-unreadable it is kept in the quarantine and removed.
            String reason = McaQuarantine.truncatedReason(mca);
            if (!quarantineUnreadable) {
                throw new RegionFailure(ctx.label(mca) + ": " + reason + "; nothing was changed ("
                        + McaQuarantine.HINT + ")");
            }
            Objects.requireNonNull(quarantine).keep(mca, List.of(), List.of(ctx.label(mca) + ": " + reason));
            emptyFiles++;
            if (!keepOriginal) {
                if (strata != null) {
                    sync.force(strata);
                    folderSync.force(region.storage().dir());
                }
                deleteOriginals(ctx, mca, before, new MergedRegion.MccFiles(List.of(), true), true, null);
            }
            return;
        }

        boolean emptyMca = false;
        boolean rewritten = false;
        String dropped = null;
        String headerDamage;
        boolean quarantined = false;
        int count = 0;
        MergedRegion.MccFiles mccFiles;
        try (MergedRegion view = MergedRegion.open(ctx, mca, strata, region.x(), region.z())) {
            // An .mcc that the header does not list and no record or tombstone covers may be the only copy of a chunk
            // whose header entry was damaged: it stops the region. Every other .mcc is in use or dead data.
            mccFiles = view.mccFiles();
            headerDamage = view.mcaHeaderDamage();
            if (view.mcaIndexes().length == 0) {
                McaSafety.requireNoDataBehindEmptyHeader(ctx, mca, mccFiles);
                emptyMca = true;
            } else {
                if (!keepOriginal) {
                    view.requireNoStray(mccFiles);
                } else if (!mccFiles.ofKind(MergedRegion.MccKind.STRAY).isEmpty()) {
                    ctx.reporter().warning(String.join("; ", view.strayLines(mccFiles, "so convert without"
                            + " --keep-original refuses this region until the header is repaired")));
                }
                if (!view.hasUncoveredMcaChunks()) {
                    MergedRegion.Validation validation = view.validate();
                    if (!validation.errors().isEmpty()) {
                        throw new RegionFailure(validation.all());
                    }
                    if (!validation.notes().isEmpty()) {
                        quarantined = quarantineCovered(ctx, mca, before, validation.notes());
                    }
                    count = view.chunkIndexes().length;
                    if (!keepOriginal) {
                        // The records that replace the .mca may have been written by a plugin that did not force
                        // them: they are on disk before the original goes.
                        sync.force(strata);
                        folderSync.force(region.storage().dir());
                    }
                } else {
                    ZstdDictionary dictionary = dictionaryFor(ctx, region.storage().type());
                    List<String> notes = new ArrayList<>();
                    count = writeTemporary(ctx, region, view, tmp, dictionary, notes);
                    if (!notes.isEmpty()) {
                        quarantined = quarantineCovered(ctx, mca, before, notes);
                    }
                    beforeProof.accept(tmp);
                    List<String> problems =
                            RegionProof.proveStrata(ctx, view, tmp, region.x(), region.z(), ctx.label(target));
                    if (!problems.isEmpty()) {
                        throw new RegionFailure(problems);
                    }
                    rewritten = true;
                    dropped = view.strataDropped();
                }
            }
        } catch (Throwable t) {
            Disk.deleteQuietly(tmp, t);
            throw t;
        }

        if (rewritten) {
            try {
                if (!Objects.equals(Disk.stamp(target), strataBefore)) {
                    throw new RegionFailure(ctx.label(target) + ": changed while the region was being converted (is a"
                            + " server running on this world?); nothing was replaced");
                }
                if (strata != null && dropped != null) {
                    Objects.requireNonNull(quarantine).keepStrata(strata, dropped);
                }
                Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE);
                folderSync.force(region.storage().dir());
            } catch (Throwable t) {
                Disk.deleteQuietly(tmp, t);
                throw t;
            }
            converted++;
            chunks += count;
            mcaBytes += before.totalBytes();
            strataBytes += Files.size(target);
        } else if (emptyMca) {
            emptyFiles++;
        } else {
            completed++;
        }
        if (!keepOriginal) {
            deleteOriginals(ctx, mca, before, mccFiles, quarantined, headerDamage);
        }
    }

    /**
     * Chunks of the {@code .mca} that cannot be read, all of them covered by the {@code .strata} (no server reads
     * them): the region stops, unless {@code --quarantine-unreadable} has the old files copied to the quarantine first
     * (ruling R28).
     */
    private boolean quarantineCovered(WorldContext ctx, Path mca, FileStates before, List<String> notes)
            throws IOException {
        if (!quarantineUnreadable) {
            List<String> lines = new ArrayList<>(notes);
            lines.add(ctx.label(mca) + ": the .strata replaces these chunks, so no server reads them, but removing the"
                    + " file would throw them away; nothing was changed (" + McaQuarantine.HINT + ")");
            throw new RegionFailure(lines);
        }
        Objects.requireNonNull(quarantine).keep(mca, before.externals(), notes);
        return true;
    }

    /** The default dictionary of a storage type; null if there is none or with {@code --no-dict}. */
    private @Nullable ZstdDictionary dictionaryFor(WorldContext ctx, StorageType type) throws RegionFailure {
        if (noDict) {
            return null;
        }
        if (unusableDictionary.contains(type)) {
            throw new RegionFailure(List.of()); // already reported, once, for the whole type
        }
        try {
            return ctx.defaultDictionary(type).orElse(null);
        } catch (IOException e) {
            unusableDictionary.add(type);
            throw new RegionFailure("cannot use the default dictionary for " + type.dirName() + " files ("
                    + Text.message(e) + "): no " + type.dirName() + " file is converted");
        }
    }

    /**
     * Writes the merged region into {@code tmp} and closes it (forced to disk): the live records of the old {@code
     * .strata} as they are, the chunks only the {@code .mca} has encoded, and a tombstone for every deleted chunk that
     * the {@code .mca} still has or that has an {@code .mcc} file. Every chunk of the {@code .mca}, covered or not, is
     * read, so that nothing unreadable is thrown away with it.
     *
     * @param notes receives a line for each covered {@code .mca} chunk that cannot be read (no server reads it)
     * @return the number of chunks of the merged region
     * @throws RegionFailure naming every chunk of the merged region that could not be read or encoded (and the
     *     covered ones that could not be read either); the caller deletes {@code tmp}
     */
    private int writeTemporary(WorldContext ctx, RegionFiles region, MergedRegion view, Path tmp,
            @Nullable ZstdDictionary dictionary, List<String> notes) throws IOException {
        RegionContainer container = RegionContainer.open(tmp, region.x(), region.z(), TEMPORARY_FILE);
        try {
            List<String> problems = new ArrayList<>();
            // A tombstone that covers an .mcc file stays in the new .strata until the file is gone: it is what makes
            // the file dead data (a leftover that convert or export may delete) and not a possible only copy.
            Set<Integer> mccSlots = view.mccSlots();
            for (int index = 0; index < 1024; index++) {
                int x = index & 31;
                int z = index >> 5;
                ChunkEntry entry = view.strataEntry(index);
                boolean inMca = view.mcaHas(index);
                try {
                    if (entry == null) {
                        if (inMca) {
                            Chunk chunk = view.readMca(index);
                            if (problems.isEmpty()) {
                                container.write(x, z, encode(view, index, chunk, dictionary), chunk.timestamp());
                            }
                        }
                        continue;
                    }
                    if (entry.tombstone()) {
                        if ((inMca || mccSlots.contains(index)) && problems.isEmpty()) {
                            // keeps hiding the .mca chunk while it exists, and keeps its .mcc dead until it is deleted
                            container.delete(x, z, entry.timestamp());
                        }
                    } else {
                        EncodedChunk record = view.readRecord(index);
                        if (problems.isEmpty()) {
                            container.write(x, z, record, entry.timestamp());
                        }
                    }
                } catch (ChunkProblem p) {
                    problems.add(p.line());
                }
                if (entry != null && inMca) {
                    try {
                        view.readMca(index); // covered, never read by a server, but not to be thrown away unread
                    } catch (ChunkProblem p) {
                        notes.add(p.line());
                    }
                }
            }
            if (!problems.isEmpty()) {
                List<String> all = new ArrayList<>(problems);
                all.addAll(notes);
                throw new RegionFailure(all);
            }
            container.close();
        } catch (Throwable t) {
            Disk.closeQuietly(container, t);
            throw t;
        }
        return view.chunkIndexes().length;
    }

    private EncodedChunk encode(MergedRegion view, int index, Chunk chunk, @Nullable ZstdDictionary dictionary)
            throws ChunkProblem {
        try {
            byte[] raw = chunk.raw();
            return ChunkCodec.encode(raw, 0, raw.length, CodecId.ZSTD, level, dictionary);
        } catch (RuntimeException e) {
            throw view.problem(MergedRegion.Source.MCA, index, "cannot be encoded: " + Text.message(e), e);
        }
    }

    /**
     * Deletes the {@code .mca} first and its {@code .mcc} files after it: a crash in between leaves {@code .mcc}
     * files that nothing refers to, which the next run recognises as dead data (a {@code .strata} record or tombstone
     * covers their chunk: the rewrite keeps the tombstones that cover an {@code .mcc} file) and deletes, whereas the
     * other order would leave an {@code .mca} that points to nothing. The
     * {@code .mcc} files are those of the classification made before anything was changed; none of them may be the
     * only copy of a chunk. One whose stub cannot be read ({@link MergedRegion.MccKind#UNDETERMINED}) stops the
     * deletion, unless the region's files were copied to the quarantine ({@code quarantined}, R28; follow-up N3): then
     * it goes with the others. If the header of the {@code .mca} is damaged ({@code headerDamage} says how), and its
     * files were not copied yet, they are now: where its chunks are was partly guessed (R24). Failures are reported
     * here, not thrown: the region itself was converted.
     */
    private void deleteOriginals(WorldContext ctx, Path mca, FileStates before, MergedRegion.MccFiles mccFiles,
            boolean quarantined, @Nullable String headerDamage) {
        boolean deleted = false;
        try {
            if (headerDamage != null && !quarantined) {
                Objects.requireNonNull(quarantine).keepDamagedHeader(mca, before.externals(), headerDamage);
            }
            before.requireUnchanged();
            if (!mccFiles.determined() && !quarantined) {
                throw new IOException("which .mcc files belong to " + mca.getFileName() + " could not be told ("
                        + McaQuarantine.HINT + ")");
            }
            deleter.delete(mca);
            deleted = true;
            afterMcaDeleted.accept(mca);
            folderSync.force(mca.toAbsolutePath().getParent());
            if (!McaSafety.removeLeftovers(ctx, mccFiles, Set.of(), quarantined, deleter, folderSync)) {
                originalsLeft++;
            }
        } catch (IOException e) {
            originalsLeft++;
            ctx.reporter().error(ctx.label(mca) + (deleted
                    ? ": deleted, but that could not be made durable, so any .mcc files of it were kept (run convert"
                            + " again): "
                    : ": nothing needs this file any more, but it was not removed: ") + Text.message(e));
        }
    }

    private void printSummary(WorldContext ctx) {
        List<String> parts = new ArrayList<>();
        if (converted > 0) {
            parts.add("Converted " + Text.count(converted) + " regions (" + Text.count(chunks) + " chunks): "
                    + Text.size(mcaBytes) + " -> " + Text.size(strataBytes) + " (" + Text.ratio(mcaBytes, strataBytes)
                    + ")" + (keepOriginal ? "; the original files were kept" : ""));
        }
        if (completed > 0) {
            parts.add(Text.count(completed) + " regions already had every chunk of their .mca in the .strata file"
                    + (keepOriginal || originalsLeft > 0 ? "" : "; their originals were removed"));
        }
        if (originalsLeft > 0) {
            parts.add(Text.count(originalsLeft) + " regions are in .strata files, but their originals were not all"
                    + " removed (see the errors); run convert again to finish them");
        }
        if (alreadyConverted > 0) {
            parts.add(Text.count(alreadyConverted) + " regions were already converted");
        }
        if (emptyFiles > 0) {
            parts.add(Text.count(emptyFiles) + " region files without chunks"
                    + (keepOriginal ? " were left" : " were removed"));
        }
        if (failed > 0) {
            parts.add(Text.count(failed) + " regions were NOT converted (see the errors); their files were left"
                    + " as they were");
        }
        McaQuarantine kept = quarantine;
        if (kept != null && kept.files() > 0) {
            parts.add("Copies of " + Text.count(kept.files()) + " damaged files, or of files with data that could"
                    + " not be read, were kept in " + kept.label());
        }
        if (parts.isEmpty()) {
            parts.add("Nothing to convert");
        }
        parts.forEach(ctx.out()::println);
    }
}
