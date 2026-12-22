package org.alex_melan.strata.cli;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.alex_melan.strata.cli.MergedRegion.Chunk;
import org.alex_melan.strata.cli.MergedRegion.ChunkProblem;
import org.alex_melan.strata.cli.WorldScanner.RegionFiles;
import org.alex_melan.strata.cli.WorldScanner.StorageDir;
import org.alex_melan.strata.format.FolderSync;
import org.alex_melan.strata.format.StorageType;
import org.alex_melan.strata.format.anvil.AnvilRegionReader;
import org.alex_melan.strata.format.anvil.AnvilRegionWriter;
import org.jspecify.annotations.Nullable;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParameterException;

/**
 * {@code strata export <world>}: every {@code r.<x>.<z>.strata} becomes a vanilla {@code r.<x>.<z>.mca} (and
 * {@code .mcc} files for oversized chunks) that any Minecraft or Paper without Strata reads.
 *
 * <h2>One region</h2>
 *
 * <p>A region that has both files is the normal state of a world that the plugin migrates in LAZY mode, so what is
 * exported is the {@link MergedRegion} that a server with Strata reads: a live {@code .strata} record wins, a tombstone
 * hides the chunk (it is simply not in the new {@code .mca}), otherwise the chunk of the old {@code .mca} is used.
 *
 * <ol>
 *   <li>Every record and every chunk of an existing {@code .mca} is read first; a corrupted or undecodable record, or
 *       an {@code .mca} chunk that cannot be read (whether a record covers it or not), is reported and the region is
 *       left as it is. An {@code .mca} whose header lists no chunks is replaced only if the file is empty
 *       ({@link McaSafety}).
 *   <li>The {@code .mcc} files of the region are sorted ({@link MergedRegion.MccKind}). One that the header lists as
 *       external is in use. One that the header does not list and that the {@code .strata} knows nothing about (no
 *       record, no tombstone) may be the only copy of a chunk whose header entry was damaged: the region is reported
 *       and left as it is (the plugin keeps both files then, too). Every other one is dead data (the header lists the
 *       slot as internal, or a record or tombstone covers the chunk: the leftover of an interrupted run) and does not
 *       stop the region.
 *   <li>If an existing {@code .mca} already holds exactly the merged chunks (an export that was interrupted before it
 *       removed the {@code .strata}, or {@code --keep-strata}), and its header is sound, it is left as it is; it is
 *       forced to disk, since someone else may have written it.
 *   <li>Otherwise the chunks are written with {@link AnvilRegionWriter} to a staging folder
 *       {@code r.<x>.<z>.export.tmp} next to the region file: nothing the world uses is touched yet. The new
 *       {@code .mca} is then read back from there and compared with the merged region it was made from.
 *   <li>Only then, and if the old {@code .mca} (or its absence) and the {@code .strata} are still as they were, are the
 *       {@code .mcc} files and the {@code .mca} moved into the world ({@code ATOMIC_MOVE}, the
 *       {@code .mca} last, replacing the old one), the old {@code .mcc} files that the new {@code .mca} does not refer
 *       to are deleted (the ones the old header listed, and dead data, each of which gets an {@code info:} line), and
 *       the staging folder is removed. A chunk that
 *       comes from the old {@code .mca} and is external there is carried over as it is, with its compression and its
 *       {@code .mcc} bytes ({@link AnvilRegionWriter#writeStored}); so at every point of a crash each {@code .mcc} on
 *       disk reads with the compression of the stub that refers to it. A chunk from the {@code .strata} that would
 *       replace an old {@code .mcc} that is not zlib is refused (the region is reported and left as it is).
 *   <li>Last, the {@code .strata} is deleted (not with {@code --keep-strata}), if it is still as it was, and only if
 *       every old {@code .mcc} file is gone: a leftover that cannot be deleted is reported, the region counts as
 *       failed, and the {@code .strata} stays (so does the world's protection), because its tombstone or record is
 *       what makes the leftover dead data; without it the file would look like the only copy of a chunk and block the
 *       region for good. The next run finds it again and retries. A {@code .strata} from which a crash took data (its
 *       chunks were exported as their last intact versions) is copied to the quarantine first ({@link McaQuarantine}).
 * </ol>
 *
 * <p>An old {@code .mca} whose header proved to be damaged (ruling R24) is always replaced, even if every chunk was
 * found, and always copied to the quarantine first, with its {@code .mcc} files: where its chunks are was partly
 * guessed.
 *
 * <p>The view, and with it every reader of the old {@code .mca}, is closed before any file of the world is moved or
 * deleted: a file that is open cannot be replaced on Windows.
 *
 * <p>With {@code --quarantine-unreadable} (ruling R28), an old {@code .mca} whose only problems are chunks that the
 * {@code .strata} covers (no server reads them), or whose header is cut short while the region has no {@code .mcc}
 * file, does not stop its region: the file and its {@code .mcc} files are first copied, forced to disk, into
 * {@code <world>/strata/quarantine/} ({@link McaQuarantine}). Without the option such a region is refused, and the
 * refusal names the option.
 *
 * <p>A region that fails is reported and skipped; the others are still exported, and the exit code is 1.
 *
 * <p>When no {@code .strata} file is left in the world, it is disarmed ({@link
 * org.alex_melan.strata.format.guard.WorldGuard}, spec 6.6): {@code level.dat} gets its original series back and any
 * server opens the world, but not before every deletion is on disk: a {@code .strata} that a power failure brought back
 * would hide what such a server writes. While one is left (a failed region, {@code --region}, {@code --keep-strata}) it
 * stays armed: a server without Strata would write to the {@code .mca} files what Strata later shadows with its own
 * copy.
 */
