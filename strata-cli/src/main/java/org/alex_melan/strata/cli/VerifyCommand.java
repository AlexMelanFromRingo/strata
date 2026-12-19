package org.alex_melan.strata.cli;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.alex_melan.strata.cli.WorldScanner.RegionFiles;
import org.alex_melan.strata.cli.WorldScanner.StorageDir;
import org.alex_melan.strata.format.StrataFormatException;
import org.alex_melan.strata.format.codec.ChunkCodec;
import org.alex_melan.strata.format.container.ChunkEntry;
import org.alex_melan.strata.format.container.RegionContainer;
import picocli.CommandLine.Command;

/**
 * {@code strata verify <world>}: decodes every chunk of every {@code .strata} file (all storage folders) and reports
 * the corrupted and the undecodable ones, naming the file and the chunk. Where a region still has its {@code .mca}
 * too (a conversion that was interrupted or run with {@code --keep-original}), the two are compared chunk by chunk,
 * as {@code convert} does before it deletes an original. Regions that exist only as {@code .mca} are not looked at.
 * Every file is opened read-only: nothing is created, repaired, truncated or deleted (not even a leftover temporary
 * file), so the command also works on read-only media.
 */
@Command(name = "verify", mixinStandardHelpOptions = true, sortOptions = false,
        description = "Checks that every chunk in the .strata files can be read back (and matches its .mca, if any).")
final class VerifyCommand extends ReadCommand {

    private int regions;
    private int chunks;
    private int notConverted;
    private int bad;

    @Override
    void run(WorldContext ctx) {
        for (StorageDir storage : ctx.storageDirs()) {
            List<RegionFiles> files;
            try {
                files = WorldScanner.regions(storage);
            } catch (IOException e) {
                ctx.reporter().error(ctx.label(storage.dir()) + ": cannot list the folder: " + Text.message(e));
                continue;
            }
            for (RegionFiles region : files) {
                verifyRegion(ctx, region);
            }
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

    private void verifyRegion(WorldContext ctx, RegionFiles region) {
        Path strata = region.strata();
        if (strata == null) {
            notConverted++;
            return;
        }
        try {
            List<String> problems = new ArrayList<>();
            int verified;
            if (region.mca() != null) {
                problems.addAll(RegionComparer.compare(
                        ctx, region.mca(), strata, region.x(), region.z(), ctx.label(strata)));
                verified = problems.isEmpty() ? countChunks(strata, region) : 0;
            } else {
                verified = decodeAll(ctx, region, strata, problems);
            }
            if (problems.isEmpty()) {
                regions++;
                chunks += verified;
            } else {
                bad++;
                ctx.reporter().errors(problems);
            }
        } catch (IOException | RuntimeException e) {
            bad++;
            ctx.reporter().error(ctx.label(strata) + ": " + Text.message(e));
        }
    }

    private static int countChunks(Path strata, RegionFiles region) throws IOException {
        try (RegionContainer container =
                RegionContainer.openReadOnly(strata, region.x(), region.z())) {
            return (int) container.presentIndexes().count();
        }
    }

    /** Reads and decodes every live record; each failure is added to {@code problems}. */
    private static int decodeAll(WorldContext ctx, RegionFiles region, Path strata, List<String> problems)
            throws IOException {
        String label = ctx.label(strata);
        RegionContainer container;
        try {
            container = RegionContainer.openReadOnly(strata, region.x(), region.z());
        } catch (StrataFormatException e) {
            problems.add(label + ": " + Text.chunkReason(e, strata, 0, 0));
            return 0;
        }
        try (container) {
            int verified = 0;
            for (int index : container.presentIndexes().toArray()) {
                int x = index & 31;
                int z = index >> 5;
                ChunkEntry entry = container.entry(x, z).orElseThrow();
                if (entry.corrupted()) {
                    problems.add(label + " " + Text.chunk(index) + ": corrupted record (the chunk cannot be read)");
                    continue;
                }
                try {
                    ChunkCodec.decode(container.read(x, z), ctx.dictionaries());
                    verified++;
                } catch (StrataFormatException e) {
                    problems.add(label + " " + Text.chunk(index) + ": " + Text.chunkReason(e, strata, x, z));
                }
            }
            return verified;
        }
    }
}
