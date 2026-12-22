package org.alex_melan.strata.cli;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;

/** Rules for an {@code .mca} that a command is about to replace or delete. */
final class McaSafety {

    /** The header of an Anvil file: 1024 sector entries and 1024 timestamps of 4 bytes. */
    private static final int EMPTY_HEADER_BYTES = 8192;

    private McaSafety() {}

    /**
     * An {@code .mca} whose header lists no chunk may be removed or replaced without a trace only if it really is
     * empty: a file of 0 bytes (what vanilla leaves behind), or exactly 8192 bytes that are all zero, and no
     * {@code .mcc} file belongs to the region. The reader takes any longer file with a zero header as an empty region,
     * but there the header may have been wiped while the sectors (and {@code .mcc} files) still hold chunks that can be
     * recovered by scanning them; such a region is reported and everything is kept. Returns normally if the file is
     * empty.
     *
     * @throws RegionFailure if the file holds more than an empty header, or a {@code .mcc} file exists
     */
    static void requireNoDataBehindEmptyHeader(WorldContext ctx, Path mca, FileStates before) throws IOException {
        long size = Files.size(mca);
        if (before.externals().isEmpty() && (size == 0 || size == EMPTY_HEADER_BYTES && allZero(mca))) {
            return;
        }
        throw new RegionFailure(ctx.label(mca) + ": the header lists no chunks, but the file has data (" + size
                + " bytes" + (before.externals().isEmpty() ? "" : ", " + before.externals().size() + " .mcc files")
                + "); it may be damaged, so nothing was changed");
    }

    /**
     * Deletes the {@code .mcc} files of a region that nothing needs any more, after the proof: the ones that the old
     * {@code .mca} header referred to and the new one does not, and dead data (see {@link MergedRegion.MccKind}),
     * each dead file with an {@code info:} line that names it and says why. Files in {@code keep} and files that may be
     * the only copy of a chunk are left alone. A failure is reported, not thrown: the work itself was done, and the
     * next run finds the file again as the dead data it is.
     */
    static void removeLeftovers(WorldContext ctx, MergedRegion.MccFiles files, Set<String> keep) {
        for (MergedRegion.Mcc mcc : files.files()) {
            if (mcc.kind() == MergedRegion.MccKind.STRAY || keep.contains(String.valueOf(mcc.file().getFileName()))) {
                continue;
            }
            try {
                if (Files.deleteIfExists(mcc.file()) && mcc.kind() == MergedRegion.MccKind.DEAD) {
                    ctx.out().println("info: " + ctx.label(mcc.file()) + ": deleted, it was dead data: "
                            + mcc.reason());
                }
            } catch (IOException e) {
                ctx.reporter().error(ctx.label(mcc.file()) + ": no longer needed, but it could not be removed: "
                        + Text.message(e));
            }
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
}
