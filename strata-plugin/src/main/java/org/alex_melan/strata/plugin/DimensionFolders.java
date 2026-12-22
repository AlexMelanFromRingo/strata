package org.alex_melan.strata.plugin;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.NotDirectoryException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.regex.Pattern;
import org.alex_melan.strata.format.Links;
import org.alex_melan.strata.format.guard.WorldGuard;

/**
 * Finds the dimension folders below {@code <world>/dimensions/} (rulings R34, R37).
 *
 * <p>A dimension is a folder with a storage folder ({@code region}, {@code entities}, {@code poi}), at any depth. The
 * path of a dimension may itself contain such a name ({@code ns:poi} is {@code dimensions/ns/poi/region}), so storage
 * folders are searched too, but only their subfolders: region files, thousands of them in a big world, are recognised
 * by name and not looked at.
 *
 * <p>Nothing that cannot be seen is passed over in silence: a folder that cannot be read and a symbolic link that leads
 * nowhere (a disk that is not mounted) fail the search, because Strata data may be behind them. The exception is what
 * lies inside a storage folder and is not named like one: a server has no reason to have it there. Links are followed;
 * a link back up is skipped, as is what vanishes during the search.
 */
final class DimensionFolders {

    /** What servers and Strata name the files of a storage folder: never a folder. */
    private static final Pattern REGION_FILE = Pattern.compile("[rc]\\.-?\\d+\\.-?\\d+\\.(mca|mcc|strata)");

    private final SortedSet<Path> found = new TreeSet<>();
    private final Path dimensions;

    private DimensionFolders(Path dimensions) {
        this.dimensions = dimensions;
    }

    /**
     * The dimension folders below {@code dimensions}, sorted; none if it does not exist.
     *
     * @throws IOException if something that may hold a dimension cannot be read (see the class description)
     */
    static List<Path> find(Path dimensions) throws IOException {
        requireReachable(dimensions);
        DimensionFolders search = new DimensionFolders(dimensions);
        if (Files.exists(dimensions)) {
            search.visit(dimensions, false, List.of(dimensions.toRealPath()));
        }
        return List.copyOf(search.found);
    }

    /**
     * Fails if a symbolic link that leads nowhere stands where a server with Strata reads region files of the world or
     * dimension {@code folder}: its storage folders, those of {@code DIM-1} and {@code DIM1}, and everything below
     * {@code dimensions/}.
     */
    static void requireNoBrokenLink(Path folder) throws IOException {
        for (Path base : List.of(folder, folder.resolve("DIM-1"), folder.resolve("DIM1"))) {
            requireReachable(base);
            for (String storage : List.of("region", "entities", "poi")) {
                requireReachable(base.resolve(storage));
            }
        }
        find(folder.resolve("dimensions"));
    }

    /** Fails if {@code path} is a link (a symbolic one, or a junction of Windows) that leads nowhere. */
    static void requireReachable(Path path) throws IOException {
        if (Links.isBroken(path)) {
            String target = Files.isSymbolicLink(path) ? Files.readSymbolicLink(path).toString() : "its target";
            throw new FileSystemException(path.toString(), null, "this link leads nowhere (" + target
                    + " does not exist; a disk that is not mounted?)");
        }
    }

    /**
     * @param insideStorage {@code folder} is inside a storage folder, or is one
     * @param ancestors the real paths of {@code folder} and the folders above it
     */
    private void visit(Path folder, boolean insideStorage, List<Path> ancestors) throws IOException {
        boolean files = false;
        boolean storageInside = false;
        List<Path> subfolders = new ArrayList<>();
        try (DirectoryStream<Path> children = Files.newDirectoryStream(folder)) {
            for (Path child : children) {
                String name = child.getFileName().toString();
                boolean storageName = WorldGuard.isStorageFolderName(name);
                if (REGION_FILE.matcher(name).matches()) {
                    files = true;
                } else if (Files.isDirectory(child)) {
                    subfolders.add(child);
                    storageInside |= storageName;
                } else {
                    if (!insideStorage || storageName) {
                        requireReachable(child);
                    }
                    files |= Files.isRegularFile(child, LinkOption.NOFOLLOW_LINKS);
                }
            }
        } catch (java.nio.file.DirectoryIteratorException e) {
            throw e.getCause();
        }
        if (!folder.equals(dimensions) && WorldGuard.isStorageFolderName(folder.getFileName().toString())) {
            // A storage folder of its parent, unless it is only a part of the path of dimensions below it.
            Path parent = folder.getParent();
            boolean namespaceOnly = dimensions.relativize(parent).getNameCount() < 2; // dimensions/<namespace>
            if (files || !storageInside && !namespaceOnly) {
                found.add(parent);
            }
        }
        for (Path child : subfolders) {
            boolean storageName = WorldGuard.isStorageFolderName(child.getFileName().toString());
            try {
                Path real = child.toRealPath();
                if (!ancestors.contains(real)) {
                    List<Path> above = new ArrayList<>(ancestors);
                    above.add(real);
                    visit(child, insideStorage || storageName, above);
                }
            } catch (NoSuchFileException | NotDirectoryException vanished) {
                // nothing there any more
            } catch (IOException e) {
                if (!insideStorage || storageName) {
                    throw e;
                }
            }
        }
    }
}
