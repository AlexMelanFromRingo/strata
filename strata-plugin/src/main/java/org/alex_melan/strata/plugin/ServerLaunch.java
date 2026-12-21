package org.alex_melan.strata.plugin;

import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Properties;
import joptsimple.OptionException;
import joptsimple.OptionParser;
import joptsimple.OptionSet;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.jspecify.annotations.Nullable;

/**
 * How this server was started, as far as the world guard needs it (spec 6.6): which world it opens first (the one
 * whose {@code level.dat} Paper checks before any plugin is enabled) and whether it was told to upgrade worlds.
 *
 * <p>The bootstrapper runs before Paper has kept its parsed options anywhere a plugin can reach, so they are read again
 * here, the way Paper reads them (Paper 26.1.2 and 26.3, {@code org.bukkit.craftbukkit.Main} and
 * {@code net.minecraft.server.Main}):
 *
 * <ul>
 *   <li>the arguments are parsed with Paper's own parser library (jopt-simple, part of the server) and the same option
 *       names, so abbreviations ({@code --force}), single-dash long options and {@code -wname} mean what they mean to
 *       Paper; options this list does not know are ignored;
 *   <li>the world name is {@code --world}/{@code -w}/{@code --level-name}, else {@code level-name} of the properties
 *       file ({@code --config}, default {@code server.properties}; UTF-8, ISO-8859-1 if that fails, as Paper), else
 *       {@code world};
 *   <li>the world container is {@code --universe}/{@code -W}/{@code --world-dir}/{@code --world-container}, else
 *       {@code settings.world-container} of {@code bukkit.yml} ({@code --bukkit-settings}), else the working folder.
 * </ul>
 *
 * <h2>The arguments of this JVM</h2>
 *
 * <p>Neither Paper nor the JDK hands them to a plugin. {@link #programArguments} takes them from the process command
 * line ({@link ProcessHandle.Info#arguments()}, exact on Linux and macOS, where it reads the real argument vector)
 * and the launcher's {@code sun.java.command} property ({@code <jar or main class> <arguments joined by spaces>}):
 * the program arguments are the tail of the command line that, joined by spaces, is {@code sun.java.command}. When
 * the two do not match (Windows, where the process arguments are not available; {@code @argfiles}), the property is
 * split at spaces: an argument with a space in it is then split as well, which can only make a {@code --world} name
 * wrong (the world is then not found, and a protected world stays protected). Without {@code sun.java.command} (a JVM
 * that was not started by the {@code java} launcher) the arguments are unknown.
 *
 * <p><b>Known limits (accepted, ruling T12-a):</b> the space split is used on Windows, with {@code @argfiles}, and
 * when the command line is longer than the page of {@code /proc/self/cmdline} the JDK reads; a {@code --world} or
 * {@code --universe} value with spaces may then be misread (normally: the world stays armed and the server refuses it;
 * in a contrived case another folder named like the first word is disarmed, and armed again when the JVM exits).
 * Paper's parser (jopt-simple) must be visible to the plugin's class loader at bootstrap time. The JVM flags
 * {@code -DMC_DEBUG_ENABLED -DMC_DEBUG_OPEN_INCOMPATIBLE_WORLDS} make Minecraft skip the series check altogether.
 *
 * @param worldRoot the folder of the world the server opens first: container / world name, relative to the working
 *     folder unless absolute
 * @param levelName the world name
 * @param upgradeOptions which of {@code forceUpgrade}, {@code eraseCache}, {@code recreateRegionFiles} were given
 */
record ServerLaunch(Path worldRoot, String levelName, List<String> upgradeOptions) {

    /** Options that make Minecraft rewrite every region of a world, which it does without knowing Strata's files. */
    static final List<String> UPGRADE_OPTIONS = List.of("forceUpgrade", "eraseCache", "recreateRegionFiles");

    /** The command line or the files it points to cannot be read: which world the server opens is not known. */
    static final class UnknownLaunchException extends Exception {
        private static final long serialVersionUID = 1L;

        UnknownLaunchException(String message) {
            super(message);
        }

        UnknownLaunchException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    ServerLaunch {
        Objects.requireNonNull(worldRoot, "worldRoot");
        Objects.requireNonNull(levelName, "levelName");
        upgradeOptions = List.copyOf(upgradeOptions);
    }

    /** Whether the server was told to upgrade (rewrite) its worlds. */
    boolean upgrades() {
        return !upgradeOptions.isEmpty();
    }

    /** The launch of this JVM, relative to its working folder. */
    static ServerLaunch current() throws UnknownLaunchException {
        List<String> arguments = programArguments(ProcessHandle.current().info().arguments(),
                System.getProperty("sun.java.command"))
                .orElseThrow(() -> new UnknownLaunchException("the command line of this Java process cannot be read"
                        + " (no sun.java.command: the JVM was not started by the java launcher)"));
        return resolve(arguments, Path.of(""));
    }

    /**
     * The program arguments (after the jar or main class) of a JVM, from its process arguments (everything after the
     * executable, JVM options included; empty if unknown) and its {@code sun.java.command} property. See the class
     * description.
     *
     * @return empty if {@code sunJavaCommand} is null or blank
     */
    static Optional<List<String>> programArguments(Optional<String[]> processArguments,
            @Nullable String sunJavaCommand) {
        if (sunJavaCommand == null || sunJavaCommand.isBlank()) {
            return Optional.empty();
        }
        if (processArguments.isPresent()) {
            String[] args = processArguments.get();
            // At most one suffix can match: each shorter suffix joins to a strictly shorter string.
            for (int start = args.length - 1; start >= 0; start--) {
                if (String.join(" ", Arrays.asList(args).subList(start, args.length)).equals(sunJavaCommand)) {
                    return Optional.of(List.copyOf(Arrays.asList(args).subList(start + 1, args.length)));
                }
            }
        }
        List<String> words = new ArrayList<>(Arrays.asList(sunJavaCommand.trim().split(" +")));
        words.removeFirst(); // the jar or the main class
        return Optional.of(List.copyOf(words));
    }

