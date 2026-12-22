package org.alex_melan.strata.plugin;

import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.SequencedSet;

/**
 * The names a world goes by in the setting {@code worlds}, told by its folder. The bootstrapper, which runs before
 * Bukkit has any world, knows nothing else; the plugin accepts these names besides Bukkit's own one, so that both give
 * the same answer to "is this world listed?".
 *
 * <p>The folder {@code dimensions/<namespace>/<path>} is the world Paper names after it ({@code PaperWorldLoader}): the
 * main world for {@code minecraft:overworld}, {@code <main>_nether}, {@code <main>_the_end},
 * {@code <main>_<namespace>_<path>} for other dimensions of data packs, and for worlds of plugins a name of their choice,
 * whose default key is {@code minecraft:<name>} in lower case with {@code _} for a space ({@code WorldCreator};
 * {@link StrataConfig#appliesTo} compares names the same way). A path may have several parts
 * ({@code dimensions/foo/bar/baz}, ruling R34): it is also matched with {@code _} for {@code /} and by its last part.
 */
final class WorldNames {

    private WorldNames() {}

    /** {@link #of(Path, String, Path)} for a main world whose name is that of its folder. */
    static List<String> of(Path root, Path folder) {
        return of(root, String.valueOf(root.getFileName()), folder);
    }

    /**
     * The names of the world whose region files are in the storage folders of {@code folder}, the best one first.
     *
     * @param root the main world's folder
     * @param levelName the main world's name ({@code level-name}, which may be a path)
     * @param folder a dimension folder in {@code root}, or {@code root} itself (the main world in the old layout)
     */
    static List<String> of(Path root, String levelName, Path folder) {
        SequencedSet<String> names = new LinkedHashSet<>();
        Path relative = root.toAbsolutePath().normalize().relativize(folder.toAbsolutePath().normalize());
        String path = relative.toString().replace('\\', '/');
        for (String main : List.of(levelName, String.valueOf(root.getFileName()))) {
            switch (path) {
                case "", "dimensions/minecraft/overworld" -> names.add(main);
                case "DIM-1", "dimensions/minecraft/the_nether" -> names.add(main + "_nether");
                case "DIM1", "dimensions/minecraft/the_end" -> names.add(main + "_the_end");
                default -> {
                    if (path.startsWith("dimensions/")) {
                        addOther(names, main, path.substring("dimensions/".length()));
                    } else {
                        names.add(path);
                    }
                }
            }
        }
        return List.copyOf(names);
    }

    private static void addOther(SequencedSet<String> names, String main, String key) {
        int slash = key.indexOf('/');
        if (slash < 0) { // dimensions/<namespace>/region: no path at all
            names.add(main + "_" + key);
            names.add(key);
            return;
        }
        String namespace = key.substring(0, slash);
        String path = key.substring(slash + 1);
        if (path.contains("/")) {
            String flat = path.replace('/', '_');
            names.add(main + "_" + namespace + "_" + path);
            names.add(path);
            names.add(main + "_" + namespace + "_" + flat);
            names.add(flat);
            names.add(path.substring(path.lastIndexOf('/') + 1));
        } else {
            names.add(path);
            names.add(main + "_" + namespace + "_" + path);
        }
    }
}
