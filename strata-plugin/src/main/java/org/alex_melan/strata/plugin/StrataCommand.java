package org.alex_melan.strata.plugin;

import io.papermc.paper.command.brigadier.BasicCommand;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.alex_melan.strata.format.StorageType;
import org.bukkit.Bukkit;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;
import org.jspecify.annotations.Nullable;

/**
 * {@code /strata status | export <world> <type> <x> <z> | verify <world>} (permission {@code strata.admin}). Paper
 * plugins cannot declare commands in {@code paper-plugin.yml}; {@link StrataPlugin} registers this one through
 * {@code LifecycleEvents.COMMANDS}. Export and verify read whole regions, so they run off the main thread.
 *
 * <p>With {@code debug: true} in {@code config.yml} (a developer switch, not in the shipped file) there is also
 * {@code /strata debug pregen <world> <radiusChunks> [rewrite] [rate <chunksPerTick>]} ({@link DebugPregen}), which
 * the live tests and the measurements use.
 */
final class StrataCommand implements BasicCommand {

    static final String PERMISSION = "strata.admin";
    private static final List<String> SUBCOMMANDS = List.of("status", "export", "verify");

    private final Plugin plugin;
    private final StrataBackend backend;
    private final Logger log;
    /** {@code debug: true} in {@code config.yml}: {@code /strata debug ...} exists. */
    private final boolean debug;
    /** The lines of {@code status} that are not about one world. */
    private final Supplier<List<String>> general;

    StrataCommand(Plugin plugin, StrataBackend backend, Logger log, boolean debug, Supplier<List<String>> general) {
        this.plugin = Objects.requireNonNull(plugin, "plugin");
        this.backend = Objects.requireNonNull(backend, "backend");
        this.log = Objects.requireNonNull(log, "log");
        this.debug = debug;
        this.general = Objects.requireNonNull(general, "general");
    }

    /** Whether {@code config.yml} switches the developer commands on: only a literal {@code debug: true} does. */
    static boolean debugEnabled(ConfigurationSection config) {
        return Boolean.TRUE.equals(config.get("debug"));
    }

    @Override
    public String permission() {
        return PERMISSION;
    }

    @Override
    public void execute(CommandSourceStack source, String[] args) {
        CommandSender sender = source.getSender();
        String sub = args.length == 0 ? "" : args[0].toLowerCase(Locale.ROOT);
        switch (sub) {
            case "status" -> {
                general.get().forEach(sender::sendPlainMessage);
                statusLines(backend.worlds()).forEach(sender::sendPlainMessage);
            }
            case "export" -> export(sender, args);
            case "verify" -> verify(sender, args);
            case "debug" -> {
                if (debug) {
                    debug(sender, args);
                } else {
                    usage(sender);
                }
            }
            default -> usage(sender);
        }
    }

    private static void usage(CommandSender sender) {
        sender.sendPlainMessage("Usage: /strata status | export <world> <region|entities|poi> <x> <z>"
                + " | verify <world>");
    }

    @Override
    public Collection<String> suggest(CommandSourceStack source, String[] args) {
        if (args.length <= 1) {
            String prefix = args.length == 0 ? "" : args[0].toLowerCase(Locale.ROOT);
            List<String> subcommands = debug ? List.of("status", "export", "verify", "debug") : SUBCOMMANDS;
            return subcommands.stream().filter(s -> s.startsWith(prefix)).toList();
        }
        String sub = args[0].toLowerCase(Locale.ROOT);
        if (debug && sub.equals("debug")) {
            if (args.length == 2) {
                return List.of("pregen");
            }
            if (args.length == 3) {
                return worldNames(args[2]);
            }
            return args.length == 5 ? List.of("rewrite") : List.of();
        }
        if (args.length == 2 && (sub.equals("export") || sub.equals("verify"))) {
            return worldNames(args[1]);
        }
        if (args.length == 3 && sub.equals("export")) {
            return List.of("region", "entities", "poi");
        }
        return List.of();
    }

    private static List<String> worldNames(String prefix) {
        return Bukkit.getWorlds().stream().map(World::getName)
                .filter(n -> n.toLowerCase(Locale.ROOT).startsWith(prefix.toLowerCase(Locale.ROOT))).toList();
    }

