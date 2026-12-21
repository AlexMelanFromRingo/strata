package org.alex_melan.strata.cli;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.alex_melan.strata.cli.WorldScanner.RegionFiles;
import org.alex_melan.strata.cli.WorldScanner.StorageDir;
import org.alex_melan.strata.format.StorageType;
import org.alex_melan.strata.format.StrataFormatException;
import org.alex_melan.strata.format.anvil.AnvilRegionReader;
import org.alex_melan.strata.format.anvil.AnvilRegionWriter;
import org.alex_melan.strata.format.codec.ChunkCodec;
import org.alex_melan.strata.format.container.ChunkEntry;
import org.alex_melan.strata.format.container.RegionContainer;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParameterException;

/**
 * {@code strata export <world>}: every {@code r.<x>.<z>.strata} becomes a vanilla {@code r.<x>.<z>.mca} (and
 * {@code .mcc} files for oversized chunks) that any Minecraft or Paper without Strata reads.
 *
 * <h2>One region</h2>
 *
 * <ol>
 *   <li>nothing is written if the {@code .strata} holds a corrupted record or a chunk that does not decode; every
 *       such chunk is named;
 *   <li>if an {@code .mca} already exists it is never replaced: it is compared with the {@code .strata} and is
 *       accepted only if it holds exactly the same chunks (a run that was interrupted before it deleted the
 *       {@code .strata}, or {@code --keep-strata}); otherwise the region is an error and both files stay;
 *   <li>otherwise the chunks are written with {@link AnvilRegionWriter} (temporary files, moved into place when it is
 *       closed), then the {@code .mca} is read back and compared with the {@code .strata} the same way;
 *   <li>only then is the {@code .strata} deleted (not with {@code --keep-strata}).
 * </ol>
 *
 * <p>Chunks that were deleted in the {@code .strata} (tombstones) are simply not in the {@code .mca}. A region that
 * fails is reported and skipped; the others are still exported, and the exit code is 1.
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
                        + " e.g. --region region:-1,0 --region poi:-1,0. An existing .mca file is never replaced: it"
                        + " must hold exactly the chunks of the .strata file, else the region is reported and left"
                        + " as it was (exit code 1)."})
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

    /** For tests: called with the new {@code .mca} right before it is proven against the {@code .strata}. */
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
        Path mca = region.mcaPath();
        String label = ctx.label(strata);
        try {
            if (Files.exists(mca)) {
                requireSameChunks(ctx, region, mca, strata);
                alreadyExported++;
            } else {
                chunks += writeMca(ctx, region, strata, mca);
                exported++;
            }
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
                Files.delete(strata);
            } catch (IOException e) {
                ctx.reporter().error(label + ": the .mca file is in place, but the .strata was not removed: "
                        + Text.message(e));
            }
        }
    }

    /** An {@code .mca} that is already there is kept, and accepted only if it is the same data. */
    private void requireSameChunks(WorldContext ctx, RegionFiles region, Path mca, Path strata) throws IOException {
        List<String> problems = RegionComparer.compare(ctx, mca, strata, region.x(), region.z(), ctx.label(strata));
        if (!problems.isEmpty()) {
            List<String> lines = new ArrayList<>(problems);
            lines.add(ctx.label(strata) + ": " + mca.getFileName() + " exists and does not hold the same chunks; it"
                    + " was not replaced and nothing was deleted (move one of the two files away to go on)");
            throw new RegionFailure(lines);
        }
    }

    /**
     * Writes the {@code .mca} (and {@code .mcc} files) of a region that has none, and proves it.
     *
     * @return the number of chunks written; 0 if the {@code .strata} holds no chunk and no file was written
     */
    private int writeMca(WorldContext ctx, RegionFiles region, Path strata, Path mca) throws IOException {
        String label = ctx.label(strata);
        Set<Path> externalsBefore = new HashSet<>(externalFiles(mca));
        int written;
        try (RegionContainer container =
                RegionContainer.openReadOnly(strata, region.x(), region.z())) {
            written = copyChunks(ctx, container, label, strata, mca, externalsBefore);
        }
        if (written == 0) {
            return 0;
        }
        beforeProof.accept(mca);
        List<String> problems = RegionComparer.compare(ctx, mca, strata, region.x(), region.z(), label);
        if (!problems.isEmpty()) {
            List<String> lines = new ArrayList<>(problems);
            lines.add(label + ": the " + mca.getFileName() + " that was just written does not match; it was removed"
                    + " and the .strata kept");
            Throwable removal = new IOException("removing the unproven export");
            Disk.deleteQuietly(mca, removal);
            removeNewExternals(mca, externalsBefore, removal);
            if (removal.getSuppressed().length > 0) {
                lines.add(label + ": could not remove " + mca.getFileName() + ": "
                        + Text.message(removal.getSuppressed()[0]));
            }
            throw new RegionFailure(lines);
        }
        return written;
    }

    /**
     * The writer discipline: {@code close()} of an {@link AnvilRegionWriter} commits what was written, so anything that
     * goes wrong while its chunks are produced must {@code abort()} it first; it is never a try-with-resources
     * resource around reads that can fail.
     */
    private int copyChunks(WorldContext ctx, RegionContainer container, String label, Path strata, Path mca,
            Set<Path> externalsBefore) throws IOException {
        int[] present = container.presentIndexes().toArray();
        List<String> problems = new ArrayList<>();
        for (int index : present) {
            ChunkEntry entry = container.entry(index & 31, index >> 5).orElseThrow();
            if (entry.corrupted()) {
                problems.add(label + " " + Text.chunk(index) + ": corrupted record (the chunk cannot be read)");
            }
        }
        if (!problems.isEmpty()) {
            throw new RegionFailure(problems);
        }
        if (present.length == 0) {
            return 0;
        }
        AnvilRegionWriter writer = AnvilRegionWriter.create(mca);
        try {
            for (int index : present) {
                int x = index & 31;
                int z = index >> 5;
                byte[] raw;
                try {
                    raw = ChunkCodec.decode(container.read(x, z), ctx.dictionaries());
                } catch (StrataFormatException e) {
                    problems.add(label + " " + Text.chunk(index) + ": " + Text.chunkReason(e, strata, x, z));
                    continue;
                }
                if (problems.isEmpty()) {
                    writer.write(x, z, raw, container.entry(x, z).orElseThrow().timestamp());
                }
            }
            if (!problems.isEmpty()) {
                throw new RegionFailure(problems);
            }
            writer.close();
        } catch (Throwable t) {
            writer.abort();
            if (Files.notExists(mca)) {
                removeNewExternals(mca, externalsBefore, t); // a commit that failed midway leaves moved .mcc files
            }
            throw t;
        }
        return present.length;
    }

    private static List<Path> externalFiles(Path mca) throws IOException {
        try {
            return AnvilRegionReader.externalFiles(mca);
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
    }

    /** Deletes the {@code .mcc} files of the region that were not there before this export began. */
    private static void removeNewExternals(Path mca, Set<Path> before, Throwable primary) {
        try {
            for (Path external : externalFiles(mca)) {
                if (!before.contains(external)) {
                    Disk.deleteQuietly(external, primary);
                }
            }
        } catch (IOException e) {
            primary.addSuppressed(e);
        }
    }

    private void printSummary(PrintWriter out) {
        List<String> parts = new ArrayList<>();
        if (exported > 0) {
            parts.add("Exported " + Text.count(exported) + " regions (" + Text.count(chunks) + " chunks)"
                    + (keepStrata ? "; the .strata files were kept" : ""));
        }
        if (alreadyExported > 0) {
            parts.add(Text.count(alreadyExported) + " regions already had an identical .mca file"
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
