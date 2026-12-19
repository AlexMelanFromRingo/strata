package org.alex_melan.strata.cli;

import java.io.IOException;
import java.io.PrintWriter;
import java.nio.file.Path;
import java.util.Optional;
import java.util.concurrent.Callable;
import org.alex_melan.strata.cli.WorldScanner.NotAWorldException;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Parameters;
import picocli.CommandLine.Spec;

/**
 * A command that works on one world folder. Exit codes: 0 success, 1 data errors (some of them are reported and the
 * rest of the world is still processed), 2 wrong arguments or a path that is not a world.
 */
abstract class WorldCommand implements Callable<Integer> {

    static final int EXIT_OK = 0;
    static final int EXIT_DATA_ERRORS = 1;
    static final int EXIT_USAGE = 2;

    @Spec
    CommandSpec spec;

    @Parameters(index = "0", paramLabel = "<world>",
            description = "The world folder: the one that holds level.dat.")
    Path world;

    @Override
    public final Integer call() throws Exception {
        checkArguments(); // a ParameterException here is a usage error (exit code 2)
        PrintWriter out = spec.commandLine().getOut();
        PrintWriter err = spec.commandLine().getErr();
        try {
            WorldContext ctx;
            try {
                ctx = WorldContext.open(world, out, err);
            } catch (NotAWorldException e) {
                err.println("error: " + e.getMessage());
                return EXIT_USAGE;
            }
            if (changesFiles()) {
                Optional<String> inUse = ctx.inUse();
                if (inUse.isPresent()) {
                    err.println("error: " + inUse.get());
                    return EXIT_DATA_ERRORS;
                }
            }
            run(ctx);
            return ctx.reporter().hasErrors() ? EXIT_DATA_ERRORS : EXIT_OK;
        } finally {
            out.flush();
            err.flush();
        }
    }

    /** Validates the options beyond what picocli checks; throws {@link picocli.CommandLine.ParameterException}. */
    void checkArguments() {}

    /** Whether the command replaces or deletes files of the world (and so must not run under a server). */
    boolean changesFiles() {
        return false;
    }

    /** Does the work; reports data errors to {@code ctx.reporter()} instead of throwing, one region at a time. */
    abstract void run(WorldContext ctx) throws IOException;
}
