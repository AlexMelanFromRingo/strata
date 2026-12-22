package org.alex_melan.strata.cli;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * {@code --quarantine-unreadable} of {@code convert} and {@code export} (controller ruling R28). An {@code .mca} whose
 * only problems are chunks that no server reads (the {@code .strata} covers them with a record or a tombstone), or
 * whose header is cut short while no {@code .mcc} file belongs to the region, would otherwise stop the region for good:
 * the plugin never deletes such a file, and the commands refuse to replace or delete it. With the option the file and
 * the region's {@code .mcc} files are first copied, forced to disk, into a folder of this run below
 * {@code <world>/strata/quarantine/} (keeping their path relative to the world, with a {@code .txt} that says why), and
 * the command goes on as if the unreadable data were not there. Nothing is deleted before the copy is complete.
 */
final class McaQuarantine {

    /** What refusals and warnings say about the option. */
    static final String HINT = "run the command with --quarantine-unreadable to keep a copy of the old file in"
            + " strata/quarantine/ and go on without it";

    /** The header of an Anvil file, which a reader needs whole. */
    private static final long HEADER_BYTES = 8192;

    private final WorldContext ctx;
    private final String command;
    private @Nullable Path runDir;
    private int files;

    McaQuarantine(WorldContext ctx, String command) {
        this.ctx = ctx;
        this.command = command;
    }

    /**
     * Whether {@code mca} has a header that is cut short (more than 0, fewer than 8192 bytes) and the region has no
     * {@code .mcc} file: then nothing in it can be read, and nothing else depends on it.
     */
    static boolean truncatedWithoutMcc(Path mca, FileStates states) throws IOException {
        long size = Files.size(mca);
        return size > 0 && size < HEADER_BYTES && states.externals().isEmpty();
    }

    /** The reason a truncated header cannot be read, for reports. */
    static String truncatedReason(Path mca) throws IOException {
        return "the region header is cut short (" + Files.size(mca) + " of " + HEADER_BYTES + " bytes), so no chunk of"
                + " it can be read";
    }

    /**
     * Copies {@code mca} and {@code mccFiles} into this run's quarantine folder, each forced to disk, with a
     * {@code <name>.txt} next to the {@code .mca} that lists {@code reasons}, and prints an {@code info:} line.
     *
     * @throws IOException if a copy cannot be completed; the caller must then leave the region as it is
     */
    void keep(Path mca, List<Path> mccFiles, List<String> reasons) throws IOException {
        Path dir = runDir();
        List<Path> sources = new ArrayList<>();
        sources.add(mca);
        sources.addAll(mccFiles);
        List<String> copies = new ArrayList<>();
        for (Path source : sources) {
            Path target = dir.resolve(ctx.label(source));
            Files.createDirectories(target.getParent());
            Files.copy(source, target); // never over an existing file
            Disk.force(target);
            Disk.syncDirectory(target.getParent());
            copies.add(ctx.label(target));
            files++;
        }
        Path note = dir.resolve(ctx.label(mca) + ".txt");
        StringBuilder text = new StringBuilder("strata-cli " + command + " --quarantine-unreadable kept this copy of "
                + ctx.label(mca) + (mccFiles.isEmpty() ? "" : " and its .mcc files") + " before it was replaced or"
                + " deleted. No server reads the data below (the .strata holds newer versions of those chunks, or"
                + " nothing can be read at all), but it could not be read either:\n");
        reasons.forEach(r -> text.append("  ").append(r).append('\n'));
        Files.writeString(note, text, StandardCharsets.UTF_8);
        Disk.force(note);
        Disk.syncDirectory(note.getParent());
        ctx.out().println("info: " + ctx.label(mca) + ": holds data that cannot be read and that no server reads;"
                + " copied to " + String.join(", ", copies) + " (--quarantine-unreadable)");
    }

    /** How many files this run copied. */
    int files() {
        return files;
    }

    /** The folder of this run, created on first use, e.g. {@code strata/quarantine/export-20261222-130501}. */
    String label() {
        return runDir == null ? "strata/quarantine" : ctx.label(runDir);
    }

    private Path runDir() throws IOException {
        Path dir = runDir;
        if (dir != null) {
            return dir;
        }
        Path parent = ctx.root().resolve("strata").resolve("quarantine");
        Files.createDirectories(parent);
        String base = command + "-" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));
        for (int n = 1; ; n++) {
            Path candidate = parent.resolve(n == 1 ? base : base + "-" + n);
            try {
                Files.createDirectory(candidate);
                runDir = candidate;
                return candidate;
            } catch (FileAlreadyExistsException taken) {
                // a run of the same second: next name
            }
        }
    }
}
