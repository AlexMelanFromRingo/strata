package org.alex_melan.strata.cli;

import java.io.IOException;
import java.nio.file.FileSystemLoopException;
import java.nio.file.FileVisitOption;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.TreeMap;
import java.util.stream.Stream;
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

    private WorldScanner() {}

    /**
     * Every folder named {@code region}, {@code entities} or {@code poi} below {@code worldRoot}, at any depth: the
     * 26.x layout ({@code dimensions/<namespace>/<dimension>/region}) as well as the old one ({@code region},
     * {@code DIM-1/region}, ...). Sorted by path. Symbolic links are followed. A storage folder is not searched
     * inside.
     *
     * @throws NotAWorldException if {@code worldRoot} has no {@code level.dat}
     */
    static List<StorageDir> scan(Path worldRoot) throws IOException {
        if (!Files.isRegularFile(worldRoot.resolve(LEVEL_DAT))) {
            throw new NotAWorldException("not a world folder (no level.dat): " + worldRoot);
        }
        List<StorageDir> found = new ArrayList<>();
        Files.walkFileTree(worldRoot, EnumSet.of(FileVisitOption.FOLLOW_LINKS), Integer.MAX_VALUE,
                new SimpleFileVisitor<>() {
                    @Override
                    public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                        if (dir.equals(worldRoot)) {
                            return FileVisitResult.CONTINUE;
                        }
                        String name = String.valueOf(dir.getFileName());
                        if (worldRoot.equals(dir.getParent()) && TOP_LEVEL_SKIPPED.contains(name)) {
                            return FileVisitResult.SKIP_SUBTREE;
                        }
                        Optional<StorageType> type = StorageType.fromDirName(name);
                        if (type.isPresent()) {
                            found.add(new StorageDir(dir, type.get()));
                            return FileVisitResult.SKIP_SUBTREE;
                        }
                        return FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult visitFileFailed(Path file, IOException e) throws IOException {
                        if (e instanceof FileSystemLoopException) {
                            return FileVisitResult.CONTINUE; // a link back into the world: nothing new there
                        }
                        throw e;
                    }
                });
        found.sort(Comparator.comparing(StorageDir::dir));
        return found;
    }

    /** The regions that have an {@code .mca} and/or a {@code .strata} file in the folder, ordered by x, then z. */
    static List<RegionFiles> regions(StorageDir storage) throws IOException {
        record Pair(@Nullable Path mca, @Nullable Path strata) {}
        TreeMap<RegionCoords, Pair> byCoords = new TreeMap<>(
                Comparator.comparingInt(RegionCoords::x).thenComparingInt(RegionCoords::z));
        try (Stream<Path> children = Files.list(storage.dir())) {
            for (Path child : (Iterable<Path>) children::iterator) {
                if (!Files.isRegularFile(child)) {
                    continue;
                }
                String name = String.valueOf(child.getFileName());
                RegionFileNames.parse(name, "mca")
                        .ifPresent(c -> byCoords.merge(c, new Pair(child, null),
                                (old, added) -> new Pair(added.mca(), old.strata())));
                RegionFileNames.parse(name, "strata")
                        .ifPresent(c -> byCoords.merge(c, new Pair(null, child),
                                (old, added) -> new Pair(old.mca(), added.strata())));
            }
        }
        List<RegionFiles> regions = new ArrayList<>();
        byCoords.forEach((c, pair) -> regions.add(new RegionFiles(storage, c.x(), c.z(), pair.mca(), pair.strata())));
        return regions;
    }
}
