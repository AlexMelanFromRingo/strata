package org.alex_melan.strata.cli;

import java.io.PrintWriter;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Prints data errors as they are found and counts them; a command exits with 1 if there was any. Thread-safe. */
final class Reporter {

    /** More problems than this in one region are summarized: one rotten file must not bury the rest of the output. */
    private static final int MAX_LINES_PER_REGION = 20;

    private final PrintWriter err;
    private final Set<String> warned = new HashSet<>();
    private int errors;

    Reporter(PrintWriter err) {
        this.err = err;
    }

    synchronized void error(String message) {
        errors++;
        err.println("error: " + message);
    }

    /** The problems of one region, each already a full line ({@code <file> chunk (x,z): <reason>}). */
    synchronized void errors(List<String> lines) {
        for (int i = 0; i < Math.min(lines.size(), MAX_LINES_PER_REGION); i++) {
            error(lines.get(i));
        }
        if (lines.size() > MAX_LINES_PER_REGION) {
            errors += lines.size() - MAX_LINES_PER_REGION;
            err.println("error: ... and " + (lines.size() - MAX_LINES_PER_REGION) + " more problems in this region");
        }
    }

    synchronized void warning(String message) {
        err.println("warning: " + message);
    }

    /** A warning that several passes over the same file would repeat. */
    synchronized void warningOnce(String message) {
        if (warned.add(message)) {
            warning(message);
        }
    }

    /** A closing line of a failed run; it is not an error of its own. */
    synchronized void failure(String message) {
        err.println("FAILED: " + message);
    }

    synchronized boolean hasErrors() {
        return errors > 0;
    }

    synchronized int errorCount() {
        return errors;
    }
}