    /** {@code /strata debug pregen <world> <radiusChunks> [rewrite] [rate <chunksPerTick>]}: {@link DebugPregen}. */
    private void debug(CommandSender sender, String[] args) {
        PregenOptions options = args.length >= 4 && args[1].equalsIgnoreCase("pregen")
                ? PregenOptions.parse(Arrays.asList(args).subList(4, args.length)) : null;
        if (options == null) {
            sender.sendPlainMessage(
                    "Usage: /strata debug pregen <world> <radiusChunks> [rewrite] [rate <chunksPerTick>]");
            return;
        }
        boolean rewrite = options.rewrite();
        World world = Bukkit.getWorld(args[2]);
        if (world == null) {
            sender.sendPlainMessage("No world named '" + args[2] + "'");
            return;
        }
        int radius;
        try {
            radius = Integer.parseInt(args[3]);
        } catch (NumberFormatException e) {
            radius = -1;
        }
        if (radius < 0 || radius > 1000) {
            sender.sendPlainMessage("The radius must be a whole number of chunks from 0 to 1000");
            return;
        }
        // Every line goes to the log too: the live tests read it there.
        Consumer<String> report = line -> {
            log.info(line);
            if (!(sender instanceof org.bukkit.command.ConsoleCommandSender)) {
                sender.sendPlainMessage(line);
            }
        };
        NamespacedKey key = new NamespacedKey(plugin, "debug_rewrite");
        DebugPregen pregen = new DebugPregen(world.getName(), radius, options.perTick(), world::getChunkAtAsync,
                rewrite ? chunk -> chunk.getPersistentDataContainer().set(key, PersistentDataType.LONG,
                        System.currentTimeMillis()) : null, report, System::nanoTime);
        report.accept("debug pregen " + world.getName() + ": " + pregen.total() + " chunks (radius " + radius
                + (rewrite ? ", rewrite" : "")
                + (options.perTick() > 0 ? ", rate " + options.perTick() + " per tick" : "") + ")");
        Bukkit.getScheduler().runTaskTimer(plugin, task -> {
            if (!pregen.tick()) {
                return;
            }
            task.cancel();
            report.accept(pregen.windowLine()); // before the unload below: it must not count as a pregen tick
            int[] b = pregen.bounds();
            long unloaded = 0;
            for (int x = b[0]; x <= b[2]; x++) {
                for (int z = b[1]; z <= b[3]; z++) {
                    if (world.isChunkLoaded(x, z) && world.unloadChunk(x, z, true)) {
                        unloaded++;
                    }
                }
            }
            report.accept(pregen.summary(unloaded));
        }, 1L, 1L);
    }

    /**
     * The words after the radius of {@code /strata debug pregen}: {@code rewrite} and {@code rate <n>} (1..1000), each
     * at most once, in any order.
     *
     * @param perTick loads started per tick at most; 0 for no limit
     */
    record PregenOptions(boolean rewrite, int perTick) {

        /** The options, or null if the words are not valid. */
        static @Nullable PregenOptions parse(List<String> words) {
            boolean rewrite = false;
            int perTick = 0;
            for (int i = 0; i < words.size(); i++) {
                String word = words.get(i);
                if (word.equalsIgnoreCase("rewrite") && !rewrite) {
                    rewrite = true;
                } else if (word.equalsIgnoreCase("rate") && perTick == 0 && i + 1 < words.size()) {
                    try {
                        perTick = Integer.parseInt(words.get(++i));
                    } catch (NumberFormatException e) {
                        return null;
                    }
                    if (perTick < 1 || perTick > 1000) {
                        return null;
                    }
                } else {
                    return null;
                }
            }
            return new PregenOptions(rewrite, perTick);
        }
    }

    private void export(CommandSender sender, String[] args) {
        if (args.length != 5) {
            sender.sendPlainMessage("Usage: /strata export <world> <region|entities|poi> <regionX> <regionZ>");
            return;
        }
        Optional<StorageType> type = StorageType.fromDirName(args[2].toLowerCase(Locale.ROOT));
        int x;
        int z;
        try {
            x = Integer.parseInt(args[3]);
            z = Integer.parseInt(args[4]);
        } catch (NumberFormatException e) {
            sender.sendPlainMessage("Region coordinates must be whole numbers, e.g. /strata export world region 0 -1");
            return;
        }
        if (type.isEmpty()) {
            sender.sendPlainMessage("Storage type must be region, entities or poi");
            return;
        }
        Optional<Target> target = target(sender, args[1]);
        if (target.isEmpty()) {
            return;
        }
        Path storageDir = target.get().dimension().resolve(type.get().dirName());
        sender.sendPlainMessage("Exporting " + type.get().dirName() + " r." + x + "." + z + " of '" + args[1] + "'...");
        async(sender, reply -> {
            OnlineExport.Result result = OnlineExport.export(target.get().world(), storageDir, type.get(), x, z);
            reply.accept(result.mca() == null ? "The region holds no chunks; nothing was written"
                    : "Exported " + result.chunks() + " chunks to " + result.mca());
        });
    }