@Command(name = "export", mixinStandardHelpOptions = true, sortOptions = false,
        description = "Converts .strata files back to vanilla .mca files (the server must be stopped).",
        footer = {"",
                "--region selects regions by storage type and region coordinates, in every dimension that has them,"
                        + " e.g. --region region:-1,0 --region poi:-1,0. A region that has both an .mca and a .strata"
                        + " file (a world that the plugin is migrating) is merged: the .strata records win, deleted"
                        + " chunks stay deleted, and the new .mca replaces the old one once it is proven. A region that"
                        + " cannot be read or proven is reported and left as it was (exit code 1)."})
final class ExportCommand extends WorldCommand {

    private static final Pattern SELECTOR = Pattern.compile("(region|entities|poi):(-?\\d+),(-?\\d+)");

    @Option(names = "--region", paramLabel = "<type>:<x>,<z>",
            description = "Export only this region (region, entities or poi; region coordinates). Repeatable.")
    List<String> regionSpecs = new ArrayList<>();

    @Option(names = "--keep-strata", description = "Do not delete the .strata files after they are proven.")
    boolean keepStrata;

    @Option(names = "--quarantine-unreadable",
            description = "An old .mca whose only unreadable chunks are ones the .strata replaces (or whose header is"
                    + " cut short, without .mcc files) is copied to strata/quarantine/ and then replaced, instead of"
                    + " stopping its region.")
    boolean quarantineUnreadable;

    private record Selector(StorageType type, int x, int z, String text) {
        boolean matches(RegionFiles region) {
            return region.storage().type() == type && region.x() == x && region.z() == z;
        }
    }

    /** For tests: called with the new {@code .mca} (in its staging folder) right before it is proven. */
    Consumer<Path> beforeProof = mca -> {};

    /** For tests: called with each new {@code .mcc} file after it was moved into the world. */
    Consumer<Path> afterExternalMoved = mcc -> {};

    /**
     * For tests: called with the path of the {@code .mca} after the new {@code .mcc} files were moved into the world
     * and before the {@code .mca} is: a throwing hook leaves the files of a crash at that point.
     */
    Consumer<Path> afterExternalsMoved = mca -> {};

    /**
     * For tests: called with the path of the {@code .mca} after it was moved into the world and before the old
     * {@code .mcc} files that it no longer refers to are deleted.
     */
    Consumer<Path> afterMcaMoved = mca -> {};

    /** For tests: how a file that nothing needs any more is deleted. */
    Disk.Deleter deleter = Files::deleteIfExists;

