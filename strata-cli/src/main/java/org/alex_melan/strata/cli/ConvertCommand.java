package org.alex_melan.strata.cli;

import java.io.IOException;
import java.io.PrintWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import org.alex_melan.strata.cli.WorldScanner.RegionFiles;
import org.alex_melan.strata.cli.WorldScanner.StorageDir;
import org.alex_melan.strata.format.StorageType;
import org.alex_melan.strata.format.StrataFormatException;
import org.alex_melan.strata.format.anvil.AnvilRegionReader;
import org.alex_melan.strata.format.codec.ChunkCodec;
import org.alex_melan.strata.format.codec.CodecId;
import org.alex_melan.strata.format.codec.EncodedChunk;
import org.alex_melan.strata.format.codec.ZstdDictionary;
import org.alex_melan.strata.format.container.ContainerOptions;
import org.alex_melan.strata.format.container.RegionContainer;
import org.jspecify.annotations.Nullable;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParameterException;

/**
 * {@code strata convert <world>}: every {@code r.<x>.<z>.mca} becomes {@code r.<x>.<z>.strata}.
 *
 * <h2>One region</h2>
 *
 * <ol>
 *   <li>read every chunk of the {@code .mca} (the strict Anvil reader: a chunk it cannot read in full stops the
 *       region, never becomes "no chunk"), encode it and append it to {@code r.<x>.<z>.strata.tmp};
 *   <li>close the temporary file (forces it to disk), open it again with new readers and compare it with the
 *       {@code .mca}: the same slots, byte-identical chunks, the same timestamps;
 *   <li>{@code ATOMIC_MOVE} it to {@code r.<x>.<z>.strata} and sync the folder;
 *   <li>only then delete the {@code .mca} and its {@code .mcc} files (not with {@code --keep-original}), and only if
 *       they are still as they were when the region was read.
 * </ol>
 *
 * <p>Any failure before step 3 deletes the temporary file and touches nothing else; after step 3 the {@code .mca}
 * is the only thing that may remain, and the next run finishes the job.
 *
 * <h2>The world guard</h2>
 *
 * <p>Before the first region, the world is armed ({@link org.alex_melan.strata.format.guard.WorldGuard}, spec 6.6): a
 * server without Strata refuses to open it from then on. If it cannot be armed (a damaged {@code level.dat}), nothing
 * is converted. After the run it stays armed if it holds {@code .strata} files and is disarmed again if it holds none
 * (a world whose region files were all empty). If a region has both files (a run that was
 * interrupted after step 3, or {@code --keep-original}), the {@code .strata} is compared with the {@code .mca} and
 * the {@code .mca} is deleted only if they match; a difference is an error that names the region and deletes
 * nothing. A region that fails is reported and skipped; the others are still converted, and the exit code is 1.
 */
@Command(name = "convert", mixinStandardHelpOptions = true, sortOptions = false,
        description = "Converts the .mca region files of a world to .strata files (the server must be stopped).",
        footer = {"",
                "Every region is proven (decoded again from disk and compared byte for byte with the .mca) before"
                        + " its .mca and .mcc files are deleted. A region that cannot be read or proven is reported"
                        + " and left as it was; the exit code is then 1. Run the command again after fixing the"
                        + " cause: regions that were already converted are not touched."})
final class ConvertCommand extends WorldCommand {

    /** The container's own fsyncs would dominate: the file is forced once, when it is closed. */
    /** The header of an Anvil file: 1024 sector entries and 1024 timestamps of 4 bytes. */
    private static final int EMPTY_HEADER_BYTES = 8192;

    private static final ContainerOptions TEMPORARY_FILE = new ContainerOptions(false, 256, 0.25, 262_144);

    @Option(names = "--keep-original", description = "Do not delete the .mca/.mcc files after they are proven.")
    boolean keepOriginal;

    @Option(names = "--level", paramLabel = "<n>",
            description = "zstd compression level, 1 to 22 (default: ${DEFAULT-VALUE}).")
    int level = 3;

    @Option(names = "--no-dict", description = "Do not use the world's default dictionaries.")
    boolean noDict;

    /** For tests: called with the closed temporary file right before it is proven against the {@code .mca}. */
    Consumer<Path> beforeProof = tmp -> {};

    private final Set<StorageType> unusableDictionary = EnumSet.noneOf(StorageType.class);
    private int converted;
    private int completed;
    private int alreadyConverted;
    private int emptyFiles;
    private int failed;
    private long chunks;
    private long mcaBytes;
    private long strataBytes;

    @Override
    void checkArguments() {
        if (level < 1 || level > 22) {
            throw new ParameterException(spec.commandLine(), "--level must be between 1 and 22, not " + level);
        }
    }

