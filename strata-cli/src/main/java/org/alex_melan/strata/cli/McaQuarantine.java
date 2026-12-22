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
import org.alex_melan.strata.format.FolderSync;
import org.jspecify.annotations.Nullable;

/**
 * {@code --quarantine-unreadable} of {@code convert} and {@code export} (controller ruling R28). An {@code .mca} whose
 * only problems are chunks that no server reads (the {@code .strata} covers them with a record or a tombstone), or
 * whose header is cut short while no {@code .mcc} file belongs to the region, would otherwise stop the region for good:
 * the plugin never deletes such a file, and the commands refuse to replace or delete it. With the option the file and
 * the region's {@code .mcc} files are first copied, forced to disk, into a folder of this run below
 * {@code <world>/strata/quarantine/} (keeping their path relative to the world, with a {@code .txt} that says why), and
 * the command goes on as if the unreadable data were not there. Nothing is deleted before the copy is complete.
 *
 * <p>Without any option, {@code export} and {@code convert} keep a copy here of a {@code .strata} from which a crash
 * took data ({@link #keepStrata}) and of an {@code .mca} whose header is damaged ({@link #keepDamagedHeader}), and
 * {@code salvage} one of every file it replaces ({@link #keepDamaged}).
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
        List<Path> sources = new ArrayList<>();
        sources.add(mca);
        sources.addAll(mccFiles);
        StringBuilder text = new StringBuilder("strata-cli " + command + " --quarantine-unreadable kept this copy of "
                + ctx.label(mca) + (mccFiles.isEmpty() ? "" : " and its .mcc files") + " before it was replaced or"
                + " deleted. No server reads the data below (the .strata holds newer versions of those chunks, or"
                + " nothing can be read at all), but it could not be read either:\n");
        reasons.forEach(r -> text.append("  ").append(r).append('\n'));
        String copies = copy(sources, text);
        ctx.out().println("info: " + ctx.label(mca) + ": holds data that cannot be read and that no server reads;"
                + " copied to " + copies + " (--quarantine-unreadable)");
    }

    /**
     * Copies an {@code .mca} whose header proved to be damaged, and the region's {@code .mcc} files, into this run's
     * quarantine folder, forced to disk, before the command deletes or replaces them, and prints an {@code info:} line.
     * Which data belongs to which chunk was partly guessed (ruling R24): with the copy, a wrong guess can be undone.
     *
     * @param warning what the header said, and where the chunks were found instead
     * @throws IOException if a copy cannot be completed; the caller must then leave the region as it is
     */
    void keepDamagedHeader(Path mca, List<Path> mccFiles, String warning) throws IOException {
        List<Path> sources = new ArrayList<>();
        sources.add(mca);
        sources.addAll(mccFiles);
        String copies = copy(sources, "strata-cli " + command + " kept this copy of " + ctx.label(mca)
                + (mccFiles.isEmpty() ? "" : " and its .mcc files") + " before it was replaced or deleted, because its"
                + " header is damaged. The chunks were taken from where they were found:\n  " + warning + "\n");
        ctx.out().println("info: " + ctx.label(mca) + ": its header is damaged; copied to " + copies
                + " before it goes");
    }

    /**
     * Copies a {@code .strata} that holds more than its readable records (what a crash left of others) into this run's
     * quarantine folder, forced to disk, before the command deletes or replaces it, and prints an {@code info:} line.
     *
     * @param dropped what the region container left out when it opened the file
     * @throws IOException if the copy cannot be completed; the caller must then keep the file
     */
    void keepStrata(Path strata, String dropped) throws IOException {
        String copy = copy(List.of(strata), "strata-cli " + command + " kept this copy of " + ctx.label(strata)
                + " before it was deleted or replaced. A crash or damage had left data in it that cannot be read; the"
                + " chunks were taken over in their last intact versions:\n  " + dropped + "\n");
        ctx.out().println("info: " + ctx.label(strata) + ": holds data that cannot be read, as a crash leaves it;"
                + " copied to " + copy + " before it goes");
    }

    /**
     * Copies a damaged {@code .strata} into this run's quarantine folder, forced to disk, before {@code salvage}
     * replaces it.
     *
     * @param report what is lost, line by line
     * @return the name of the copy for messages
     * @throws IOException if the copy cannot be completed; the caller must then keep the file
     */
    String keepDamaged(Path strata, List<String> report) throws IOException {
        StringBuilder text = new StringBuilder("strata-cli " + command + " kept this copy of " + ctx.label(strata)
                + " before it was replaced by a new file with the records of it that are intact."
                + (report.isEmpty() ? " Nothing is known to be lost.\n" : " What is not in the new file:\n"));
        report.forEach(line -> text.append("  ").append(line).append('\n'));
        return copy(List.of(strata), text);
    }

    /** Copies the files and writes the note next to the first; returns the names of the copies for a message. */
    private String copy(List<Path> sources, CharSequence text) throws IOException {
        Path dir = runDir();
        List<String> copies = new ArrayList<>();
        for (Path source : sources) {
            Path target = dir.resolve(ctx.label(source));
            Files.createDirectories(target.getParent());
            Files.copy(source, target); // never over an existing file
            Disk.force(target);
            copies.add(ctx.label(target));
            files++;
        }
        Path note = dir.resolve(ctx.label(sources.get(0)) + ".txt");
        Files.writeString(note, text, StandardCharsets.UTF_8);
        Disk.force(note);
        for (Path folder = note.getParent(); folder != null && folder.startsWith(ctx.root());
                folder = folder.getParent()) {
            FolderSync.force(folder); // each of them may be new
        }
        return String.join(", ", copies);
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
