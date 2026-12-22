package org.alex_melan.strata.cli;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Path;
import java.util.function.Consumer;
import picocli.CommandLine;

/** One run of the CLI in this JVM: its exit code and what it printed. */
record CliRun(int exit, String out, String err) {

    static CliRun of(Object... args) {
        return with(cli -> {}, args);
    }

    /** Runs the CLI after {@code setup}, which can reach the test seams of its commands. */
    static CliRun with(Consumer<CommandLine> setup, Object... args) {
        StringWriter stdout = new StringWriter();
        StringWriter stderr = new StringWriter();
        CommandLine cli = StrataCli.commandLine();
        setup.accept(cli);
        cli.setOut(new PrintWriter(stdout, true));
        cli.setErr(new PrintWriter(stderr, true));
        String[] arguments = new String[args.length];
        for (int i = 0; i < args.length; i++) {
            arguments[i] = args[i] instanceof Path path ? path.toString() : String.valueOf(args[i]);
        }
        int exit = cli.execute(arguments);
        return new CliRun(exit, stdout.toString(), stderr.toString());
    }

    /** The command object of a subcommand, for its test seams. */
    static <T> T command(CommandLine cli, String name, Class<T> type) {
        return type.cast(cli.getSubcommands().get(name).getCommand());
    }

    /** Both streams, for assertion descriptions. */
    String all() {
        return "exit code " + exit + "\n" + out + err;
    }
}