    @Override
    void run(WorldContext ctx) {
        List<RegionFiles> regions = new ArrayList<>();
        for (StorageDir storage : ctx.storageDirs()) {
            try {
                regions.addAll(WorldScanner.regions(storage));
            } catch (IOException e) {
                ctx.reporter().error(ctx.label(storage.dir()) + ": cannot list the folder: " + Text.message(e));
            }
        }
        // Protected before the first .strata file is moved into place, so that no interruption can leave converted
        // regions in a world that a server without Strata would open (spec 6.6).
        if (!regions.isEmpty() && !WorldProtection.armBeforeConverting(ctx)) {
            return;
        }
        for (RegionFiles region : regions) {
            convertRegion(ctx, region);
        }
        printSummary(ctx.out());
        WorldProtection.settle(ctx);
    }

    private void convertRegion(WorldContext ctx, RegionFiles region) {
        Path mca = region.mca();
        Path strata = region.strata();
        try {
            if (mca == null) {
                alreadyConverted++;
            } else if (strata != null) {
                completeInterrupted(ctx, region, mca, strata);
            } else {
                convertFresh(ctx, region, mca);
            }
        } catch (RegionFailure f) {
            failed++;
            ctx.reporter().errors(f.lines());
        } catch (IOException | RuntimeException e) {
            failed++;
            ctx.reporter().error(ctx.label(mca != null ? mca : strata) + ": " + Text.message(e));
        }
    }

    // ---- a region that has both files ------------------------------------------------------------------------------

    private void completeInterrupted(WorldContext ctx, RegionFiles region, Path mca, Path strata)
            throws IOException {
        FileStates before = FileStates.of(mca);
        List<String> problems = RegionComparer.compare(ctx, mca, strata, region.x(), region.z(), ctx.label(strata));
        if (!problems.isEmpty()) {
            List<String> lines = new ArrayList<>(problems);
            lines.add(ctx.label(strata) + ": does not match " + mca.getFileName() + ", so neither file was touched");
            throw new RegionFailure(lines);
        }
        if (!keepOriginal && headerListsNoChunks(mca)) {
            // Equal "no chunks" on both sides proves nothing about an .mca whose header was wiped but whose sectors are
            // still there.
            requireNoDataBehindEmptyHeader(ctx, mca, before);
        }
        completed++;
        if (!keepOriginal) {
            deleteOriginals(ctx, mca, before);
        }
    }

    // ---- a region that only has an .mca ----------------------------------------------------------------------------

    private void convertFresh(WorldContext ctx, RegionFiles region, Path mca) throws IOException {
        StorageType type = region.storage().type();
        ZstdDictionary dictionary = null;
        if (!noDict) {
            if (unusableDictionary.contains(type)) {
                failed++; // already reported, once, for the whole type
                return;
            }
            try {
                dictionary = ctx.defaultDictionary(type).orElse(null);
            } catch (IOException e) {
                unusableDictionary.add(type);
                throw new RegionFailure("cannot use the default dictionary for " + type.dirName() + " files ("
                        + Text.message(e) + "): no " + type.dirName() + " file is converted");
            }
        }

        Path strata = region.strataPath();
        Path tmp = strata.resolveSibling(strata.getFileName() + ".tmp");
        FileStates before = FileStates.of(mca);
        Files.deleteIfExists(tmp); // left by a run that crashed; nothing else ever writes this name
        int count;
        try {
            count = writeTemporary(ctx, region, mca, tmp, dictionary, before);
            if (count > 0) {
                beforeProof.accept(tmp);
                List<String> problems =
                        RegionComparer.compare(ctx, mca, tmp, region.x(), region.z(), ctx.label(strata));
                if (!problems.isEmpty()) {
                    throw new RegionFailure(problems);
                }
                if (Files.exists(strata)) {
                    throw new RegionFailure(ctx.label(strata) + ": appeared while the region was being converted;"
                            + " nothing was changed");
                }
                Files.move(tmp, strata, StandardCopyOption.ATOMIC_MOVE);
                Disk.syncDirectory(strata.toAbsolutePath().getParent());
            }
        } catch (Throwable t) {
            Disk.deleteQuietly(tmp, t);
            throw t;
        }

        if (count == 0) {
            emptyFiles++;
        } else {
            converted++;
            chunks += count;
            mcaBytes += before.totalBytes();
            strataBytes += Files.size(strata);
        }
        if (!keepOriginal) {
            deleteOriginals(ctx, mca, before);
        }
    }

