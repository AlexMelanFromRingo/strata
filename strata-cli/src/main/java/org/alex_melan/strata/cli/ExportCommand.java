package org.alex_melan.strata.cli;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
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
 *   <li>If an existing {@code .mca} already holds exactly the merged chunks (an export that was interrupted before it
 *       removed the {@code .strata}, or {@code --keep-strata}), it is left as it is.
 *   <li>Otherwise the chunks are written with {@link AnvilRegionWriter} to a staging folder
 *       {@code r.<x>.<z>.export.tmp} next to the region file: nothing the world uses is touched yet. The new
 *       {@code .mca} is then read back from there and compared with the merged region it was made from.
 *   <li>Only then are the {@code .mcc} files and the {@code .mca} moved into the world ({@code ATOMIC_MOVE}, the
 *       {@code .mca} last, replacing the old one), the old {@code .mcc} files that the new {@code .mca} does not refer
 *       to are deleted, and the staging folder is removed.
 *   <li>Last, the {@code .strata} is deleted (not with {@code --keep-strata}), if it is still as it was.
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
        try {
            strataBefore = Disk.stamp(strata);
            exportMerged(ctx, region, strata);
        } catch (RegionFailure f) {
            failed++;
            ctx.reporter().errors(f.lines());
            return;
        } catch (IOException | RuntimeException e) {
            failed++;
            ctx.reporter().error(label + ": " + Text.message(e));
            return;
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
    private void exportMerged(WorldContext ctx, RegionFiles region, Path strata) throws IOException {
        Path existing = region.mca();
        Path dir = region.storage().dir();
        Path mca = region.mcaPath();
        String label = ctx.label(strata);
        FileStates before = existing == null ? null : FileStates.of(existing);
        Path staging = dir.resolve("r." + region.x() + "." + region.z() + ".export.tmp");
        Throwable cleanup = new IOException("removing the staging folder");
        Disk.deleteTreeQuietly(staging, cleanup); // left by a run that crashed; nothing else ever writes this name
        try (MergedRegion view = MergedRegion.open(ctx, existing, strata, region.x(), region.z())) {
            if (existing != null) {
                if (view.mcaIndexes().length == 0) {
                    McaSafety.requireNoDataBehindEmptyHeader(ctx, existing, before);
                }
                List<String> problems = view.validate().all();
                if (!problems.isEmpty()) {
                    throw new RegionFailure(problems);
                }
                if (RegionProof.proveMca(ctx, view, existing, ctx.label(existing)).isEmpty()) {
                    alreadyExported++;
                    return;
                }
            }
            int count = view.chunkIndexes().length;
            if (count == 0 && existing == null) {
                exported++; // nothing but tombstones: no chunk, so no file
                return;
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
            publish(ctx, staged, mca, before);
            exported++;
            chunks += count;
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
                        writer.write(index & 31, index >> 5, chunk.raw(), chunk.timestamp());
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
     * Puts the proven files in the world: the new {@code .mcc} files first and the {@code .mca} last, so that the
     * {@code .mca} never refers to an external file that is not there yet, then the old {@code .mcc} files that the new
     * {@code .mca} does not refer to go (they are orphans now, and only now is it safe to delete them).
     */
    private static void publish(WorldContext ctx, Path staged, Path mca, FileStates before) throws IOException {
        if (before != null) {
            before.requireUnchanged("exported");
        }
        Path dir = mca.toAbsolutePath().getParent();
        Set<String> newExternals = new HashSet<>();
        for (Path external : externalFiles(staged)) {
            newExternals.add(String.valueOf(external.getFileName()));
            Files.move(external, dir.resolve(external.getFileName()), StandardCopyOption.ATOMIC_MOVE);
        }
        Files.move(staged, mca, StandardCopyOption.ATOMIC_MOVE);
        Disk.syncDirectory(dir);
        if (before != null) {
            for (Path old : before.externals()) {
                if (!newExternals.contains(String.valueOf(old.getFileName()))) {
                    try {
                        Files.deleteIfExists(old);
                    } catch (IOException e) {
                        ctx.reporter().error(ctx.label(old) + ": no longer used by the new .mca, but it could not be"
                                + " removed: " + Text.message(e));
                    }
                }
            }
        }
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
