package org.alex_melan.strata.cli;

import java.io.IOException;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.alex_melan.strata.format.anvil.RegionCoords;
import org.alex_melan.strata.format.anvil.RegionFileNames;

/**
 * Which {@code c.<x>.<z>.mcc} files belong to which region, for every storage folder that a command looks at. A folder
 * is listed once per run: listing it for every region of a world with many external chunks takes longer than reading
 * them.
 *
 * <p>The answers are those of the first look. A command changes only the files of the region it works on, after its
 * last question about them; anyone else is kept out by {@code session.lock}. A server that writes a chunk nevertheless
 * writes to the {@code .mca} as well, which the commands check right before they delete anything ({@link FileStates}).
 */
final class ExternalFiles {

    private final Map<Path, Map<RegionCoords, List<Path>>> folders = new HashMap<>();
    private int listings;

    /** The {@code .mcc} files of the region whose {@code .mca} is (or would be) {@code mca}, sorted. */
    synchronized List<Path> of(Path mca) throws IOException {
        RegionCoords region = RegionFileNames.parse(String.valueOf(mca.getFileName()), "mca").orElseThrow();
        Path folder = mca.toAbsolutePath().getParent();
        Map<RegionCoords, List<Path>> byRegion = folders.get(folder);
        if (byRegion == null) {
            byRegion = list(folder);
            folders.put(folder, byRegion);
        }
        return byRegion.getOrDefault(region, List.of());
    }

    /** How often a folder was listed so far. */
    synchronized int listings() {
        return listings;
    }

    private Map<RegionCoords, List<Path>> list(Path folder) throws IOException {
        listings++;
        Map<RegionCoords, List<Path>> byRegion = new HashMap<>();
        try (DirectoryStream<Path> files = Files.newDirectoryStream(folder, "c.*.mcc")) {
            for (Path file : files) {
                RegionCoords chunk =
                        RegionFileNames.parseExternalChunkName(String.valueOf(file.getFileName())).orElse(null);
                if (chunk != null && Disk.isFile(file)) {
                    byRegion.computeIfAbsent(RegionFileNames.regionOfChunk(chunk.x(), chunk.z()),
                            r -> new ArrayList<>()).add(file);
                }
            }
        } catch (DirectoryIteratorException e) {
            throw e.getCause();
        }
        byRegion.values().forEach(files -> files.sort(null));
        return byRegion;
    }
}
