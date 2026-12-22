package org.alex_melan.strata.cli;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.alex_melan.strata.cli.MergedRegion.Chunk;
import org.alex_melan.strata.cli.MergedRegion.ChunkProblem;
import org.alex_melan.strata.cli.WorldScanner.RegionFiles;
import org.alex_melan.strata.cli.WorldScanner.StorageDir;
import org.alex_melan.strata.format.StorageType;
import org.alex_melan.strata.format.anvil.AnvilRegionReader;
import org.alex_melan.strata.format.anvil.AnvilRegionWriter;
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
 *       removed the {@code .strata}, or {@code --keep-strata}), it is left as it is.
 *   <li>Otherwise the chunks are written with {@link AnvilRegionWriter} to a staging folder
 *       {@code r.<x>.<z>.export.tmp} next to the region file: nothing the world uses is touched yet. The new
 *       {@code .mca} is then read back from there and compared with the merged region it was made from.
 *   <li>Only then are the {@code .mcc} files and the {@code .mca} moved into the world ({@code ATOMIC_MOVE}, the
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
 *       region for good. The next run finds it again and retries.
 * </ol>
 *
 * <p>A region that fails is reported and skipped; the others are still exported, and the exit code is 1.
 *
 * <p>When no {@code .strata} file is left in the world, it is disarmed
 * ({@link org.alex_melan.strata.format.guard.WorldGuard}, spec 6.6): {@code level.dat} gets its original series back
 * and any server opens the world. While one is left (a failed region, {@code --region}, {@code --keep-strata}) it stays
 * armed: a server without Strata would write to the {@code .mca} files what Strata later shadows with its own copy.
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

    private record Selector(StorageType type, int x, int z, String text) {
        boolean matches(RegionFiles region) {
            return region.storage().type() == type && region.x() == x && region.z() == z;
        }
    }

    /** For tests: called with the new {@code .mca} (in its staging folder) right before it is proven. */
    Consumer<Path> beforeProof = mca -> {};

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

    /** For tests: how an {@code .mcc} file that nothing needs any more is deleted. */
    Disk.Deleter deleter = Files::deleteIfExists;

    private final List<Selector> selectors = new ArrayList<>();
    private int exported;
    private int alreadyExported;
    private int failed;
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
        WorldProtection.settle(ctx);
    }

    private void exportRegion(WorldContext ctx, RegionFiles region, Path strata) {
        String label = ctx.label(strata);
        String strataBefore;
        Done done;
        try {
            strataBefore = Disk.stamp(strata);
            done = exportMerged(ctx, region, strata);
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
            failed++;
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
                if (!strataBefore.equals(Disk.stamp(strata))) {
                    throw new IOException("changed while it was being exported (is a server running on this world?)");
                }
                Files.delete(strata);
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

    /** What one region came to; {@code leftoversRemoved} is false if an {@code .mcc} that nothing needs stayed. */
    private record Done(Kind kind, int chunks, boolean leftoversRemoved) {}

    private Done exportMerged(WorldContext ctx, RegionFiles region, Path strata) throws IOException {
        Path existing = region.mca();
        Path dir = region.storage().dir();
        Path mca = region.mcaPath();
        String label = ctx.label(strata);
        FileStates before = existing == null ? null : FileStates.of(existing);
        Path staging = dir.resolve("r." + region.x() + "." + region.z() + ".export.tmp");
        Throwable cleanup = new IOException("removing the staging folder");
        Disk.deleteTreeQuietly(staging, cleanup); // left by a run that crashed; nothing else ever writes this name
        try (MergedRegion view = MergedRegion.open(ctx, existing, strata, region.x(), region.z())) {
            if (existing != null && view.mcaIndexes().length == 0) {
                McaSafety.requireNoDataBehindEmptyHeader(ctx, existing, before);
            }
            // An .mcc that the header does not list and no record or tombstone covers may be the only copy of a chunk
            // whose header entry was damaged: it stops the region. Every other .mcc is in use or dead data (the
            // leftover of an interrupted export or convert, or a stale vanilla artifact), deleted after the proof.
            MergedRegion.MccFiles mccFiles = view.mccFiles();
            view.requireNoStray(mccFiles);
            if (existing != null) {
                List<String> problems = view.validate().all();
                if (!problems.isEmpty()) {
                    throw new RegionFailure(problems);
                }
                if (RegionProof.proveMca(ctx, view, existing, ctx.label(existing)).isEmpty()) {
                    boolean removed = McaSafety.removeLeftovers(ctx, mccFiles,
                            mccFiles.names(MergedRegion.MccKind.REFERENCED), deleter);
                    return new Done(Kind.ALREADY_THERE, 0, removed);
                }
            }
            int count = view.chunkIndexes().length;
            if (count == 0 && existing == null) {
                return new Done(Kind.NOTHING, 0, McaSafety.removeLeftovers(ctx, mccFiles, Set.of(), deleter));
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
            return new Done(Kind.WRITTEN, count, publish(ctx, staged, mca, before, mccFiles));
        } finally {
            Disk.deleteTreeQuietly(staging, cleanup);
        }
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
     * {@code .mca} never refers to an external file that is not there yet, then the old {@code .mcc} files that the new
     * {@code .mca} does not refer to go: the ones the old header listed (orphans now) and dead data (an interrupted
     * run's leftovers, stale files next to internal stubs), each with an {@code info:} line. Only now is it safe to
     * delete them.
     *
     * @return false if one of them could not be deleted
     */
    private boolean publish(WorldContext ctx, Path staged, Path mca, FileStates before,
            MergedRegion.MccFiles mccFiles) throws IOException {
        if (before != null) {
            before.requireUnchanged("exported");
        }
        Path dir = mca.toAbsolutePath().getParent();
        Set<String> newExternals = new HashSet<>();
        for (Path external : externalFiles(staged)) {
            newExternals.add(String.valueOf(external.getFileName()));
            Files.move(external, dir.resolve(external.getFileName()), StandardCopyOption.ATOMIC_MOVE);
        }
        afterExternalsMoved.accept(mca);
        Files.move(staged, mca, StandardCopyOption.ATOMIC_MOVE);
        Disk.syncDirectory(dir);
        afterMcaMoved.accept(mca);
        return McaSafety.removeLeftovers(ctx, mccFiles, newExternals, deleter);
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
        if (failed > 0) {
            parts.add(Text.count(failed) + " regions were NOT exported (see the errors); their files were left"
                    + " as they were");
        }
        if (parts.isEmpty()) {
            parts.add("Nothing to export");
        }
        parts.forEach(out::println);
    }
}