    private void verify(CommandSender sender, String[] args) {
        if (args.length != 2) {
            sender.sendPlainMessage("Usage: /strata verify <world>");
            return;
        }
        Optional<Target> target = target(sender, args[1]);
        if (target.isEmpty()) {
            return;
        }
        sender.sendPlainMessage("Verifying every Strata chunk of '" + args[1] + "'...");
        async(sender, reply -> {
            OnlineVerify.Report report = OnlineVerify.verify(target.get().world());
            int shown = 0;
            for (String problem : report.problems()) {
                if (shown++ == 20) {
                    reply.accept("... and " + (report.problems().size() - 20) + " more (see the server log)");
                    break;
                }
                reply.accept(problem);
            }
            report.problems().forEach(p -> log.warning("verify: " + p));
            reply.accept((report.corrupt() == 0 ? "OK: " : "PROBLEMS: ") + report.regions() + " region files, "
                    + report.chunks() + " chunks verified, " + report.corrupt() + " unreadable");
        });
    }

    private record Target(WorldBackend world, Path dimension) {}

    private Optional<Target> target(CommandSender sender, String name) {
        World world = Bukkit.getWorld(name);
        if (world == null) {
            sender.sendPlainMessage("No world named '" + name + "'");
            return Optional.empty();
        }
        Path dimension = world.getWorldPath().toAbsolutePath().normalize();
        Optional<WorldBackend> backendOf = backend.existingWorld(StrataBackend.worldRootOf(dimension));
        if (backendOf.isEmpty()) {
            sender.sendPlainMessage("Strata is not active in world '" + name + "'");
            return Optional.empty();
        }
        return Optional.of(new Target(backendOf.get(), dimension));
    }

    @FunctionalInterface
    private interface Job {
        void run(Consumer<String> reply) throws Exception;
    }

    /** Runs a job off the main thread; its replies are delivered on the main thread. */
    private void async(CommandSender sender, Job job) {
        Consumer<String> reply = line -> Bukkit.getScheduler().runTask(plugin, () -> sender.sendPlainMessage(line));
        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
            try {
                job.run(reply);
            } catch (Exception e) {
                log.log(Level.WARNING, "/strata failed", e);
                reply.accept("Failed: " + Quarantine.message(e));
            }
        });
    }

    /** {@code /strata status} after its general lines: one block per world (spec 6.10). */
    static List<String> statusLines(List<WorldBackend> worlds) {
        List<String> lines = new ArrayList<>();
        if (worlds.isEmpty()) {
            lines.add("Strata is not active in any world");
            return lines;
        }
        for (WorldBackend world : worlds) {
            WorldMetrics.Snapshot m = world.metrics().snapshot();
            Path name = world.root().getFileName();
            lines.add("World " + (name == null ? world.root() : name) + ": mode " + world.mode() + ", "
                    + world.openRegions() + " open region files");
            lines.add("  chunks: " + m.read() + " read, " + m.written() + " written, " + m.generated() + " generated");
            lines.add("  bytes written: " + bytes(m.bytesRaw()) + " NBT -> " + bytes(m.bytesEncoded()) + " stored"
                    + (m.bytesEncoded() > 0
                            ? String.format(Locale.ROOT, " (%.2fx)", (double) m.bytesRaw() / m.bytesEncoded()) : ""));
            lines.add("  encode p50/p99: " + millis(m.encodeP50Nanos()) + " / " + millis(m.encodeP99Nanos())
                    + " (" + m.encodes() + "), decode p50/p99: " + millis(m.decodeP50Nanos()) + " / "
                    + millis(m.decodeP99Nanos()) + " (" + m.decodes() + ")");
            if (m.recompressed() > 0) {
                lines.add("  recompressed: " + m.recompressed() + " chunks, " + bytes(m.recompressedFrom()) + " -> "
                        + bytes(m.recompressedTo()) + String.format(Locale.ROOT, " (%.2fx)",
                                (double) m.recompressedFrom() / m.recompressedTo()));
            }
            if (m.imported() > 0) {
                lines.add("  moved from .mca files: " + m.imported() + " chunks");
            }
            lines.add("  errors: " + m.errors() + ", quarantined: " + m.quarantined()
                    + (m.quarantined() > 0 ? " (see " + world.root().resolve("strata/quarantine") + ")" : ""));
        }
        return lines;
    }

    private static String bytes(long n) {
        if (n < 1024) {
            return n + " B";
        }
        String[] units = {"KiB", "MiB", "GiB", "TiB"};
        double v = n;
        int unit = -1;
        while (v >= 1024 && unit < units.length - 1) {
            v /= 1024;
            unit++;
        }
        return String.format(Locale.ROOT, "%.1f %s", v, units[unit]);
    }

    private static String millis(long nanos) {
        return String.format(Locale.ROOT, "%.2f ms", nanos / 1_000_000.0);
    }
}
