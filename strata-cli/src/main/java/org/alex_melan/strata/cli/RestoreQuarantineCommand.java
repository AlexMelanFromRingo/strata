package org.alex_melan.strata.cli;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.alex_melan.strata.format.StrataFormatException;
import org.alex_melan.strata.format.container.ChunkEntry;
import org.alex_melan.strata.format.container.ContainerOptions;
import org.alex_melan.strata.format.container.RegionContainer;
import org.jspecify.annotations.Nullable;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParameterException;
import picocli.CommandLine.Parameters;

/**
 * {@code strata restore-quarantine <world> [<file.rec>...]}: brings chunks back that the plugin had put aside
 * (controller ruling R31). When the server cannot read a chunk, it generates it anew; the plugin copies the stored data
 * to {@code <world>/strata/quarantine/} before it is replaced. If only something else was missing (a zstd dictionary),
 * the copy can be read again once that is back.
 *
 * <p>Without file names the command lists every record there, and whether it can be restored. With {@code --apply} it
 * writes the named ones back into their region files, but only a record that decodes, and whose name, description,
 * checksums and content agree on where it belongs ({@link QuarantinedRecord#read}). What the chunk holds at that time
 * is first copied to the quarantine in the same form, forced to disk, so a restore can be undone by another one. The
 * record is appended to the region file and forced like every write of a server, and read back afterwards; an
 * interruption leaves the one chunk or the other. No file of the quarantine is ever changed or deleted.
 */
@Command(name = "restore-quarantine", mixinStandardHelpOptions = true, sortOptions = false,
        description = "Lists the chunks that the plugin put into strata/quarantine/ because they could not be read, and"
                + " says which of them can be read now; with --apply, writes the named ones back into the world.")
final class RestoreQuarantineCommand extends WorldCommand {

    @Parameters(index = "1..*", paramLabel = "<file.rec>",
            description = "The records to restore: files in strata/quarantine/, with or without their path. Without"
                    + " any, all are listed.")
    List<Path> files = new ArrayList<>();

    @Option(names = "--apply",
            description = "Write the named records back. What the chunks hold now is copied to strata/quarantine/"
                    + " first.")
    boolean apply;

    /** For tests: how the copy of what a slot holds is forced to disk. */
    Disk.FileSync sync = Disk::force;

    /** For tests: called with that copy (null if the slot is empty) right before the region file is written. */
    Consumer<@Nullable Path> beforeWrite = saved -> {};

    @Override
    boolean readOnly() {
        return !apply;
    }

    @Override
    void checkArguments() {
        if (apply && files.isEmpty()) {
            throw new ParameterException(spec.commandLine(), "--apply needs the names of the records to restore; run"
                    + " the command without it to see them");
        }
    }

    @Override
    void run(WorldContext ctx) throws IOException {
        if (files.isEmpty()) {
            list(ctx);
            return;
        }
        List<QuarantinedRecord> records = new ArrayList<>();
        for (Path file : files) {
            Path rec = locate(ctx, file);
            try {
                records.add(QuarantinedRecord.read(ctx, rec));
            } catch (IOException | RuntimeException e) {
                ctx.reporter().error(rec.getFileName() + ": cannot be restored: " + Text.message(e));
            }
        }
        for (QuarantinedRecord record : oneForEachChunk(ctx, records)) {
            try {
                Slot now = Slot.read(record);
                if (now.same() || !apply) {
                    ctx.out().println(describe(ctx, record, now));
                } else {
                    restore(ctx, record, now);
                }
            } catch (IOException | RuntimeException e) {
                ctx.reporter().error(record.file().getFileName() + ": cannot be restored: " + Text.message(e));
            }
        }
        if (!apply && !ctx.reporter().hasErrors()) {
            ctx.out().println("Nothing was changed. Run the command with --apply to restore.");
        }
    }

    private static Path locate(WorldContext ctx, Path file) {
        return Files.exists(file) ? file : QuarantinedRecord.folder(ctx).resolve(file);
    }

