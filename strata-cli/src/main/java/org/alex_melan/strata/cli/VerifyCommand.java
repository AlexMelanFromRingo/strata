package org.alex_melan.strata.cli;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.alex_melan.strata.cli.WorldScanner.RegionFiles;
import org.alex_melan.strata.cli.WorldScanner.StorageDir;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

/**
 * {@code strata verify <world>}: reads every chunk of every region that has a {@code .strata} file (all storage
 * folders) and reports the corrupted and the undecodable ones, naming the file and the chunk. A region that also has an
 * {@code .mca} (a world that the plugin is migrating) is read as a server with Strata reads it, see
 * {@link MergedRegion}: the live {@code .strata} records must decode, and every {@code .mca} chunk that no record or
 * tombstone covers must read cleanly. A {@code .strata} that is newer than its {@code .mca} is not an error. An
 * {@code .mca} chunk that a record covers is never read by a server; if it cannot be read it is a warning, because
 * {@code convert} and {@code export} would throw it away. Regions that exist only as {@code .mca} are not looked at.
 * Every file is opened read-only: nothing is created, repaired, truncated or deleted (not even a leftover temporary
 * file), so the command also works on read-only media.
 */
@Command(name = "verify", mixinStandardHelpOptions = true, sortOptions = false,
        description = "Checks that every chunk of the regions that have a .strata file can be read (merged with"
                + " the .mca, if any).")
final class VerifyCommand extends ReadCommand {

    @Option(names = "--threads", paramLabel = "<n>",
            description = "How many regions to read at a time (default: the number of processors).")
    int threads = Runtime.getRuntime().availableProcessors();

    private int regions;
    private int chunks;
    private int notConverted;
    private int bad;

    /** A region whose chunks are being read. */
    private record Job(Path strata, Future<Checked> result) {}

    @Override
    void checkArguments() {
        RecompressCommand.requireThreads(this, threads);
    }

    @Override
    void run(WorldContext ctx) {
        ExecutorService pool = Executors.newFixedThreadPool(threads, task -> {
            Thread thread = new Thread(task, "strata-verify");
            thread.setDaemon(true);
            return thread;
        });
        try {
            List<Job> jobs = new ArrayList<>();
            for (StorageDir storage : ctx.storageDirs()) {
                List<RegionFiles> files;
                try {
                    files = WorldScanner.regions(storage);
                } catch (IOException e) {
                    ctx.reporter().error(ctx.label(storage.dir()) + ": cannot list the folder: " + Text.message(e));
                    continue;
                }
                for (RegionFiles region : files) {
                    Path strata = region.strata();
                    if (strata == null) {
                        notConverted++;
                    } else {
                        jobs.add(new Job(strata,
                                pool.submit(() -> ctx.startingOver(() -> check(ctx, region, strata)))));
                    }
                }
            }
            for (Job job : jobs) {
                report(ctx, job); // in the order of the regions
            }
        } finally {
            pool.shutdownNow();
        }
        if (bad > 0) {
            ctx.reporter().failure(bad + " of " + (regions + bad) + " regions have problems");
        } else {
            String unconverted = notConverted > 0
                    ? "; " + Text.count(notConverted) + " regions are still .mca only (not checked)"
                    : "";
            ctx.out().println("OK: " + Text.count(regions) + " regions, " + Text.count(chunks) + " chunks verified"
                    + unconverted);
        }
    }

    private record Checked(MergedRegion.Validation validation, int chunks) {}

    private static Checked check(WorldContext ctx, RegionFiles region, Path strata) throws IOException {
        try (MergedRegion view = MergedRegion.open(ctx, region.mca(), strata, region.x(), region.z())) {
            return new Checked(view.validate(), view.chunkIndexes().length);
        }
    }

    private void report(WorldContext ctx, Job job) {
        try {
            Checked checked = job.result().get();
            MergedRegion.Validation validation = checked.validation();
            for (String note : validation.notes()) {
                ctx.reporter().warning(note + " (the .strata covers this chunk, so a server never reads it, but convert"
                        + " and export will not remove or replace this .mca until it is repaired, or until they are"
                        + " run with --quarantine-unreadable, which keeps a copy of it in strata/quarantine/ first)");
            }
            if (validation.errors().isEmpty()) {
                regions++;
                chunks += checked.chunks();
            } else {
                bad++;
                ctx.reporter().errors(validation.errors());
            }
        } catch (ExecutionException e) {
            bad++;
            if (e.getCause() instanceof RegionFailure f) {
                ctx.reporter().errors(f.lines());
            } else {
                ctx.reporter().error(ctx.label(job.strata()) + ": " + Text.message(e.getCause()));
            }
        } catch (InterruptedException e) {
            throw new IllegalStateException("interrupted", e);
        }
    }
}
