package org.alex_melan.strata.cli;

import java.io.IOException;
import java.io.PrintWriter;
import java.nio.file.Path;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.function.Consumer;
import org.alex_melan.strata.cli.WorldScanner.NotAWorldException;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Parameters;
import picocli.CommandLine.Spec;

/**
 * A command that works on one world folder. Exit codes: 0 success, 1 data errors (some of them are reported and the
 * rest of the world is still processed) or a world that a server is using, 2 wrong arguments or a path that is not a
 * world.
 *
 * <p>Every command looks at {@code session.lock} first: Minecraft keeps it locked while a server runs, and a world
 * under a server is neither converted nor exported nor given a dictionary. A command that changes the world keeps
 * {@code session.lock} locked itself until it is done, so that no server can start on the world in the middle of the
 * run. Only the read-only commands ({@link ReadCommand}) can be told to go on with {@code --allow-live}.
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

    /** For tests: sees the context of the run before anything is done. */
    Consumer<WorldContext> opened = ctx -> {};

    @Override
    public final Integer call() throws Exception {
        checkArguments(); // a ParameterException here is a usage error (exit code 2)
        PrintWriter out = spec.commandLine().getOut();
        PrintWriter err = spec.commandLine().getErr();
        try {
            WorldContext ctx;
            try {
                ctx = WorldContext.open(worldRoot(), out, err);
            } catch (NotAWorldException e) {
                err.println("error: " + e.getMessage());
                return EXIT_USAGE;
            }
            opened.accept(ctx);
            if (!readOnly()) {
                AutoCloseable lock;
                try {
                    lock = ctx.lockForChanges();
                } catch (WorldContext.InUseException e) {
                    err.println("error: " + e.getMessage() + " (stop the server first)");
                    return EXIT_DATA_ERRORS;
                }
                try (lock) {
                    return runAndRate(ctx);
                }
            }
            Optional<String> inUse = ctx.inUse();
            if (inUse.isPresent()) {
                if (!allowLive()) {
                    err.println("error: " + inUse.get() + " (stop the server first"
                            + (this instanceof ReadCommand ? ", or use --allow-live to read it anyway)" : ")"));
                    return EXIT_DATA_ERRORS;
                }
                err.println("warning: " + inUse.get() + "; reading anyway (--allow-live). Nothing is changed, but a"
                        + " chunk that the server is writing right now may be reported as damaged");
            }
            return runAndRate(ctx);
        } finally {
            out.flush();
            err.flush();
        }
    }

    private int runAndRate(WorldContext ctx) throws IOException {
        ctx.reportUnreadableFolders();
        try {
            run(ctx);
        } catch (NotAWorldException e) { // the argument turned out to be nothing the command can work on
            spec.commandLine().getErr().println("error: " + e.getMessage());
            return EXIT_USAGE;
        }
        return ctx.reporter().hasErrors() ? EXIT_DATA_ERRORS : EXIT_OK;
    }

    /** The world folder; for a command that takes something else in its place. */
    Path worldRoot() throws NotAWorldException {
        return world;
    }

    /** Validates the options beyond what picocli checks; throws {@link picocli.CommandLine.ParameterException}. */
    void checkArguments() {}

    /**
     * Whether the command opens every file of the world read-only (and writes nothing, not even a dictionary). Any
     * other command changes files and refuses to run while a server holds the world. A read-only command refuses too,
     * unless {@link #allowLive()}.
     */
    boolean readOnly() {
        return false;
    }

    /** Whether the user asked to read a world that a server is using; only read-only commands can be asked. */
    boolean allowLive() {
        return false;
    }

    /** Does the work; reports data errors to {@code ctx.reporter()} instead of throwing, one region at a time. */
    abstract void run(WorldContext ctx) throws IOException;
}
