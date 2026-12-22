package org.alex_melan.strata.cli;

import picocli.CommandLine;
import picocli.CommandLine.Command;

/**
 * The {@code strata} command line tool: converts worlds between vanilla {@code .mca} region files and Strata's
 * {@code .strata} files, and checks and measures the result. Exit codes: 0 success, 1 data errors (reported on
 * stderr, one line per problem, naming the file and chunk), 2 wrong arguments or a folder that is not a world.
 */
@Command(name = "strata", mixinStandardHelpOptions = true, versionProvider = StrataCli.Version.class,
        description = "Dense storage for Minecraft worlds.", subcommands = {
            ConvertCommand.class,
            RecompressCommand.class,
            ExportCommand.class,
            VerifyCommand.class,
            StatsCommand.class,
            SalvageCommand.class,
            RestoreQuarantineCommand.class,
            TrainDictCommand.class,
        })
public final class StrataCli {

    /** The version from the jar manifest ({@code Implementation-Version}), or "development" outside a jar. */
    static final class Version implements CommandLine.IVersionProvider {
        @Override
        public String[] getVersion() {
            String version = StrataCli.class.getPackage().getImplementationVersion();
            return new String[] {"strata-cli " + (version != null ? version : "(development build)")};
        }
    }

    private StrataCli() {}

    /** The tool with all its commands; a new instance each time, so tests can redirect its output. */
    public static CommandLine commandLine() {
        CommandLine cli = new CommandLine(new StrataCli());
        // Anything a command did not handle itself (an I/O failure of the disk, a bug): one line, exit code 1.
        cli.setExecutionExceptionHandler((exception, commandLine, parseResult) -> {
            commandLine.getErr().println("error: " + Text.message(exception));
            return WorldCommand.EXIT_DATA_ERRORS;
        });
        return cli;
    }

    public static void main(String[] args) {
        System.exit(commandLine().execute(args));
    }
}