    /**
     * Applies Paper's rules (see the class description) to {@code arguments}, reading the files they name relative to
     * {@code workingFolder}.
     *
     * @throws UnknownLaunchException if the arguments are not valid for Paper (an option without its value) or
     *     {@code bukkit.yml} cannot be read
     */
    static ServerLaunch resolve(List<String> arguments, Path workingFolder) throws UnknownLaunchException {
        String levelName;
        Path container;
        List<String> upgrades;
        try {
            OptionSet options = paperParser().parse(arguments.toArray(String[]::new));
            // valueOf throws for an option given twice, as it does in Paper (which then does not start)
            levelName = options.has("world") ? (String) options.valueOf("world")
                    : levelNameIn(workingFolder.resolve((String) options.valueOf("config")));
            container = options.has("universe") ? workingFolder.resolve((String) options.valueOf("universe"))
                    : workingFolder.resolve(worldContainerIn(workingFolder.resolve(
                            (String) options.valueOf("bukkit-settings"))));
            upgrades = UPGRADE_OPTIONS.stream().filter(options::has).toList();
        } catch (OptionException e) {
            throw new UnknownLaunchException("the server's arguments " + arguments + " cannot be read: "
                    + e.getMessage(), e);
        }
        return new ServerLaunch(container.resolve(levelName).normalize(), levelName, upgrades);
    }

    /** The options of Paper's {@code org.bukkit.craftbukkit.Main} (identical in 26.1.2 and 26.3), all as strings. */
    private static OptionParser paperParser() {
        OptionParser p = new OptionParser();
        p.allowsUnrecognizedOptions();
        p.acceptsAll(List.of("?", "help"));
        p.acceptsAll(List.of("c", "config")).withRequiredArg().defaultsTo("server.properties");
        p.acceptsAll(List.of("P", "plugins")).withRequiredArg();
        p.acceptsAll(List.of("h", "host", "server-ip")).withRequiredArg();
        p.acceptsAll(List.of("W", "world-dir", "universe", "world-container")).withRequiredArg();
        p.acceptsAll(List.of("w", "world", "level-name")).withRequiredArg();
        p.acceptsAll(List.of("p", "port", "server-port")).withRequiredArg();
        p.accepts("serverId").withRequiredArg();
        p.accepts("jfrProfile");
        p.accepts("pidFile").withRequiredArg();
        p.acceptsAll(List.of("o", "online-mode")).withRequiredArg();
        p.acceptsAll(List.of("s", "size", "max-players")).withRequiredArg();
        p.acceptsAll(List.of("b", "bukkit-settings")).withRequiredArg().defaultsTo("bukkit.yml");
        p.acceptsAll(List.of("C", "commands-settings")).withRequiredArg();
        for (String flag : UPGRADE_OPTIONS) {
            p.accepts(flag);
        }
        for (String flag : List.of("safeMode", "nogui", "nojline", "noconsole", "demo", "bonusChest",
                "initSettings")) {
            p.accepts(flag);
        }
        p.acceptsAll(List.of("v", "version"));
        p.acceptsAll(List.of("S", "spigot-settings")).withRequiredArg();
        p.acceptsAll(List.of("paper-dir", "paper-settings-directory")).withRequiredArg();
        p.acceptsAll(List.of("paper", "paper-settings")).withRequiredArg();
        p.acceptsAll(List.of("add-plugin", "add-extra-plugin-jar")).withRequiredArg();
        p.acceptsAll(List.of("add-plugin-dir", "add-extra-plugin-dir")).withRequiredArg();
        p.accepts("server-name").withRequiredArg();
        return p;
    }

    /**
     * {@code level-name} of a properties file, as {@code net.minecraft.server.dedicated.Settings} reads it: a missing
     * or unreadable file is empty, UTF-8 that does not decode is read as ISO-8859-1.
     */
    private static String levelNameIn(Path file) {
        Properties properties = new Properties();
        if (Files.exists(file)) {
            try {
                try (Reader in = new InputStreamReader(Files.newInputStream(file), StandardCharsets.UTF_8.newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT))) {
                    properties.load(in);
                } catch (CharacterCodingException e) {
                    properties = new Properties();
                    try (Reader in = Files.newBufferedReader(file, StandardCharsets.ISO_8859_1)) {
                        properties.load(in);
                    }
                }
            } catch (IOException | IllegalArgumentException e) {
                properties = new Properties(); // Paper starts with the defaults then
            }
        }
        return properties.getProperty("level-name", "world");
    }

    /** {@code settings.world-container} of {@code bukkit.yml}, {@code "."} if the file or the key is missing. */
    private static String worldContainerIn(Path bukkitYml) throws UnknownLaunchException {
        if (!Files.exists(bukkitYml)) {
            return ".";
        }
        YamlConfiguration yaml = new YamlConfiguration();
        try {
            yaml.load(bukkitYml.toFile());
        } catch (IOException | InvalidConfigurationException e) {
            throw new UnknownLaunchException(bukkitYml + " cannot be read: " + e.getMessage(), e);
        }
        return yaml.getString("settings.world-container", ".");
    }
}