    /**
     * Encodes the chunks of {@code mca} into {@code tmp} and closes it (forced to disk). The file is not created for a
     * region without chunks.
     *
     * @return the number of chunks written
     * @throws RegionFailure naming every chunk that could not be read or encoded; the caller deletes {@code tmp}
     */
    private int writeTemporary(WorldContext ctx, RegionFiles region, Path mca, Path tmp,
            @Nullable ZstdDictionary dictionary, FileStates before) throws IOException {
        String label = ctx.label(mca);
        try (AnvilRegionReader reader = AnvilRegionReader.open(mca)) {
            int[] present = reader.presentIndexes().toArray();
            if (present.length == 0) {
                requireNoDataBehindEmptyHeader(ctx, mca, before);
                return 0;
            }
            RegionContainer container = RegionContainer.open(tmp, region.x(), region.z(), TEMPORARY_FILE);
            try {
                List<String> problems = new ArrayList<>();
                for (int index : present) {
                    int x = index & 31;
                    int z = index >> 5;
                    byte[] raw;
                    try {
                        raw = reader.readRaw(x, z);
                    } catch (StrataFormatException e) {
                        problems.add(label + " " + Text.chunk(index) + ": " + Text.chunkReason(e, mca, x, z));
                        continue;
                    }
                    if (raw == null) {
                        problems.add(label + " " + Text.chunk(index) + ": the chunk disappeared while it was read");
                        continue;
                    }
                    if (!problems.isEmpty()) {
                        continue; // the region is skipped: go on only to name every chunk that cannot be read
                    }
                    EncodedChunk encoded;
                    try {
                        encoded = ChunkCodec.encode(raw, 0, raw.length, CodecId.ZSTD, level, dictionary);
                    } catch (RuntimeException e) {
                        problems.add(label + " " + Text.chunk(index) + ": cannot be encoded: " + Text.message(e));
                        continue;
                    }
                    container.write(x, z, encoded, reader.timestamp(x, z));
                }
                if (!problems.isEmpty()) {
                    throw new RegionFailure(problems);
                }
                container.close();
            } catch (Throwable t) {
                Disk.closeQuietly(container, t);
                throw t;
            }
            return present.length;
        }
    }

    /**
     * An {@code .mca} whose header lists no chunk may be deleted without a trace only if it really is empty: a file of
     * 0 bytes (what vanilla leaves behind), or exactly 8192 bytes that are all zero, and no {@code .mcc} file belongs
     * to the region. The reader takes any longer file with a zero header as an empty region, but there the header may
     * have been wiped while the sectors (and {@code .mcc} files) still hold chunks that can be recovered by scanning
     * them; such a region is reported and everything is kept. Returns normally if the file is empty.
     *
     * @throws RegionFailure if the file holds more than an empty header, or a {@code .mcc} file exists
     */
    private void requireNoDataBehindEmptyHeader(WorldContext ctx, Path mca, FileStates before) throws IOException {
        long size = Files.size(mca);
        if (before.externals().isEmpty() && (size == 0 || size == EMPTY_HEADER_BYTES && allZero(mca))) {
            return;
        }
        throw new RegionFailure(ctx.label(mca) + ": the header lists no chunks, but the file has data (" + size
                + " bytes" + (before.externals().isEmpty() ? "" : ", " + before.externals().size() + " .mcc files")
                + "); it may be damaged, so nothing was converted or deleted");
    }

    private static boolean headerListsNoChunks(Path mca) throws IOException {
        try (AnvilRegionReader reader = AnvilRegionReader.open(mca)) {
            return reader.presentIndexes().findAny().isEmpty();
        }
    }

    private static boolean allZero(Path file) throws IOException {
        for (byte b : Files.readAllBytes(file)) {
            if (b != 0) {
                return false;
            }
        }
        return true;
    }

    /**
     * Deletes the {@code .mca} first and its {@code .mcc} files after it: a crash in between leaves {@code .mcc}
     * files that nothing refers to, whereas the other order would leave an {@code .mca} that points to nothing.
     * Failures are reported here, not thrown: the region itself was converted.
     */
    private void deleteOriginals(WorldContext ctx, Path mca, FileStates before) {
        try {
            before.requireUnchanged();
            Files.delete(mca);
            for (Path external : before.externals()) {
                Files.delete(external);
            }
        } catch (IOException e) {
            ctx.reporter().error(ctx.label(mca) + ": the .strata file is in place, but the original was not removed: "
                    + Text.message(e));
        }
    }

    private void printSummary(PrintWriter out) {
        List<String> parts = new ArrayList<>();
        if (converted > 0) {
            parts.add("Converted " + Text.count(converted) + " regions (" + Text.count(chunks) + " chunks): "
                    + Text.size(mcaBytes) + " -> " + Text.size(strataBytes) + " (" + Text.ratio(mcaBytes, strataBytes)
                    + ")" + (keepOriginal ? "; the original files were kept" : ""));
        }
        if (completed > 0) {
            parts.add(Text.count(completed) + " regions already had a matching .strata file"
                    + (keepOriginal ? "" : "; their originals were removed"));
        }
        if (alreadyConverted > 0) {
            parts.add(Text.count(alreadyConverted) + " regions were already converted");
        }
        if (emptyFiles > 0) {
            parts.add(Text.count(emptyFiles) + " region files without chunks"
                    + (keepOriginal ? " were left" : " were removed"));
        }
        if (failed > 0) {
            parts.add(Text.count(failed) + " regions were NOT converted (see the errors); their files were left"
                    + " as they were");
        }
        if (parts.isEmpty()) {
            parts.add("Nothing to convert");
        }
        parts.forEach(out::println);
    }
}
