package org.alex_melan.strata.cli;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.Properties;
import org.alex_melan.strata.format.guard.WorldGuard;

/**
 * World folders that a server of a version before 26 kept beside its main world: {@code world_nether},
 * {@code world_the_end}, the worlds of plugins. At its first start (or when a plugin creates the world), Paper 26.x
 * moves the region files of such a folder into the main world, then reads its {@code level.dat} and deletes the folder.
 * It refuses the {@code level.dat} of a protected world, with the regions already moved, at every start; and the folder
 * takes along the dictionaries that its chunks need. So such a folder must not be converted before Paper has imported it.
 */
final class SeparateWorld {

    private static final List<String> SUFFIXES = List.of("_nether", "_the_end");

    private SeparateWorld() {}

    /**
     * The main world that Paper 26.x would import {@code root} into, as far as the folder and its neighbours tell; empty
     * if it is a main world itself.
     */
    static Optional<Path> mainWorldOf(Path root) {
        Path folder = root.toAbsolutePath().normalize();
        Path parent = folder.getParent();
        if (parent == null || Files.isDirectory(folder.resolve("dimensions/minecraft/overworld"))) {
            return Optional.empty(); // the layout of 26.x, which only a main world has
        }
        String name = folder.getFileName().toString();
        for (String suffix : SUFFIXES) {
            if (name.endsWith(suffix) && name.length() > suffix.length()) {
                Path main = parent.resolve(name.substring(0, name.length() - suffix.length()));
                if (isWorld(main)) {
                    return Optional.of(main);
                }
            }
        }
        return levelName(parent.resolve("server.properties")).flatMap(level -> {
            try {
                Path main = parent.resolve(level).normalize();
                return isWorld(main) && !Files.isSameFile(main, folder) ? Optional.of(main) : Optional.empty();
            } catch (IOException | InvalidPathException e) {
                return Optional.empty();
            }
        });
    }

    private static boolean isWorld(Path folder) {
        return Files.isRegularFile(folder.resolve(WorldGuard.LEVEL_DAT))
                || Files.isRegularFile(folder.resolve(WorldGuard.LEVEL_DAT_OLD));
    }

    private static Optional<String> levelName(Path serverProperties) {
        Properties properties = new Properties();
        try (InputStream in = Files.newInputStream(serverProperties)) {
            properties.load(in);
        } catch (IOException | IllegalArgumentException e) {
            return Optional.empty(); // the world is not in a server's folder
        }
        return Optional.ofNullable(properties.getProperty("level-name")).filter(level -> !level.isBlank());
    }
}