    /** For tests: how an {@code .mca} that this run did not write is forced to disk before the {@code .strata} goes. */
    Disk.FileSync sync = Disk::force;

    /** For tests: how new and deleted files of a folder are forced to disk. */
    Disk.FileSync folderSync = FolderSync::force;

    /** Folders that lost a {@code .strata} file: forced to disk before the world's protection goes. */
    private final Set<Path> strataDeletedIn = new LinkedHashSet<>();
    private final List<Selector> selectors = new ArrayList<>();
    private @Nullable McaQuarantine quarantine;
    private int exported;
    private int alreadyExported;
    private int failed;
    private int leftoversKept;
    private long chunks;

    @Override
    void checkArguments() {
        for (String spec : regionSpecs) {
            Matcher m = SELECTOR.matcher(spec);
            if (!m.matches()) {
                throw invalid(spec);
            }
            try {
                selectors.add(new Selector(StorageType.fromDirName(m.group(1)).orElseThrow(),
                        Integer.parseInt(m.group(2)), Integer.parseInt(m.group(3)), spec));
            } catch (NumberFormatException e) {
                throw invalid(spec);
            }
        }
    }

    private ParameterException invalid(String spec) {
        return new ParameterException(spec(), "invalid value '" + spec + "' for option '--region': expected"
                + " <type>:<x>,<z> with a type of region, entities or poi, e.g. region:-1,0");
    }

    private picocli.CommandLine spec() {
        return spec.commandLine();
    }

    @Override
    void run(WorldContext ctx) {
        quarantine = new McaQuarantine(ctx, "export");
        ctx.removeTemporaryFiles();
        Set<Selector> matched = new HashSet<>();
        for (StorageDir storage : ctx.storageDirs()) {
            List<RegionFiles> regions;
            try {
                regions = WorldScanner.regions(storage);
            } catch (IOException e) {
                ctx.reporter().error(ctx.label(storage.dir()) + ": cannot list the folder: " + Text.message(e));
                continue;
            }
            for (RegionFiles region : regions) {
                List<Selector> hits = selectors.stream().filter(s -> s.matches(region)).toList();
                matched.addAll(hits);
                if (region.strata() != null && (selectors.isEmpty() || !hits.isEmpty())) {
                    exportRegion(ctx, region, region.strata());
                }
            }
        }
        for (Selector selector : selectors) {
            if (!matched.contains(selector)) {
                ctx.reporter().error("--region " + selector.text() + ": no such region in this world");
            }
        }
        printSummary(ctx.out());
        for (Path folder : strataDeletedIn) {
            try {
                folderSync.force(folder);
            } catch (IOException e) {
                ctx.reporter().error(ctx.label(folder) + ": .strata files were deleted, but that could not be made"
                        + " durable (" + Text.message(e) + "); the world stays protected against servers without"
                        + " Strata. Run the export again to settle that");
                return;
            }
        }
        WorldProtection.settle(ctx);
    }

    private void exportRegion(WorldContext ctx, RegionFiles region, Path strata) {
        String label = ctx.label(strata);
        String strataBefore;
        Done done;
        try {
            strataBefore = Disk.stamp(strata);
            if (strataBefore == null) {
                throw new RegionFailure(label + ": vanished before it could be exported (is a server or another tool"
                        + " changing this world?); nothing was written for this region");
            }
            done = ctx.startingOver(() -> exportMerged(ctx, region, strata, strataBefore));
        } catch (RegionFailure f) {
            failed++;
            ctx.reporter().errors(f.lines());
            return;
        } catch (IOException | RuntimeException e) {
            failed++;
            ctx.reporter().error(label + ": " + Text.message(e));
            return;
        }
        if (!done.leftoversRemoved()) {
            leftoversKept++;
            ctx.reporter().error(label + ": .mcc files that are no longer needed could not be removed (see above), so"
                    + " the .strata was kept: its records and tombstones are what makes them dead data. Run the"
                    + " export again to retry");
            return;
        }
        switch (done.kind()) {
            case ALREADY_THERE -> alreadyExported++;
            case WRITTEN -> {
                exported++;
                chunks += done.chunks();
            }
            case NOTHING -> exported++; // nothing but tombstones: no chunk, so no file
        }
        if (!keepStrata) {
            try {
                if (!Objects.equals(strataBefore, Disk.stamp(strata))) {
                    throw new IOException("changed while it was being exported (is a server running on this world?)");
                }
                if (done.dropped() != null) {
                    Objects.requireNonNull(quarantine).keepStrata(strata, done.dropped());
                }
                strataDeletedIn.add(region.storage().dir());
                deleter.delete(strata);
            } catch (IOException e) {
                ctx.reporter().error(label + ": the .mca file is in place, but the .strata was not removed: "
                        + Text.message(e));
            }
        }
    }

