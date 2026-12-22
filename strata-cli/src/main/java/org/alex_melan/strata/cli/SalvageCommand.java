package org.alex_melan.strata.cli;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Consumer;
import org.alex_melan.strata.cli.WorldScanner.NotAWorldException;
import org.alex_melan.strata.cli.WorldScanner.RegionFiles;
import org.alex_melan.strata.cli.WorldScanner.StorageDir;
import org.alex_melan.strata.format.FolderSync;
import org.alex_melan.strata.format.StrataFormatException;
import org.alex_melan.strata.format.anvil.AnvilRegionReader;
import org.alex_melan.strata.format.anvil.RegionCoords;
import org.alex_melan.strata.format.anvil.RegionFileNames;
import org.alex_melan.strata.format.container.ChunkEntry;
import org.alex_melan.strata.format.container.RegionContainer;
import org.alex_melan.strata.format.container.RegionSalvage;
import org.alex_melan.strata.format.container.RegionSalvage.Outcome;
import org.alex_melan.strata.format.container.RegionSalvage.Slot;
import org.jspecify.annotations.Nullable;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

/**
 * {@code strata salvage <world>|<region file>}: rescues what is intact in damaged {@code .strata} files (controller
 * ruling R23).
 *
 * <p>A region file with damage among records that were on disk may refuse to open: the plugin then neither reads nor
 * saves any chunk of it, because going on might hide the loss of one. This command works on such files: every one of
 * the world, or the one that is named (that one also if it opens, but a chunk of it cannot be read). It says for every
 * chunk whose newest version is damaged whether an older one is left ({@link RegionSalvage}), and which damage nobody
 * can assign to a chunk. With {@code --apply} it then
 *
 * <ol>
 *   <li>copies the damaged file to a folder of this run below {@code <world>/strata/quarantine/}, with a {@code .txt}
 *       that repeats the report, and forces it to disk;
 *   <li>writes the intact records to {@code r.<x>.<z>.strata.salvage.tmp}, forces it to disk and compares it with the
 *       damaged file;
 *   <li>puts it in the place of the damaged file in one step.
 * </ol>
 *
 * <p>Whatever fails or interrupts the command, the region file is either the damaged or the complete new one. Without
 * {@code --apply} every file is only read. The exit code is 1 if anything is lost, rolled back or uncertain, too.
 */
@Command(name = "salvage", mixinStandardHelpOptions = true, sortOptions = false,
        customSynopsis = "strata salvage [--apply] (<world> | <region file>)",
        description = "Rescues the intact chunks of .strata files that do not open any more: all of a world, or, if"
                + " a region file (r.<x>.<z>.strata in its place in the world) is given instead of the world, that"
                + " one. Only reports what can be rescued, unless --apply is given.")
final class SalvageCommand extends WorldCommand {

    static final String TMP_SUFFIX = ".salvage.tmp";

    @Option(names = "--apply",
            description = "Replace the damaged files; a copy of each is kept in strata/quarantine/.")
    boolean apply;

    /** For tests: called with the finished new file right before it replaces the damaged one. */
    Consumer<Path> beforeReplace = tmp -> {};

    /** For tests: how the replaced file's folder is forced to disk. */
    Disk.FileSync folderSync = FolderSync::force;

    private @Nullable McaQuarantine quarantine;
    private int damaged;
    private int salvageable;
    private int replaced;

    @Override
    boolean readOnly() {
        return !apply;
    }

    /** The world of a region file is the nearest folder above it that has a {@code level.dat}. */
    @Override
    Path worldRoot() throws NotAWorldException {
        if (!Files.isRegularFile(world)) {
            return world;
        }
        Path file = world.toAbsolutePath().normalize();
        for (Path dir = file.getParent(); dir != null; dir = dir.getParent()) {
            if (Files.isRegularFile(dir.resolve("level.dat"))) {
                return dir;
            }
        }
        throw new NotAWorldException("not in a world folder (none above it has a level.dat): " + file);
    }

    @Override
    void run(WorldContext ctx) throws IOException {
        if (Files.isRegularFile(world)) {
            RegionFiles region = regionOf(ctx);
            prepare(ctx);
            examine(ctx, region, Objects.requireNonNull(region.strata()), true);
        } else {
            prepare(ctx);
            examineWorld(ctx);
        }
        summarize(ctx);
    }

    private void prepare(WorldContext ctx) {
        if (apply) {
            quarantine = new McaQuarantine(ctx, "salvage");
            ctx.removeTemporaryFiles();
        }
    }