    /** Without those of which several are for the same chunk: which one is meant is not for the command to decide. */
    private static List<QuarantinedRecord> oneForEachChunk(WorldContext ctx, List<QuarantinedRecord> records) {
        Map<String, List<QuarantinedRecord>> byChunk = new HashMap<>();
        for (QuarantinedRecord record : records) {
            byChunk.computeIfAbsent(record.strata() + " " + record.index(), k -> new ArrayList<>()).add(record);
        }
        return records.stream().filter(record -> {
            boolean only = byChunk.get(record.strata() + " " + record.index()).size() == 1;
            if (!only) {
                ctx.reporter().error(record.file().getFileName() + ": another record that was named is for the same"
                        + " chunk; name the one to restore");
            }
            return only;
        }).toList();
    }

    private static void list(WorldContext ctx) throws IOException {
        List<Path> records = QuarantinedRecord.list(ctx);
        if (records.isEmpty()) {
            ctx.out().println("Nothing to restore: strata/quarantine/ holds no .rec file.");
            return;
        }
        for (Path file : records) {
            try {
                QuarantinedRecord record = QuarantinedRecord.read(ctx, file);
                ctx.out().println(describe(ctx, record, Slot.read(record)));
            } catch (IOException | RuntimeException e) {
                ctx.out().println(file.getFileName() + ": cannot be restored: " + Text.message(e));
            }
        }
        ctx.out().println("Nothing was changed. To restore records, name them and add --apply.");
    }

    private static String describe(WorldContext ctx, QuarantinedRecord record, Slot now) {
        String line = record.file().getFileName() + ": " + ctx.label(record.strata()) + " "
                + Text.chunk(record.index()) + " as saved at " + QuarantinedRecord.time(record.timestamp()) + ": ";
        return line + (now.same() ? "the world holds it already"
                : "can be restored; the world holds " + now.describe() + " there now");
    }

    // ---- the slot of a record --------------------------------------------------------------------------------------

    /** What the region file holds in the slot of a record; {@code same}: that very record. */
    private record Slot(@Nullable ChunkEntry entry, boolean same) {

        /** @throws IOException if there is no such region file, or it is damaged */
        static Slot read(QuarantinedRecord record) throws IOException {
            int x = record.index() & 31;
            int z = record.index() >> 5;
            if (!Disk.isFile(record.strata())) {
                throw new IOException("there is no " + record.strata().getFileName() + " in the world any more (was it"
                        + " exported?); run convert first");
            }
            try (RegionContainer region =
                    RegionContainer.openReadOnly(record.strata(), record.x(), record.z())) {
                if (region.recoveryWarning().isPresent()) {
                    throw new IOException("its region file is damaged, run salvage on it first: "
                            + region.recoveryWarning().get());
                }
                ChunkEntry entry = region.entry(x, z).orElse(null);
                boolean same = false;
                if (entry != null && !entry.tombstone() && entry.timestamp() == record.timestamp()) {
                    try {
                        same = record.chunk().equals(region.read(x, z));
                    } catch (StrataFormatException e) {
                        // what is there cannot be read: something else, in any case
                    }
                }
                return new Slot(entry, same);
            }
        }

        /** Whether there is anything that a restore would replace. */
        boolean holdsData() {
            return entry != null && !entry.tombstone();
        }

        String describe() {
            return entry == null || entry.tombstone() ? "no chunk"
                    : entry.corrupted() ? "an unreadable record"
                    : "a chunk saved at " + QuarantinedRecord.time(entry.timestamp());
        }
    }

    private void restore(WorldContext ctx, QuarantinedRecord record, Slot now) throws IOException {
        Path saved = now.holdsData() ? QuarantinedRecord.save(ctx, record, now.entry(), sync) : null;
        beforeWrite.accept(saved);
        try (RegionContainer region =
                RegionContainer.open(record.strata(), record.x(), record.z(), ContainerOptions.DEFAULT)) {
            region.write(record.index() & 31, record.index() >> 5, record.chunk(), record.timestamp());
        }
        if (!Slot.read(record).same()) {
            throw new IOException("the record was written, but reads differently"
                    + (saved == null ? "" : "; what the chunk held before is " + ctx.label(saved)));
        }
        ctx.out().println(record.file().getFileName() + ": restored to " + ctx.label(record.strata()) + " "
                + Text.chunk(record.index()) + (saved == null ? ", which held no chunk"
                        : "; what it held before (" + now.describe() + ") is now " + ctx.label(saved)));
    }
}