    /** One region that has a {@code .strata} and maybe an {@code .mca}; see the class description. */
    private enum Kind {
        /** The new {@code .mca} was written and put in place. */
        WRITTEN,
        /** The existing {@code .mca} already held exactly the merged chunks. */
        ALREADY_THERE,
        /** The merged region has no chunk and there was no {@code .mca}: no file. */
        NOTHING
    }

    /**
     * What one region came to; {@code leftoversRemoved} is false if an {@code .mcc} that nothing needs stayed;
     * {@code dropped} is what a crash left in the {@code .strata} ({@link MergedRegion#strataDropped}).
     */
    private record Done(Kind kind, int chunks, boolean leftoversRemoved, @Nullable String dropped) {}

    /**
     * What the view decided, to be carried out once it is closed: {@code staged} is the proven new {@code .mca} for
     * {@link Kind#WRITTEN}; {@code keep} are the {@code .mcc} files that stay; {@code quarantined} says that the old
     * {@code .mca} and all {@code .mcc} files were copied to the quarantine.
     */
    private record Plan(Kind kind, int chunks, @Nullable Path staged, MergedRegion.MccFiles mccFiles,
            Set<String> keep, boolean quarantined, @Nullable String dropped) {}

    private Done exportMerged(WorldContext ctx, RegionFiles region, Path strata, String strataBefore)
            throws IOException {
        Path staging = region.storage().dir().resolve("r." + region.x() + "." + region.z() + ".export.tmp");
        try {
            Disk.deleteTree(staging); // left by a run that crashed: nothing in it may reach the world
        } catch (IOException e) {
            throw new IOException("the staging folder of an earlier run cannot be removed: " + Text.message(e), e);
        }
        Done done;
        try {
            done = exportThrough(ctx, region, strata, strataBefore, staging);
        } catch (Throwable t) {
            try {
                Disk.deleteTree(staging);
            } catch (IOException e) {
                t.addSuppressed(e); // the next run removes it
            }
            throw t;
        }
        try {
            Disk.deleteTree(staging);
        } catch (IOException e) {
            ctx.reporter().warning(ctx.label(staging) + ": the region was exported, but its staging folder could not"
                    + " be removed (nothing uses it): " + Text.message(e));
        }
        return done;
    }

