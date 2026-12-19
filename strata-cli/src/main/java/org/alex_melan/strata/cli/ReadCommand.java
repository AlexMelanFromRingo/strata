package org.alex_melan.strata.cli;

import picocli.CommandLine.Option;

/**
 * A command that only reads: it opens every file of the world read-only (so it also works on read-only media and
 * without write permission, and cannot disturb a plugin that has the same files open) and creates nothing. It still
 * refuses a world that a server holds, because what a running server is writing may look damaged; {@code --allow-live}
 * reads it anyway, with a warning.
 */
abstract class ReadCommand extends WorldCommand {

    @Option(names = "--allow-live",
            description = "Read the world although a server is using it (its session.lock is held). The files are"
                    + " not changed, but a chunk that the server is writing right now may be reported as damaged.")
    boolean allowLive;

    @Override
    final boolean readOnly() {
        return true;
    }

    @Override
    final boolean allowLive() {
        return allowLive;
    }
}
