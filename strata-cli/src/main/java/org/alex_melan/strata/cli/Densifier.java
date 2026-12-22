package org.alex_melan.strata.cli;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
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
 * it to disk and puts it in the place of the old one: an interruption at any moment leaves a file that has every chunk.
 */
final class Densifier implements AutoCloseable {

    /** Nothing is forced to disk chunk by chunk: until the compaction, which forces, the old records are there. */
    private static final ContainerOptions APPENDING = new ContainerOptions(false, 1024, 0.25, 262_144);

    /** A chunk that is being encoded. */
    private record Job(ChunkEntry entry, Future<Optional<EncodedChunk>> result) {}

    private final WorldContext ctx;
    private final ExecutorService pool;
    private final Map<Path, OptionalLong> seeds = new HashMap<>();
    private int regions;
    private long chunks;
    private long unchanged;
    private long already;
    private long bytesBefore;
    private long bytesAfter;

    Densifier(WorldContext ctx, int threads) {
        this.ctx = ctx;
        this.pool = Executors.newFixedThreadPool(threads, task -> {
            Thread thread = new Thread(task, "strata-dense");
            thread.setDaemon(true);
            return thread;
        });
    }

    /** Recompresses the {@code .strata} file of a region of chunks, if it has one; problems are reported. */
    void region(RegionFiles region) {
        Path file = region.strataPath();
        if (region.storage().type() != StorageType.CHUNK || !Files.isRegularFile(file)) {
            return;
        }
        try {
            recompress(region, file);
        } catch (IOException | RuntimeException e) {
            ctx.reporter().error(ctx.label(file) + ": not recompressed: " + Text.message(e));
        }
    }

    private void recompress(RegionFiles region, Path file) throws IOException {
        long before = Files.size(file);
        int replaced = 0;
        try (RegionContainer container = RegionContainer.open(file, region.x(), region.z(), APPENDING)) {
            OptionalLong seed = seeds.computeIfAbsent(region.storage().dir(), dir -> WorldSeed.of(ctx.root(), dir));
            List<Job> jobs = new ArrayList<>();
            for (int index : container.presentIndexes().toArray()) {
                ChunkEntry entry = container.entry(index & 31, index >> 5).orElseThrow();
                if (entry.codec() == CodecId.DENSE) {
                    already++;
                    continue;
                }
                try {
                    EncodedChunk chunk = container.read(index & 31, index >> 5);
                    jobs.add(new Job(entry, pool.submit(() -> ChunkCodec.denser(chunk, ctx.dictionaries(), seed))));
                } catch (IOException e) {
                    unreadable(file, index, e);
                }
            }
            for (Job job : jobs) {
                int index = job.entry().index();
                Optional<EncodedChunk> dense;
                try {
                    dense = job.result().get();
                } catch (ExecutionException e) {
                    unreadable(file, index, e.getCause());
                    continue;
                } catch (InterruptedException e) {
                    throw new IOException("interrupted", e);
                }
                if (dense.isPresent()) {
                    container.write(index & 31, index >> 5, dense.get(), job.entry().timestamp());
                    replaced++;
                } else {
                    unchanged++;
                }
            }
            if (replaced > 0) {
                container.compact(index -> true); // a tombstone may hide a chunk of an .mca or an .mcc file
            }
        }
        if (replaced > 0) {
            regions++;
            chunks += replaced;
            bytesBefore += before;
            bytesAfter += Files.size(file);
        }
    }

    private void unreadable(Path file, int index, Throwable why) {
        ctx.reporter().error(ctx.label(file) + " " + Text.chunk(index) + ": left as it is: "
                + Text.chunkReason(why, file, index & 31, index >> 5));
    }

    void printSummary() {
        if (regions > 0) {
            ctx.out().println("Recompressed " + Text.count(chunks) + " chunks in " + Text.count(regions) + " regions: "
                    + Text.size(bytesBefore) + " -> " + Text.size(bytesAfter) + " ("
                    + Text.ratio(bytesBefore, bytesAfter) + ")");
        } else {
            ctx.out().println("Nothing to recompress");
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
