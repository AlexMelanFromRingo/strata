package org.alex_melan.strata.live;

import java.io.IOException;
import java.io.OutputStream;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.stream.Stream;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;

/**
 * A tiny Bukkit plugin, compiled by the test against the server's own API jars, that stands in for a world manager
 * (Multiverse and the like): one tick after the start it creates the world named by the JVM property
 * {@code strata.live.createWorld} with {@code WorldCreator.createWorld()} and logs {@code created world <name>}.
 */
final class HelperPlugin {

    private static final String SOURCE = """
            package strata.livehelper;

            public final class Helper extends org.bukkit.plugin.java.JavaPlugin {
                @Override
                public void onEnable() {
                    if (System.getProperty("strata.live.exportAs") != null) {
                        getServer().getScheduler().runTaskLater(this, this::exportWithoutAndWithPermission, 20L);
                    }
                    String name = System.getProperty("strata.live.createWorld");
                    if (name == null) {
                        return;
                    }
                    getServer().getScheduler().runTaskLater(this, () -> {
                        getLogger().info("creating world " + name);
                        org.bukkit.World w = new org.bukkit.WorldCreator(name).createWorld();
                        getLogger().info("created world " + name + " at " + (w == null ? "null" : w.getWorldPath()));
                    }, 20L);
                }

                private void exportWithoutAndWithPermission() {
                    org.bukkit.World w = getServer().getWorlds().get(0);
                    java.nio.file.Path exported = java.nio.file.Path.of("world/strata/export");
                    org.bukkit.entity.Entity sender =
                            w.spawn(w.getSpawnLocation(), org.bukkit.entity.ArmorStand.class);
                    getServer().dispatchCommand(sender, "strata export world region 0 0");
                    getLogger().info("dispatched without strata.admin");
                    getServer().getScheduler().runTaskLater(this, () -> {
                        getLogger().info("after the command without strata.admin: exported="
                                + java.nio.file.Files.exists(exported));
                        sender.addAttachment(this, "strata.admin", true);
                        getServer().dispatchCommand(sender, "strata export world region 0 0");
                        getLogger().info("dispatched with strata.admin");
                        sender.remove();
                    }, 100L);
                }
            }
            """;

    /** A main class that calls Paperclip after clearing {@code sun.java.command}, as if no launcher had set it. */
    static final String LAUNCHER = "strata.livehelper.NoCommandLine";

    private static final String LAUNCHER_SOURCE = """
            package strata.livehelper;

            public final class NoCommandLine {
                public static void main(String[] args) throws Exception {
                    System.clearProperty("sun.java.command");
                    Class.forName("io.papermc.paperclip.Main").getMethod("main", String[].class)
                            .invoke(null, (Object) args);
                }
            }
            """;

    private static final String PLUGIN_YML = """
            name: StrataLiveHelper
            version: '1'
            main: strata.livehelper.Helper
            api-version: '26.1'
            """;

    private HelperPlugin() {}

    /** Builds the plugin jar into {@code target}, compiling against every jar of the Paperclip cache. */
    static void build(Path paperCache, Path work, Path target) throws IOException {
        compile(paperCache, work, target, "strata/livehelper/Helper.java", SOURCE, PLUGIN_YML);
    }

    /** Compiles {@link #LAUNCHER} below {@code work}; returns the classes folder. */
    static Path launcher(Path work) throws IOException {
        return javac(work, "strata/livehelper/NoCommandLine.java", LAUNCHER_SOURCE, List.of());
    }

    /**
     * Compiles one plugin class ({@code source}, at {@code sourcePath} below the source root, e.g.
     * {@code strata/livehelper/Helper.java}) against every jar of the Paperclip cache and packs it with
     * {@code pluginYml} into the jar {@code target}.
     */
    static void compile(Path paperCache, Path work, Path target, String sourcePath, String source, String pluginYml)
            throws IOException {
        List<String> jars = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(paperCache.resolve("libraries"))) {
            walk.filter(p -> p.toString().endsWith(".jar")).forEach(p -> jars.add(p.toString()));
        }
        Path classes = javac(work, sourcePath, source, jars);
        Files.createDirectories(target.getParent());
        try (JarOutputStream jar = new JarOutputStream(Files.newOutputStream(target))) {
            jar.putNextEntry(new JarEntry("plugin.yml"));
            jar.write(pluginYml.getBytes(StandardCharsets.UTF_8));
            jar.closeEntry();
            try (Stream<Path> walk = Files.walk(classes)) {
                for (Path p : (Iterable<Path>) walk.filter(Files::isRegularFile)::iterator) {
                    jar.putNextEntry(new JarEntry(classes.relativize(p).toString().replace('\\', '/')));
                    jar.write(Files.readAllBytes(p));
                    jar.closeEntry();
                }
            }
        }
    }

    /** Compiles one source file below {@code work}; returns the classes folder. */
    private static Path javac(Path work, String sourcePath, String source, List<String> classpath)
            throws IOException {
        Path src = work.resolve("src").resolve(sourcePath);
        Path classes = work.resolve("classes");
        Files.createDirectories(src.getParent());
        Files.createDirectories(classes);
        Files.writeString(src, source);
        JavaCompiler javac = ToolProvider.getSystemJavaCompiler();
        StringWriter out = new StringWriter();
        List<String> args = List.of("-proc:none", "-d", classes.toString(), "-cp",
                String.join(java.io.File.pathSeparator, classpath), src.toString());
        int code = javac.run(null, new WriterStream(out), new WriterStream(out), args.toArray(String[]::new));
        if (code != 0) {
            throw new IOException("compiling " + sourcePath + " failed:\n" + out);
        }
        return classes;
    }

    /** javac's output into a StringWriter. */
    private static final class WriterStream extends OutputStream {
        private final StringWriter target;

        WriterStream(StringWriter target) {
            this.target = target;
        }

        @Override
        public void write(int b) {
            target.write(b);
        }
    }
}
