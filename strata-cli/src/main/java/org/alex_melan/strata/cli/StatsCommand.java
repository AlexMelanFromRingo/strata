package org.alex_melan.strata.cli;

import java.io.IOException;
import java.io.PrintWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.alex_melan.strata.cli.WorldScanner.RegionFiles;
import org.alex_melan.strata.cli.WorldScanner.StorageDir;
import org.alex_melan.strata.format.StorageType;
import org.alex_melan.strata.format.anvil.AnvilRegionReader;
import org.alex_melan.strata.format.codec.CodecId;
import org.alex_melan.strata.format.container.ChunkEntry;
import org.jspecify.annotations.Nullable;
import picocli.CommandLine.Command;

/**
 * {@code strata stats <world>}: per storage type, how many regions and chunks there are, how many bytes the
 * {@code .mca}/{@code .mcc} files and the {@code .strata} files take, and which codecs the {@code .strata} chunks
 * use. The ratio compares the two formats where a region has both (after {@code convert --keep-original}).
 */
@Command(name = "stats", mixinStandardHelpOptions = true, sortOptions = false,
        description = "Prints sizes and codec usage per storage type (region, entities, poi).")
final class StatsCommand extends ReadCommand {

    private static final class Totals {
        int regions;
        long chunks;
        long mcaBytes;
        long strataBytes;
        /** Bytes of both formats, for the regions that have both: the like-for-like comparison. */
        long pairedMcaBytes;
        long pairedStrataBytes;
        final Map<String, Long> codecs = new TreeMap<>();
    }

    @Override
    void run(WorldContext ctx) {
        Map<StorageType, Totals> byType = new EnumMap<>(StorageType.class);
        for (StorageDir storage : ctx.storageDirs()) {
            List<RegionFiles> regions;
            try {
                regions = WorldScanner.regions(storage);
            } catch (IOException e) {
                ctx.reporter().error(ctx.label(storage.dir()) + ": cannot list the folder: " + Text.message(e));
                continue;
            }
            Totals totals = byType.computeIfAbsent(storage.type(), t -> new Totals());
            for (RegionFiles region : regions) {
                collect(ctx, region, totals);
            }
        }
        print(ctx.out(), byType);
    }

    private static void collect(WorldContext ctx, RegionFiles region, Totals totals) {
        Path mca = region.mca();
        Path strata = region.strata();
        long mcaBytes = 0;
        long strataBytes = 0;
        long mcaChunks = -1;
        long strataChunks = -1;
        Path readable = mca; // the .strata is counted even if nothing can be said about the .mca
        try {
            if (mca != null) {
                mcaBytes = FileStates.of(mca, ctx.externalFiles(mca)).totalBytes();
                try (AnvilRegionReader reader = ctx.openMca(mca)) {
                    mcaChunks = reader.presentIndexes().count();
                }
            }
        } catch (IOException | RuntimeException e) {
            readable = null;
            ctx.reporter().error(ctx.label(mca) + ": " + Text.chunkReason(e, mca, 0, 0));
        }
        try {
            if (strata != null) {
                strataBytes = Files.size(strata);
                strataChunks = countStrata(ctx, region, readable, strata, totals);
            }
        } catch (IOException | RuntimeException e) {
            ctx.reporter().error(ctx.label(strata) + ": " + Text.message(e));
        }
        totals.regions++;
        totals.mcaBytes += mcaBytes;
        totals.strataBytes += strataBytes;
        totals.chunks += strataChunks >= 0 ? strataChunks : Math.max(mcaChunks, 0);
        if (mca != null && strata != null) {
            totals.pairedMcaBytes += mcaBytes;
            totals.pairedStrataBytes += strataBytes;
        }
    }

    /**
     * Counts the chunks of the region and tallies the codecs of the {@code .strata} records. With an {@code .mca} too,
     * the chunks are those of the merged region (see {@link MergedRegion}): the records, plus the chunks that only the
     * {@code .mca} has. The codecs are tallied only if the whole region could be counted.
     */
    private static long countStrata(WorldContext ctx, RegionFiles region, @Nullable Path mca, Path strata,
            Totals totals) throws IOException {
        try (MergedRegion view = MergedRegion.open(ctx, mca, strata, region.x(), region.z())) {
            int[] chunks = view.chunkIndexes();
            for (int index : chunks) {
                ChunkEntry entry = view.strataEntry(index);
                if (entry != null) {
                    totals.codecs.merge(codecName(entry), 1L, Long::sum);
                }
            }
            return chunks.length;
        }
    }

    private static String codecName(ChunkEntry entry) {
        if (entry.corrupted() || entry.codec() == null) {
            return "corrupted";
        }
        String name = entry.codec().name().toLowerCase(java.util.Locale.ROOT);
        return entry.codec() == CodecId.ZSTD && entry.dictId() != 0 ? name + "+dict" : name;
    }

    private static void print(PrintWriter out, Map<StorageType, Totals> byType) {
        out.printf("%-9s %7s %10s %17s %15s %8s  %s%n", "type", "regions", "chunks", ".mca+.mcc bytes",
                ".strata bytes", "ratio", "codecs");
        Totals sum = new Totals();
        byType.forEach((type, t) -> {
            printRow(out, type.dirName(), t);
            sum.regions += t.regions;
            sum.chunks += t.chunks;
            sum.mcaBytes += t.mcaBytes;
            sum.strataBytes += t.strataBytes;
            sum.pairedMcaBytes += t.pairedMcaBytes;
            sum.pairedStrataBytes += t.pairedStrataBytes;
            t.codecs.forEach((codec, n) -> sum.codecs.merge(codec, n, Long::sum));
        });
        if (byType.size() > 1) {
            printRow(out, "total", sum);
        }
        out.println();
        out.println("ratio = (.mca + .mcc bytes) / (.strata bytes), over the regions that exist in both formats;"
                + " \"-\" if there are none. A region that the plugin is migrating has both formats but not the"
                + " same chunks in them.");
    }

    private static void printRow(PrintWriter out, String name, Totals t) {
        StringBuilder codecs = new StringBuilder();
        t.codecs.forEach((codec, n) -> codecs.append(codecs.isEmpty() ? "" : " ").append(codec).append('=').append(n));
        out.printf("%-9s %7s %10s %17s %15s %8s  %s%n", name, Text.count(t.regions), Text.count(t.chunks),
                Text.count(t.mcaBytes), Text.count(t.strataBytes), Text.ratio(t.pairedMcaBytes, t.pairedStrataBytes),
                codecs.isEmpty() ? "-" : codecs);
    }
}