    /** The region that the named file holds, if it is in a place where a server looks for it. */
    private RegionFiles regionOf(WorldContext ctx) throws IOException {
        Path file = world.toAbsolutePath().normalize();
        RegionCoords coords = RegionFileNames.parse(String.valueOf(file.getFileName()), "strata").orElse(null);
        if (coords == null) {
            throw new NotAWorldException("not a region file of Strata (r.<x>.<z>.strata): " + file);
        }
        for (StorageDir storage : ctx.storageDirs()) {
            if (Files.isSameFile(storage.dir(), Objects.requireNonNull(file.getParent()))) {
                Path mca = storage.dir().resolve(RegionFileNames.name(coords.x(), coords.z(), "mca"));
                return new RegionFiles(storage, coords.x(), coords.z(), Disk.isFile(mca) ? mca : null, file);
            }
        }
        throw new NotAWorldException("not in a region, entities or poi folder of the world " + ctx.root() + ": "
                + file);
    }

    private void examineWorld(WorldContext ctx) {
        for (StorageDir storage : ctx.storageDirs()) {
            List<RegionFiles> regions;
            try {
                regions = WorldScanner.regions(storage);
            } catch (IOException e) {
                ctx.reporter().error(ctx.label(storage.dir()) + ": cannot list the folder: " + Text.message(e));
                continue;
            }
            for (RegionFiles region : regions) {
                if (region.strata() != null) {
                    examine(ctx, region, region.strata(), false);
                }
            }
        }
    }

    /** What opening a region file comes to: why it does not open, or else what is wrong with it. */
    private record Opened(@Nullable String refusal, @Nullable String warning) {}

    private static Opened open(Path strata, RegionFiles region) throws IOException {
        try (RegionContainer container = RegionContainer.openReadOnly(strata, region.x(), region.z())) {
            Optional<String> warning = container.recoveryWarning();
            for (int index = 0; index < 1024 && warning.isEmpty(); index++) {
                try {
                    container.read(index & 31, index >> 5);
                } catch (StrataFormatException e) {
                    warning = Optional.of(Text.message(e));
                }
            }
            return new Opened(null, warning.map(w -> w.replace(strata + ": ", "")).orElse(null));
        } catch (StrataFormatException e) {
            return new Opened(Text.message(e).replace(strata + ": ", ""), null);
        }
    }

    /** One region; {@code named} if the user named its file, which is then salvaged even if it opens. */
    private void examine(WorldContext ctx, RegionFiles region, Path strata, boolean named) {
        String label = ctx.label(strata);
        try {
            Opened opened = open(strata, region);
            if (opened.refusal() == null && !named) {
                if (opened.warning() != null) {
                    ctx.reporter().warning(label + ": opens, so it was left as it is, but it is damaged: "
                            + opened.warning() + " (name this file instead of the world to salvage it)");
                }
                return;
            }
            if (opened.refusal() != null) {
                ctx.out().println(label + ": does not open: " + opened.refusal());
            } else if (opened.warning() != null) {
                ctx.out().println(label + ": opens, but is damaged: " + opened.warning());
            }
            String stamp = Disk.stamp(strata);
            RegionSalvage salvage;
            try {
                salvage = RegionSalvage.examine(strata, region.x(), region.z());
            } catch (StrataFormatException e) {
                if (opened.refusal() == null) {
                    ctx.out().println(label + ": there is nothing to salvage: it holds no record");
                    return;
                }
                damaged++;
                ctx.reporter().error(label + ": cannot be salvaged, nothing was changed: "
                        + Text.message(e).replace(strata + ": ", "") + ". If the file really is damaged, restore it"
                        + " from a backup");
                return;
            }
            if (opened.refusal() == null && opened.warning() == null && salvage.complete()) {
                ctx.out().println(label + ": intact, there is nothing to salvage");
                return;
            }
            damaged++;
            List<String> losses = losses(ctx, region, label, salvage);
            report(ctx, label, salvage, losses);
            if (salvage.slots().stream().allMatch(s -> s.kept() == null)) {
                ctx.reporter().error(label + ": no chunk of it is intact, nothing was changed. Restore it from a"
                        + " backup");
                return;
            }
            salvageable++;
            if (apply) {
                replace(ctx, region, strata, stamp, salvage, losses);
                replaced++;
            }
        } catch (IOException | RuntimeException e) {
            ctx.reporter().error(label + ": " + Text.message(e));
        }
    }

    // ---- the report ------------------------------------------------------------------------------------------------

    private static void report(WorldContext ctx, String label, RegionSalvage salvage, List<String> losses) {
        List<Slot> slots = salvage.slots();
        long intact = slots.stream()
                .filter(s -> s.outcome() == Outcome.INTACT && !Objects.requireNonNull(s.kept()).tombstone()).count();
        long rolledBack = slots.stream().filter(s -> s.outcome() == Outcome.ROLLED_BACK).count();
        long lost = slots.stream().filter(s -> s.outcome() == Outcome.LOST).count();
        salvage.notes().forEach(note -> ctx.reporter().warning(label + ": " + note));
        ctx.out().println(label + ": " + Text.count(intact) + " of its chunks are intact, " + Text.count(rolledBack)
                + " are left in an older version, " + Text.count(lost) + " are lost"
                + (losses.isEmpty() ? "; nothing is lost" : ""));
        losses.forEach(ctx.reporter()::error); // all of them: what is not named here is lost silently
    }