    private Done exportThrough(WorldContext ctx, RegionFiles region, Path strata, String strataBefore, Path staging)
            throws IOException {
        Path existing = region.mca();
        Path dir = region.storage().dir();
        Path mca = region.mcaPath();
        FileStates before = existing == null
                ? null
                : FileStates.of(existing, ctx.externalFiles(existing));
        // An .mca whose header is cut short (and that has no .mcc file) holds nothing that can be read: with
        // --quarantine-unreadable it is kept in the quarantine and the region is exported as if it were not there.
        Path truncated = null;
        if (existing != null && McaQuarantine.truncatedWithoutMcc(existing, before)) {
            String reason = McaQuarantine.truncatedReason(existing);
            if (!quarantineUnreadable) {
                throw new RegionFailure(ctx.label(existing) + ": " + reason + "; nothing was changed ("
                        + McaQuarantine.HINT + ")");
            }
            Objects.requireNonNull(quarantine).keep(existing, List.of(), List.of(ctx.label(existing) + ": "
                    + reason));
            truncated = existing;
        }
        Plan plan;
        String headerDamage;
        try (MergedRegion view = MergedRegion.open(ctx, truncated != null ? null : existing, strata, region.x(),
                region.z())) {
            plan = plan(ctx, view, truncated != null ? null : existing, before, staging, mca, ctx.label(strata));
            headerDamage = view.mcaHeaderDamage();
        }
        if (existing != null && before != null && headerDamage != null && !plan.quarantined()) {
            // Where its chunks are was partly guessed (R24): with a copy, that can be undone.
            Objects.requireNonNull(quarantine).keepDamagedHeader(existing, before.externals(), headerDamage);
        }
        // Every reader of the old .mca is closed now: a file that is open cannot be replaced or deleted everywhere
        // (Windows refuses the move of the new .mca over it).
        requireAsBefore(ctx, mca, before, strata, strataBefore);
        Set<String> keep = plan.keep();
        switch (plan.kind()) {
            case ALREADY_THERE -> {
                // Someone else may have written these files and not have forced them.
                sync.force(mca);
                for (MergedRegion.Mcc used : plan.mccFiles().ofKind(MergedRegion.MccKind.REFERENCED)) {
                    sync.force(used.file());
                }
                folderSync.force(dir);
            }
            case NOTHING -> {
                if (truncated != null) {
                    deleter.delete(truncated); // its copy is in the quarantine; the region has no chunk
                    folderSync.force(dir);
                }
            }
            case WRITTEN -> keep = publish(Objects.requireNonNull(plan.staged()), mca);
        }
        return new Done(plan.kind(), plan.chunks(), McaSafety.removeLeftovers(ctx, plan.mccFiles(), keep,
                plan.quarantined(), deleter, folderSync), plan.dropped());
    }

    /** Nothing is replaced or deleted if anyone wrote to the region since it was read. */
    private static void requireAsBefore(WorldContext ctx, Path mca, @Nullable FileStates before, Path strata,
            String strataBefore) throws IOException {
        if (before != null) {
            before.requireUnchanged("exported");
        } else if (Files.exists(mca, LinkOption.NOFOLLOW_LINKS)) {
            throw new RegionFailure(ctx.label(mca) + ": appeared while the region was being exported (is a server"
                    + " running on this world?); nothing was replaced");
        }
        if (!strataBefore.equals(Disk.stamp(strata))) {
            throw new RegionFailure(ctx.label(strata) + ": changed while it was being exported (is a server running on"
                    + " this world?); nothing was replaced");
        }
    }

    /**
     * Reads, checks and (if the region needs a new {@code .mca}) writes and proves it in {@code staging}, with the
     * view open; nothing in the world is changed here.
     *
     * @param existing the old {@code .mca} as the view has it (null if there is none, or it is quarantined)
     */
    private Plan plan(WorldContext ctx, MergedRegion view, @Nullable Path existing, @Nullable FileStates before,
            Path staging, Path mca, String label) throws IOException {
        // An .mcc that the header does not list and no record or tombstone covers may be the only copy of a chunk
        // whose header entry was damaged: it stops the region. Every other .mcc is in use or dead data (the leftover
        // of an interrupted export or convert, or a stale vanilla artifact), deleted after the proof.
        MergedRegion.MccFiles mccFiles = view.mccFiles();
        if (existing != null && view.mcaIndexes().length == 0) {
            McaSafety.requireNoDataBehindEmptyHeader(ctx, existing, mccFiles);
        }
        view.requireNoStray(mccFiles);
        String dropped = view.strataDropped();
        boolean quarantined = false;
        if (existing != null) {
            MergedRegion.Validation validation = view.validate();
            if (!validation.errors().isEmpty()) {
                throw new RegionFailure(validation.all());
            }
            if (!validation.notes().isEmpty()) {
                quarantineCovered(ctx, existing, Objects.requireNonNull(before), validation.notes());
                quarantined = true;
            }
            // A damaged header is replaced even if every chunk was found: other tools believe it.
            if (view.mcaHeaderDamage() == null
                    && RegionProof.proveMca(ctx, view, existing, ctx.label(existing)).isEmpty()) {
                return new Plan(Kind.ALREADY_THERE, 0, null, mccFiles, mccFiles.names(MergedRegion.MccKind.REFERENCED),
                        quarantined, dropped);
            }
        }
        int count = view.chunkIndexes().length;
        if (count == 0 && existing == null) {
            return new Plan(Kind.NOTHING, 0, null, mccFiles, Set.of(), quarantined, dropped);
        }
        Path staged = staging.resolve(mca.getFileName());
        Files.createDirectories(staging);
        writeStaged(view, label, staged);
        beforeProof.accept(staged);
        List<String> problems = RegionProof.proveMca(ctx, view, staged, ctx.label(mca));
        if (!problems.isEmpty()) {
            List<String> lines = new ArrayList<>(problems);
            lines.add(label + ": the " + mca.getFileName() + " that was just written does not match, so it was not"
                    + " put in place; the .strata was kept");
            throw new RegionFailure(lines);
        }
        requireReadableAtEveryStep(ctx, view, staged);
        return new Plan(Kind.WRITTEN, count, staged, mccFiles, Set.of(), quarantined, dropped);
    }

