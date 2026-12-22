package org.alex_melan.strata.cli;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.alex_melan.strata.cli.WorldScanner.RegionFiles;
import org.alex_melan.strata.format.StorageType;
import org.alex_melan.strata.format.StrataFormatException;
import org.alex_melan.strata.format.codec.ChunkCodec;
import org.alex_melan.strata.format.codec.CodecId;
import org.alex_melan.strata.format.codec.EncodedChunk;
import org.alex_melan.strata.format.container.ChunkEntry;
import org.alex_melan.strata.format.container.ContainerOptions;
import org.alex_melan.strata.format.container.RegionContainer;

/**
 * Gives the chunks of {@code .strata} files the dense codec: the work of {@code strata recompress} and of
 * {@code strata convert --dense}.
 *
 * <p>The new form of each chunk (decoded again and compared by {@link ChunkCodec#encodeDense}) is appended to the
 * file, which then is compacted. So the old form stays in the file until the compaction, which writes a new file, forces
 * it to disk and puts it in the place of the old one: an interruption at any moment leaves a file that has every chunk,
 * and the next run compacts what the interrupted one could not. A region with a chunk that cannot be read is left as it
 * is, since it could not be compacted. Of a file that a crash has damaged a copy is kept in the quarantine, because the
 * compaction drops what cannot be read ({@link McaQuarantine#keepStrata}).
 */
final class Densifier implements AutoCloseable {

    /** Nothing is forced to disk chunk by chunk: until the compaction, which forces, the old records are there. */
    private static final ContainerOptions APPENDING = new ContainerOptions(false, 1024, 0.25, 262_144);

    /** A chunk that is being encoded. */
    private record Job(ChunkEntry entry, Future<Optional<EncodedChunk>> result) {}

    private final WorldContext ctx;
    private final ExecutorService pool;
    private final Map<Path, OptionalLong> seeds = new HashMap<>();
    private final McaQuarantine quarantine;
    /** A write has failed, most likely because the disk is full: trying the other regions would make that worse. */
    private boolean gaveUp;
    private int regions;
    private int compacted;
    private long chunks;
    private long unchanged;
    private long already;
    private long bytesBefore;
    private long bytesAfter;
    private long bytesFreed;

    /** @param command the name of the command, for the quarantine */
    Densifier(WorldContext ctx, int threads, String command) {
        this.ctx = ctx;
        this.quarantine = new McaQuarantine(ctx, command);
        this.pool = Executors.newFixedThreadPool(threads, task -> {
            Thread thread = new Thread(task, "strata-dense");
            thread.setDaemon(true);
            return thread;
        });
    }

    /** Recompresses the {@code .strata} file of a region of chunks, if it has one; problems are reported. */
    void region(RegionFiles region) {
        Path file = region.strataPath();
        if (gaveUp || region.storage().type() != StorageType.CHUNK || !Files.isRegularFile(file)) {
            return;
        }
        try {
            recompress(region, file);
        } catch (RegionFailure f) {
            ctx.reporter().errors(f.lines());
        } catch (IOException | RuntimeException e) {
            ctx.reporter().error(ctx.label(file) + ": not recompressed: " + Text.message(e));
        }
    }