    /**
     * One line for every chunk whose newest version is damaged, for all damage that belongs to no known chunk, and for
     * an end that is missing.
     */
    private static List<String> losses(WorldContext ctx, RegionFiles region, String label, RegionSalvage salvage) {
        List<String> lines = new ArrayList<>();
        for (Slot slot : salvage.slots()) {
            ChunkEntry kept = slot.kept();
            String where = label + " " + Text.chunk(slot.index()) + ": ";
            switch (slot.outcome()) {
                case INTACT -> { }
                case ROLLED_BACK -> lines.add(where + "ROLLED BACK to the version of "
                        + Instant.ofEpochSecond(Integer.toUnsignedLong(Objects.requireNonNull(kept).timestamp()))
                        + ": " + slot.damage());
                case LOST -> lines.add(where + "LOST: " + slot.damage() + (kept != null
                        ? "; before that it was deleted, so a server generates it anew"
                        : "; no older version is intact, " + withoutRecord(ctx, region, slot.index())));
            }
        }
        String elsewhere = region.mca() != null ? "; one that is missing is read from the .mca, if that has it" : "";
        for (RegionSalvage.Unidentified damage : salvage.unidentified()) {
            lines.add(label + ": " + Text.count(damage.bytes()) + " damaged bytes at offset " + damage.offset()
                    + " belong to no chunk that can be named: a chunk that is missing or older than expected in this"
                    + " region may have been there (or it is only a write that a crash cut short)" + elsewhere);
        }
        salvage.cutShort().ifPresent(cut -> lines.add(label + ": " + cut + ": it was cut short. A chunk that is missing"
                + " or older than expected in this region may have been in the part that is gone, which leaves nothing"
                + " to name it by" + elsewhere));
        return lines;
    }

    /** What a server makes of a slot of which the new file knows nothing. */
    private static String withoutRecord(WorldContext ctx, RegionFiles region, int index) {
        if (region.mca() != null) {
            try (AnvilRegionReader mca = ctx.openMca(region.mca())) {
                if (mca.has(index & 31, index >> 5)) {
                    return "but the .mca holds one from before the conversion, which a server reads instead";
                }
            } catch (IOException e) {
                return "and the .mca beside it cannot be read (" + Text.message(e) + ")";
            }
        }
        return "so a server generates it anew";
    }

    // ---- --apply ---------------------------------------------------------------------------------------------------

    private void replace(WorldContext ctx, RegionFiles region, Path strata, @Nullable String stamp,
            RegionSalvage salvage, List<String> losses) throws IOException {
        List<String> report = new ArrayList<>(salvage.notes());
        report.addAll(losses);
        String copy = Objects.requireNonNull(quarantine).keepDamaged(strata, report);
        Path tmp = strata.resolveSibling(strata.getFileName() + TMP_SUFFIX);
        try {
            salvage.writeTo(tmp); // forced to disk and compared with the damaged file
            beforeReplace.accept(tmp);
            if (!Objects.equals(Disk.stamp(strata), stamp)) {
                throw new IOException("changed while it was being salvaged (is a server running on this world?);"
                        + " nothing was replaced");
            }
            Files.move(tmp, strata, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (Throwable t) {
            Disk.deleteQuietly(tmp, t);
            throw t;
        }
        try {
            folderSync.force(region.storage().dir());
        } catch (IOException e) {
            throw new IOException("was replaced by its intact records, but that cannot be forced to disk ("
                    + Text.message(e) + "); the damaged file is kept as " + copy, e);
        }
        ctx.out().println(ctx.label(strata) + ": replaced by its intact records; the damaged file is kept as " + copy);
    }

    private void summarize(WorldContext ctx) {
        if (damaged == 0) {
            if (!Files.isRegularFile(world) && !ctx.reporter().hasErrors()) {
                ctx.out().println("Nothing to salvage: every .strata file opens.");
            }
            return;
        }
        if (!apply) {
            ctx.out().println("Nothing was changed. " + (salvageable == 0 ? "Nothing can be salvaged."
                    : "Run the command with --apply to replace " + (salvageable == 1 ? "the file" : "the "
                            + salvageable + " files") + " by what is intact."));
            return;
        }
        ctx.out().println("Salvaged " + replaced + " of " + damaged + " damaged region files.");
    }
}
