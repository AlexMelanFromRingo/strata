package org.alex_melan.strata.plugin;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Enumeration;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Loads the classes of the plugin jar that region I/O needs while the plugin is enabled.
 *
 * <p>Paper disables plugins, and closes their class loaders, before it saves the worlds and closes their region files
 * on shutdown ({@code MinecraftServer.stopServer}: {@code disablePlugins()} comes before {@code saveAllChunks}). Strata's
 * region files are still in use then; a class they had not needed before (an exception path, the quarantine) could no
 * longer be loaded, and the final save would fail. Classes that are already loaded keep working after the loader is
 * closed.
 */
final class ClassPreloader {

    private ClassPreloader() {}

    /**
     * Loads (without initializing) every class of the jar under one of {@code packages} (internal form, e.g.
     * {@code org/alex_melan/strata/}).
     *
     * @return the number of classes loaded; classes that cannot be loaded here (they need what this server does not
     *     have) are skipped
     */
    static int preload(Path jar, ClassLoader loader, List<String> packages) throws IOException {
        int loaded = 0;
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                String name = entries.nextElement().getName();
                if (!name.endsWith(".class") || name.startsWith("META-INF/") || name.endsWith("module-info.class")
                        || packages.stream().noneMatch(name::startsWith)) {
                    continue;
                }
                String className = name.substring(0, name.length() - ".class".length()).replace('/', '.');
                try {
                    Class.forName(className, false, loader);
                    loaded++;
                } catch (ClassNotFoundException | LinkageError e) {
                    // Not usable on this server (e.g. compiled against another Paper version); never needed here.
                }
            }
        }
        return loaded;
    }
}