    private void recompress(RegionFiles region, Path file) throws IOException {
        long before = Files.size(file);
        int replaced = 0;
        int kept = 0;
        int dense;
        boolean compact;
        try (RegionContainer container = RegionContainer.open(file, region.x(), region.z(), APPENDING)) {
            String damage = container.recoveryWarning().orElse(null);
            if (damage != null) {
                damage = damage.replace(String.valueOf(file), ctx.label(file));
                ctx.reporter().warningOnce(damage);
            } else if (before > container.fileBytes()) {
                damage = ctx.label(file) + ": the last " + (before - container.fileBytes())
                        + " bytes are what is left of records that were being written";
            }
            OptionalLong seed = seeds.computeIfAbsent(region.storage().dir(), dir -> WorldSeed.of(ctx.root(), dir));
            List<Job> jobs = new ArrayList<>();
            List<String> problems = new ArrayList<>();
            List<Integer> denseIndexes = new ArrayList<>();
            for (int index : container.presentIndexes().toArray()) {
                ChunkEntry entry = container.entry(index & 31, index >> 5).orElseThrow();
                if (entry.codec() == CodecId.DENSE) {
                    denseIndexes.add(index);
                    continue;
                }
                try {
                    EncodedChunk chunk = container.read(index & 31, index >> 5);
                    jobs.add(new Job(entry, pool.submit(() -> ChunkCodec.denser(chunk, ctx.dictionaries(), seed))));
                } catch (IOException e) {
                    problems.add(problem(file, index, e));
                }
            }
            Map<ChunkEntry, EncodedChunk> results = new LinkedHashMap<>();
            for (Job job : jobs) {
                try {
                    Optional<EncodedChunk> result = job.result().get();
                    result.ifPresent(chunk -> results.put(job.entry(), chunk));
                    kept += result.isPresent() ? 0 : 1;
                } catch (ExecutionException e) {
                    if (e.getCause() instanceof IllegalStateException bug) { // the chunk is fine, the codec is not
                        kept++;
                        ctx.reporter().warning(ctx.label(file) + " " + Text.chunk(job.entry().index())
                                + ": left as it is: " + bug.getMessage());
                        continue;
                    }
                    problems.add(problem(file, job.entry().index(), e.getCause()));
                } catch (InterruptedException e) {
                    throw new IOException("interrupted", e);
                }
            }
            // Also without a chunk to replace: an interrupted run may have left both forms of the chunks in the file.
            dense = denseIndexes.size();
            compact = !results.isEmpty() || dense > 0 && container.garbageBytes() > 0;
            if (compact) { // which copies them, so a damaged one must show before anything is written
                for (int index : denseIndexes) {
                    try {
                        container.read(index & 31, index >> 5);
                    } catch (IOException e) {
                        problems.add(problem(file, index, e));
                    }
                }
            }
            if (!problems.isEmpty()) {
                problems.add(ctx.label(file) + ": not recompressed because of that");
                ctx.reporter().errors(problems);
                return;
            }
            if (compact && damage != null) {
                quarantine.keepStrata(file, damage);
            }
            try {
                for (Map.Entry<ChunkEntry, EncodedChunk> result : results.entrySet()) {
                    ChunkEntry entry = result.getKey();
                    container.write(entry.index() & 31, entry.index() >> 5, result.getValue(), entry.timestamp());
                    replaced++;
                }
                if (compact) {
                    container.compact(index -> true); // a tombstone may hide a chunk of an .mca or an .mcc file
                }
            } catch (StrataFormatException e) {
                throw e; // a chunk proved damaged while it was copied, although it could be read a moment before
            } catch (IOException e) {
                gaveUp = true;
                throw new RegionFailure(ctx.label(file) + ": " + Text.message(e) + ". Every chunk is still there, but"
                        + (replaced == 0 ? " the file could not be compacted" : " the file is bigger than before ("
                                + Text.count(replaced) + " chunks are in it in both forms)") + ". No other region is recompressed; run 'strata-cli recompress' again when there is"
                        + " more room on the disk");
            }
        }
        already += dense;
        unchanged += kept;
        if (replaced > 0) {
            regions++;
            chunks += replaced;
            bytesBefore += before;
            bytesAfter += Files.size(file);
        } else if (compact) {
            compacted++;
            bytesFreed += before - Files.size(file);
        }
    }

    private String problem(Path file, int index, Throwable why) {
        return ctx.label(file) + " " + Text.chunk(index) + ": " + Text.chunkReason(why, file, index & 31, index >> 5);
    }

    void printSummary() {
        if (regions > 0) {
            ctx.out().println("Recompressed " + Text.count(chunks) + " chunks in " + Text.count(regions) + " regions: "
                    + Text.size(bytesBefore) + " -> " + Text.size(bytesAfter) + " ("
                    + Text.ratio(bytesBefore, bytesAfter) + ")");
        } else if (compacted == 0) {
            ctx.out().println("Nothing to recompress");
        }
        if (compacted > 0) {
            ctx.out().println("Compacted " + Text.count(compacted) + " regions that had the dense codec already: "
                    + Text.size(bytesFreed) + " freed");
        }
        if (already > 0) {
            ctx.out().println(Text.count(already) + " chunks already had the dense codec");
        }
        if (unchanged > 0) {
            ctx.out().println(Text.count(unchanged) + " chunks were left as they are: the dense codec cannot represent"
                    + " them or gains nothing");
        }
    }

    @Override
    public void close() {
        pool.shutdownNow();
    }
}
