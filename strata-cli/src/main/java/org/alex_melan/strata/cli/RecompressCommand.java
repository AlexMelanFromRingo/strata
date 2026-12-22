package org.alex_melan.strata.cli;

import java.io.IOException;
import org.alex_melan.strata.cli.WorldScanner.RegionFiles;
import org.alex_melan.strata.cli.WorldScanner.StorageDir;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParameterException;

/**
 * {@code strata recompress <world>}: gives every chunk in the world's {@code .strata} files the dense codec, as the
 * plugin does in the background with chunks that nobody has changed for a while. See {@link Densifier}.
 */
@Command(name = "recompress", mixinStandardHelpOptions = true, sortOptions = false,
        description = "Stores the chunks in the .strata files of a world much more densely (the server must be"
                + " stopped).",
        footer = {"",
                "Such chunks take a quarter to a third of the space, and a millisecond or two more to load. Every chunk is"
                        + " decoded again and compared before it replaces the old one. The command can be interrupted"
                        + " and run again. Regions that are still .mca files are not touched: see convert --dense."})
final class RecompressCommand extends WorldCommand {

    @Option(names = "--threads", paramLabel = "<n>",
            description = "How many chunks to work on at a time (default: the number of processors).")
    int threads = Runtime.getRuntime().availableProcessors();

    @Override
    void checkArguments() {
        requireThreads(this, threads);
    }

    static void requireThreads(WorldCommand command, int threads) {
        if (threads < 1 || threads > 1024) {
            throw new ParameterException(
                    command.spec.commandLine(), "--threads must be between 1 and 1024, not " + threads);
        }
    }

    @Override
    void run(WorldContext ctx) {
        ctx.removeTemporaryFiles();
        try (Densifier densifier = new Densifier(ctx, threads, "recompress")) {
            for (StorageDir storage : ctx.storageDirs()) {
                try {
                    for (RegionFiles region : WorldScanner.regions(storage)) {
                        densifier.region(region);
                    }
                } catch (IOException e) {
                    ctx.reporter().error(ctx.label(storage.dir()) + ": cannot list the folder: " + Text.message(e));
                }
            }
            densifier.printSummary();
        }
    }
}
