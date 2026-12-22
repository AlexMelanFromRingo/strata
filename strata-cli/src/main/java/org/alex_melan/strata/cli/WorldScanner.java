package org.alex_melan.strata.cli;

import java.io.IOException;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;
import org.alex_melan.strata.format.StorageType;
import org.alex_melan.strata.format.anvil.RegionCoords;
import org.alex_melan.strata.format.anvil.RegionFileNames;
import org.alex_melan.strata.format.container.RegionContainer;
import org.jspecify.annotations.Nullable;

/** Finds the region data of a world: its storage folders and the region files in them. */
final class WorldScanner {

    /** A folder that holds region files of one kind ({@code region}, {@code entities} or {@code poi}). */
    record StorageDir(Path dir, StorageType type) {}

    /**
     * The files of one region in a storage folder. Either path is null if that file does not exist; temporary files
     * ({@code *.tmp}) and external chunk files are not region files.
     */
    record RegionFiles(StorageDir storage, int x, int z, @Nullable Path mca, @Nullable Path strata) {

        /** Where the {@code .mca} file of this region is or would be. */
        Path mcaPath() {
            return storage.dir().resolve(RegionFileNames.name(x, z, "mca"));
        }

        /** Where the {@code .strata} file of this region is or would be. */
        Path strataPath() {
            return storage.dir().resolve(RegionContainer.fileName(x, z));
        }
    }

    /** The path is not a world folder; the message is meant for the user. */
    static final class NotAWorldException extends IOException {
        private static final long serialVersionUID = 1L;

        NotAWorldException(String message) {
            super(message);
        }
    }

    private static final String LEVEL_DAT = "level.dat";

    /**
     * Folders at the top of a world that never hold dimension data: Strata's own folder, and data packs (which
     * have {@code loot_table/entities} folders of their own, full of JSON).
     */
    private static final List<String> TOP_LEVEL_SKIPPED = List.of("strata", "datapacks");

    /** Where versions before 26.1 keep the nether and the end. */
    private static final List<String> LEGACY_DIMENSIONS = List.of("DIM-1", "DIM1");

    private WorldScanner() {}

    /** What {@link #scan} found; {@code unreadable} are the folders it could not look into. */
    record Scan(List<StorageDir> storageDirs, List<Unreadable> unreadable) {}

    /**
     * A folder that cannot be listed.
     *
     * @param mayHoldRegions whether a server keeps regions in such a place: under {@code dimensions}, or in one of the
     *     old folders at the top of the world. Anywhere else ({@code lost+found}, a backup) it is somebody's own folder
     */
    record Unreadable(Path dir, IOException why, boolean mayHoldRegions) {}

    /**
     * Every folder named {@code region}, {@code entities} or {@code poi} below {@code worldRoot}, at any depth: the
     * 26.x layout ({@code dimensions/<namespace>/<dimension>/region}) as well as the old one ({@code region},
     * {@code DIM-1/region}, ...). Sorted by path. Symbolic links are followed, and a storage folder that several of
     * them lead to is found once: under {@code dimensions}, if it is there, else in one of the old places.
     *
     * <p>Under {@code dimensions} the folders in such a folder are searched, too: a dimension may be named
     * {@code ns:poi} or {@code ns:region/x} (as {@link org.alex_melan.strata.format.guard.WorldGuard} does).
     *
     * @throws NotAWorldException if {@code worldRoot} has no {@code level.dat}
     * @throws IOException if {@code worldRoot} itself cannot be read
     */
    static Scan scan(Path worldRoot) throws IOException {
        if (!Files.isRegularFile(worldRoot.resolve(LEVEL_DAT))) {
            throw new NotAWorldException("not a world folder (no level.dat): " + worldRoot);
        }
        Scan scan = new Scan(new ArrayList<>(), new ArrayList<>());
        Set<Visit> seen = new HashSet<>();
        seen.add(new Visit(worldRoot.toRealPath(), false, true));
        List<Path> children = foldersIn(worldRoot);
        // First where a server looks: another folder may be a link to a part of it, and is searched less thoroughly.
        children.sort(Comparator.comparingInt(WorldScanner::rank));
        for (Path child : children) {
            if (!TOP_LEVEL_SKIPPED.contains(String.valueOf(child.getFileName()))) {
                search(child, rank(child) == 0, rank(child) < 2, seen, scan);
            }
        }
        scan.storageDirs().sort(Comparator.comparing(StorageDir::dir));
        return scan;
    }

    /** What a folder at the top of the world is: 0 {@code dimensions}, 1 an old place of regions, 2 anything else. */
    private static int rank(Path child) {
        String name = String.valueOf(child.getFileName());
        return name.equals("dimensions") ? 0
                : LEGACY_DIMENSIONS.contains(name) || StorageType.fromDirName(name).isPresent() ? 1 : 2;
    }