    /**
     * Chunks of the old {@code .mca} that cannot be read, all of them covered by the {@code .strata} (no server reads
     * them): the region stops, unless {@code --quarantine-unreadable} has the old files copied to the quarantine first
     * (ruling R28).
     */
    private void quarantineCovered(WorldContext ctx, Path existing, FileStates before, List<String> notes)
            throws IOException {
        if (!quarantineUnreadable) {
            List<String> lines = new ArrayList<>(notes);
            lines.add(ctx.label(existing) + ": the .strata replaces these chunks, so no server reads them, but"
                    + " replacing the file would throw them away; nothing was changed (" + McaQuarantine.HINT + ")");
            throw new RegionFailure(lines);
        }
        Objects.requireNonNull(quarantine).keep(existing, before.externals(), notes);
    }

    /**
     * Writes the chunks of the merged region to {@code staged} with the writer discipline: {@code close()} of an
     * {@link AnvilRegionWriter} commits what was written, so anything that goes wrong while its chunks are produced
     * must {@code abort()} it first; it is never a try-with-resources resource around reads that can fail.
     */
    private static void writeStaged(MergedRegion view, String label, Path staged) throws IOException {
        AnvilRegionWriter writer = AnvilRegionWriter.create(staged);
        try {
            List<String> problems = new ArrayList<>();
            for (int index : view.chunkIndexes()) {
                try {
                    Chunk chunk = view.read(index);
                    if (chunk == null) {
                        problems.add(label + " " + Text.chunk(index) + ": the chunk disappeared while it was read");
                    } else if (problems.isEmpty()) {
                        AnvilRegionReader.Storage storage =
                                chunk.source() == MergedRegion.Source.MCA ? view.mcaStorage(index) : null;
                        if (storage != null && storage.external()) {
                            // Carried over as it is, with its own compression: its .mcc file is replaced by an
                            // identical one, so that it reads correctly under the old stub and under the new one.
                            writer.writeStored(index & 31, index >> 5, storage.version(),
                                    Files.readAllBytes(view.mccPath(index)), chunk.timestamp());
                        } else {
                            writer.write(index & 31, index >> 5, chunk.raw(), chunk.timestamp());
                        }
                    }
                } catch (ChunkProblem p) {
                    problems.add(p.line());
                }
            }
            if (!problems.isEmpty()) {
                throw new RegionFailure(problems);
            }
            writer.close();
        } catch (Throwable t) {
            writer.abort();
            throw t;
        }
    }