    /**
     * A folder that was searched, and as what: {@code overworld/region} may be a link to {@code overworld/nvme}, which
     * is no storage folder under its own name, whichever comes first.
     */
    private record Visit(Path realPath, boolean storage, boolean mayHoldRegions) {}

    private static void search(Path dir, boolean dimensions, boolean mayHoldRegions, Set<Visit> seen, Scan scan) {
        Optional<StorageType> type = StorageType.fromDirName(String.valueOf(dir.getFileName()));
        List<Path> folders;
        try {
            Path real = dir.toRealPath();
            if (seen.contains(new Visit(real, type.isPresent(), true))
                    || !seen.add(new Visit(real, type.isPresent(), mayHoldRegions))) {
                return; // a link back into the world, or a second one to the same folder
            }
            if (type.isPresent() && !dimensions) {
                try (DirectoryStream<Path> readable = Files.newDirectoryStream(dir)) {
                    scan.storageDirs().add(new StorageDir(dir, type.get()));
                }
                return;
            }
            folders = foldersIn(dir);
        } catch (NoSuchFileException gone) {
            return;
        } catch (IOException e) {
            scan.unreadable().add(new Unreadable(dir, e, mayHoldRegions));
            return;
        }
        type.ifPresent(t -> scan.storageDirs().add(new StorageDir(dir, t)));
        for (Path folder : folders) {
            // In a storage folder only another storage folder, or the parts of a dimension's name, are of interest;
            // what else may be there (the lost+found of a disk mounted there) is nobody's dimension if it is closed.
            boolean storage = StorageType.fromDirName(String.valueOf(folder.getFileName())).isPresent();
            boolean known = dimensions && storage || mayHoldRegions && type.isEmpty();
            search(folder, dimensions, known, seen, scan);
        }
    }

    /** The folders in {@code dir}, sorted. Files named like region data are not asked what they are: there are many. */
    private static List<Path> foldersIn(Path dir) throws IOException {
        List<Path> folders = new ArrayList<>();
        try (DirectoryStream<Path> children = Files.newDirectoryStream(dir, WorldScanner::isNoRegionData)) {
            for (Path child : children) {
                if (Disk.isFolder(child)) {
                    folders.add(child);
                }
            }
        } catch (DirectoryIteratorException e) {
            throw e.getCause();
        }
        folders.sort(null);
        return folders;
    }

    private static boolean isNoRegionData(Path file) {
        String name = String.valueOf(file.getFileName());
        return !name.endsWith(".mca") && !name.endsWith(".mcc") && !name.endsWith(".strata");
    }

    private static final Pattern TEMPORARY =
            Pattern.compile("r\\.-?\\d+\\.-?\\d+\\.(strata(\\.compact|\\.salvage)?|export)\\.tmp");

    /**
     * What an interrupted convert, export, salvage or compaction leaves in the folder. None of it is ever read: each
     * is renamed (or its files are moved) into place once it is complete.
     */
    static List<Path> temporaryFiles(StorageDir storage) throws IOException {
        List<Path> files = new ArrayList<>();
        try (DirectoryStream<Path> children = Files.newDirectoryStream(storage.dir(), "r.*.tmp")) {
            for (Path child : children) {
                if (TEMPORARY.matcher(String.valueOf(child.getFileName())).matches()) {
                    files.add(child);
                }
            }
        } catch (DirectoryIteratorException e) {
            throw e.getCause();
        }
        files.sort(null);
        return files;
    }

    /** The regions that have an {@code .mca} and/or a {@code .strata} file in the folder, ordered by x, then z. */
    static List<RegionFiles> regions(StorageDir storage) throws IOException {
        record Pair(@Nullable Path mca, @Nullable Path strata) {}
        TreeMap<RegionCoords, Pair> byCoords = new TreeMap<>(
                Comparator.comparingInt(RegionCoords::x).thenComparingInt(RegionCoords::z));
        try (DirectoryStream<Path> children = Files.newDirectoryStream(storage.dir(), "r.*.*")) {
            for (Path child : children) {
                String name = String.valueOf(child.getFileName());
                RegionCoords mca = RegionFileNames.parse(name, "mca").orElse(null);
                RegionCoords strata = RegionFileNames.parse(name, "strata").orElse(null);
                if (mca != null && Disk.isFile(child)) {
                    byCoords.merge(mca, new Pair(child, null), (old, added) -> new Pair(added.mca(), old.strata()));
                } else if (strata != null && Disk.isFile(child)) {
                    byCoords.merge(strata, new Pair(null, child), (old, added) -> new Pair(old.mca(), added.strata()));
                }
            }
        } catch (DirectoryIteratorException e) {
            throw e.getCause();
        }
        List<RegionFiles> regions = new ArrayList<>();
        byCoords.forEach((c, pair) -> regions.add(new RegionFiles(storage, c.x(), c.z(), pair.mca(), pair.strata())));
        return regions;
    }
}