    /**
     * The invariant of the publish: at every point of a crash, every {@code .mcc} file on disk reads correctly with
     * the compression of the stub that refers to it. The new {@code .mcc} files are moved in before the {@code .mca}
     * that refers to them, so one that replaces an old {@code .mcc} of the same chunk must read under the old stub
     * too: it is a copy of it (a chunk carried over from the old {@code .mca}) or the old stub says zlib, which is
     * what the writer uses for chunks that come from the {@code .strata}. Anything else, say an old lz4 chunk that a
     * newer, again oversized record from the {@code .strata} replaces, would be unreadable (or read as garbage)
     * between the moves, so the region is refused before anything is moved.
     */
    private static void requireReadableAtEveryStep(WorldContext ctx, MergedRegion view, Path staged)
            throws IOException {
        record Old(Path file, AnvilRegionReader.Storage storage) {}
        Map<String, Old> old = new HashMap<>();
        for (Map.Entry<Integer, AnvilRegionReader.Storage> slot : view.externalSlots().entrySet()) {
            Path file = view.mccPath(slot.getKey());
            old.put(String.valueOf(file.getFileName()), new Old(file, slot.getValue()));
        }
        List<String> lines = new ArrayList<>();
        for (Path fresh : externalFiles(staged)) {
            Old current = old.get(String.valueOf(fresh.getFileName()));
            if (current == null || current.storage().version() == 2 || Files.mismatch(fresh, current.file()) == -1) {
                continue;
            }
            lines.add(ctx.label(current.file()) + ": the new .mca needs this file for a chunk that comes from the"
                    + " .strata, but the old .mca still refers to it as " + compressionName(current.storage().version())
                    + "; replacing it before the .mca is in place would leave that chunk unreadable after a crash,"
                    + " so the region was not exported (run convert first, then export)");
        }
        if (!lines.isEmpty()) {
            throw new RegionFailure(lines);
        }
    }

    private static String compressionName(int version) {
        return switch (version) {
            case 1 -> "gzip";
            case 2 -> "zlib";
            case 3 -> "uncompressed";
            case 4 -> "lz4";
            default -> "compression " + version;
        };
    }

    /**
     * Puts the proven files in the world: the new {@code .mcc} files first and the {@code .mca} last, so that the
     * {@code .mca} never refers to an external file that is not there yet. Only after it is it safe to delete the old
     * {@code .mcc} files that the new {@code .mca} does not refer to: the ones the old header listed (orphans now) and
     * dead data (an interrupted run's leftovers, stale files next to internal stubs).
     *
     * @return the names of the {@code .mcc} files that the new {@code .mca} refers to
     */
    private Set<String> publish(Path staged, Path mca) throws IOException {
        Path dir = mca.toAbsolutePath().getParent();
        Set<String> newExternals = new HashSet<>();
        for (Path external : externalFiles(staged)) {
            newExternals.add(String.valueOf(external.getFileName()));
            Path target = dir.resolve(external.getFileName());
            Files.move(external, target, StandardCopyOption.ATOMIC_MOVE);
            afterExternalMoved.accept(target);
        }
        afterExternalsMoved.accept(mca);
        Files.move(staged, mca, StandardCopyOption.ATOMIC_MOVE);
        folderSync.force(dir);
        afterMcaMoved.accept(mca);
        return newExternals;
    }

    private static List<Path> externalFiles(Path mca) throws IOException {
        try {
            return AnvilRegionReader.externalFiles(mca);
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
    }

    private void printSummary(PrintWriter out) {
        List<String> parts = new ArrayList<>();
        if (exported > 0) {
            parts.add("Exported " + Text.count(exported) + " regions (" + Text.count(chunks) + " chunks)"
                    + (keepStrata ? "; the .strata files were kept" : ""));
        }
        if (alreadyExported > 0) {
            parts.add(Text.count(alreadyExported) + " regions already had an .mca file with exactly these chunks"
                    + (keepStrata ? "" : "; their .strata files were removed"));
        }
        if (leftoversKept > 0) {
            parts.add(Text.count(leftoversKept) + " regions were exported, but .mcc files that are no longer needed"
                    + " could not be removed, so their .strata files were kept (see the errors); run the export again"
                    + " to finish them");
        }
        if (failed > 0) {
            parts.add(Text.count(failed) + " regions were NOT exported (see the errors); their files were left"
                    + " as they were");
        }
        McaQuarantine kept = quarantine;
        if (kept != null && kept.files() > 0) {
            parts.add("Copies of " + Text.count(kept.files()) + " damaged files, or of files with data that could"
                    + " not be read, were kept in " + kept.label());
        }
        if (parts.isEmpty()) {
            parts.add("Nothing to export");
        }
        parts.forEach(out::println);
    }
}
