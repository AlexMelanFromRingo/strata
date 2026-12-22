package org.alex_melan.strata.live;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.alex_melan.strata.format.StorageType;
import org.alex_melan.strata.format.anvil.AnvilRegionReader;
import org.alex_melan.strata.format.anvil.RegionCoords;
import org.alex_melan.strata.format.anvil.RegionFileNames;
import org.alex_melan.strata.format.codec.ChunkCodec;
import org.alex_melan.strata.format.container.ChunkEntry;
import org.alex_melan.strata.format.container.RegionContainer;
import org.alex_melan.strata.format.dict.DictionaryStore;
import org.alex_melan.strata.format.nbt.CompoundTag;
import org.alex_melan.strata.format.nbt.NbtIo;

/** Paths, the CLI, and world/file inspection for the live scenarios. */
final class Live {

    /** {@code <repository>/run}. */
    static final Path RUN = Path.of(required("strata.live.run")).toAbsolutePath().normalize();
    /** Where the scenarios' server folders go. */
    static final Path LIVE = RUN.resolve("live");
    static final Path PLUGIN_JAR = Path.of(required("strata.live.pluginJar"));
    static final Path CLI_JAR = Path.of(required("strata.live.cliJar"));
    static final Path JAVA = Path.of(System.getProperty("java.home"), "bin", "java");

    private Live() {}

    private static String required(String key) {
        String value = System.getProperty(key);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("system property " + key + " is not set: run ./gradlew"
                    + " :strata-live-tests:liveTest");
        }
        return value;
    }

    // --- folders ---------------------------------------------------------------------------------------------------

    /** An empty folder (deleted first if it exists). */
    static Path fresh(Path dir) throws IOException {
        deleteTree(dir);
        Files.createDirectories(dir);
        return dir;
    }

    /**
     * Deletes a folder of the harness ({@link PaperServer#mayDelete}).
     *
     * @throws IOException if it is not one; nothing is deleted then
     */
    static void deleteTree(Path dir) throws IOException {
        if (!PaperServer.mayDelete(dir, RUN)) {
            throw new IOException("refusing to delete " + dir + ": the harness deletes only its own folders, below "
                    + RUN + " (never the folders directly in it, or its cache) or " + RUN.resolveSibling("corpus"));
        }
        if (!Files.exists(dir)) {
            return;
        }
        Files.walkFileTree(dir, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Files.delete(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path d, IOException e) throws IOException {
                Files.delete(d);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    /** Copies a world to a snapshot, which appears only when it is complete. */
    static void snapshot(Path world, Path snapshot) throws IOException {
        Path partial = snapshot.resolveSibling(snapshot.getFileName() + ".partial");
        copyTree(world, fresh(partial));
        deleteTree(snapshot);
        Files.move(partial, snapshot, StandardCopyOption.ATOMIC_MOVE);
    }

    /** Copies a folder tree (a world snapshot), preserving attributes. */
    static void copyTree(Path from, Path to) throws IOException {
        try (Stream<Path> walk = Files.walk(from)) {
            for (Path p : (Iterable<Path>) walk::iterator) {
                Path target = to.resolve(from.relativize(p).toString());
                if (Files.isDirectory(p)) {
                    Files.createDirectories(target);
                } else {
                    Files.copy(p, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES);
                }
            }
        }
    }

    /** Files below {@code dir} whose name ends with {@code suffix}, sorted. */
    static List<Path> files(Path dir, String suffix) throws IOException {
        if (!Files.isDirectory(dir)) {
            return List.of();
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            return walk.filter(Files::isRegularFile).filter(p -> p.getFileName().toString().endsWith(suffix)).sorted()
                    .toList();
        }
    }

    /** Region files ({@code .mca}, {@code .mcc}) below {@code dir}. */
    static List<Path> anvilFiles(Path dir) throws IOException {
        List<Path> all = new ArrayList<>(files(dir, ".mca"));
        all.addAll(files(dir, ".mcc"));
        return all;
    }

    /** sha256 of every {@code .strata} file, by path relative to the world. */
    static Map<String, String> strataHashes(Path world) throws IOException {
        Map<String, String> hashes = new TreeMap<>();
        for (Path p : files(world, ".strata")) {
            hashes.put(world.relativize(p).toString(), PaperServer.sha256(p));
        }
        return hashes;
    }

    /** Total size of the files. */
    static long bytes(List<Path> files) throws IOException {
        long n = 0;
        for (Path p : files) {
            n += Files.size(p);
        }
        return n;
    }

    /** The overworld's storage folder of a type ({@code dimensions/minecraft/overworld/<type>}). */
    static Path overworld(Path world, StorageType type) {
        return world.resolve("dimensions/minecraft/overworld").resolve(type.dirName());
    }

    // --- chunks ----------------------------------------------------------------------------------------------------

    /** A chunk's key: {@code <storage folder relative to the world>|r.<x>.<z>|<index>}. */
    static String key(Path world, Path storageDir, int regionX, int regionZ, int index) {
        return world.relativize(storageDir) + "|r." + regionX + "." + regionZ + "|" + index;
    }

    /** Every live chunk of every {@code .strata} file of the world, decoded, by {@link #key}. */
    static Map<String, byte[]> decodeAllStrata(Path world) throws IOException {
        Map<String, byte[]> chunks = new TreeMap<>();
        DictionaryStore dicts = DictionaryStore.forWorld(world);
        for (Path file : files(world, ".strata")) {
            if (file.startsWith(world.resolve("strata"))) {
                continue;
            }
            RegionCoords r = RegionFileNames.parse(file.getFileName().toString(), "strata").orElseThrow();
            try (RegionContainer c = RegionContainer.openReadOnly(file, r.x(), r.z())) {
                for (int index : c.presentIndexes().toArray()) { // chunks only: tombstones are not "present"
                    chunks.put(key(world, file.getParent(), r.x(), r.z(), index),
                            ChunkCodec.decode(c.read(index % 32, index / 32), dicts));
                }
            }
        }
        return chunks;
    }

    /** The entry of every live chunk of every {@code .strata} file of the world, by {@link #key}. */
    static Map<String, ChunkEntry> strataEntries(Path world) throws IOException {
        Map<String, ChunkEntry> entries = new TreeMap<>();
        for (Path file : strataRegionFiles(world)) {
            RegionCoords r = RegionFileNames.parse(file.getFileName().toString(), "strata").orElseThrow();
            try (RegionContainer c = RegionContainer.openReadOnly(file, r.x(), r.z())) {
                for (int index : c.presentIndexes().toArray()) {
                    entries.put(key(world, file.getParent(), r.x(), r.z(), index),
                            c.entry(index % 32, index / 32).orElseThrow());
                }
            }
        }
        return entries;
    }

    /** Every chunk of every {@code .mca} file of the world (raw NBT), by {@link #key}. */
    static Map<String, byte[]> readAllMca(Path world) throws IOException {
        Map<String, byte[]> chunks = new TreeMap<>();
        for (Path file : files(world, ".mca")) {
            RegionCoords r = RegionFileNames.parse(file.getFileName().toString(), "mca").orElseThrow();
            try (AnvilRegionReader reader = AnvilRegionReader.open(file)) {
                for (int index : reader.presentIndexes().toArray()) {
                    byte[] raw = reader.readRaw(index % 32, index / 32);
                    if (raw != null) {
                        chunks.put(key(world, file.getParent(), r.x(), r.z(), index), raw);
                    }
                }
            }
        }
        return chunks;
    }

    /** The compression ids of the chunks of an {@code .mca} file (2 deflate, 4 lz4). */
    static Set<Integer> compressionIds(Path mca) throws IOException {
        Set<Integer> ids = new TreeSet<>();
        try (java.nio.channels.FileChannel ch = java.nio.channels.FileChannel.open(mca)) {
            java.nio.ByteBuffer header = java.nio.ByteBuffer.allocate(4096);
            ch.read(header, 0);
            for (int i = 0; i < 1024; i++) {
                int sector = header.getInt(i * 4) >>> 8;
                if (sector != 0) {
                    java.nio.ByteBuffer id = java.nio.ByteBuffer.allocate(1);
                    ch.read(id, sector * 4096L + 4);
                    ids.add(id.get(0) & 0xFF);
                }
            }
        }
        return ids;
    }

    /**
     * What a server with Strata in LAZY mode reads, by {@link #key} (the plugin's {@code RegionBridge} rule, which the
     * CLI follows since R17): per slot the latest Strata record wins (a chunk; a tombstone means no chunk, even where
     * the region's {@code .mca} still has one), else the chunk of the region's {@code .mca}. Every slot is visited
     * through {@link RegionContainer#entry}: {@link RegionContainer#presentIndexes} leaves tombstones out.
     *
     * @throws AssertionError if a slot's latest record is corrupted (the world has no defined content there)
     */
    static Map<String, byte[]> effectiveChunks(Path world) throws IOException {
        Map<String, byte[]> chunks = new TreeMap<>(readAllMca(world));
        DictionaryStore dicts = DictionaryStore.forWorld(world);
        for (Path file : strataRegionFiles(world)) {
            RegionCoords r = RegionFileNames.parse(file.getFileName().toString(), "strata").orElseThrow();
            try (RegionContainer c = RegionContainer.openReadOnly(file, r.x(), r.z())) {
                for (int index = 0; index < 1024; index++) {
                    Optional<ChunkEntry> entry = c.entry(index % 32, index / 32);
                    if (entry.isEmpty()) {
                        continue; // no record: the .mca chunk, if any, stays
                    }
                    String key = key(world, file.getParent(), r.x(), r.z(), index);
                    if (entry.get().corrupted()) {
                        throw new AssertionError(key + ": corrupted record");
                    }
                    if (entry.get().tombstone()) {
                        chunks.remove(key);
                    } else {
                        chunks.put(key, ChunkCodec.decode(c.read(index % 32, index / 32), dicts));
                    }
                }
            }
        }
        return chunks;
    }

    /** The slots whose latest Strata record is a tombstone, by {@link #key}. */
    static Set<String> tombstones(Path world) throws IOException {
        Set<String> keys = new TreeSet<>();
        for (Path file : strataRegionFiles(world)) {
            RegionCoords r = RegionFileNames.parse(file.getFileName().toString(), "strata").orElseThrow();
            try (RegionContainer c = RegionContainer.openReadOnly(file, r.x(), r.z())) {
                for (int index = 0; index < 1024; index++) {
                    if (c.entry(index % 32, index / 32).map(ChunkEntry::tombstone).orElse(false)) {
                        keys.add(key(world, file.getParent(), r.x(), r.z(), index));
                    }
                }
            }
        }
        return keys;
    }

    /** The {@code .strata} region files of the world, outside Strata's own folder. */
    private static List<Path> strataRegionFiles(Path world) throws IOException {
        Path own = world.resolve("strata");
        return files(world, ".strata").stream().filter(p -> !p.startsWith(own)).toList();
    }

    /**
     * Whether a {@code .strata} file ends with the checkpoint record its header points to (format v1: checkpoint
     * offset at bytes 20..28 of the file header; record type at byte 4 and body length at bytes 20..24 of a record
     * header). A file without records counts as ending cleanly.
     */
    static boolean endsWithItsCheckpoint(Path file) throws IOException {
        try (java.nio.channels.FileChannel ch = java.nio.channels.FileChannel.open(file)) {
            long size = ch.size();
            if (size <= 64) {
                return true;
            }
            java.nio.ByteBuffer header = java.nio.ByteBuffer.allocate(64);
            ch.read(header, 0);
            long checkpoint = header.getLong(20);
            if (checkpoint <= 0 || checkpoint + 32 > size) {
                return false;
            }
            java.nio.ByteBuffer record = java.nio.ByteBuffer.allocate(32);
            ch.read(record, checkpoint);
            int type = record.get(4) & 0xFF;
            long body = record.getInt(20) & 0xFFFFFFFFL;
            return type == 3 && checkpoint + 32 + body == size;
        }
    }

    static CompoundTag nbt(byte[] raw) {
        try {
            return NbtIo.readNamedRoot(new DataInputStream(new ByteArrayInputStream(raw)));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** The chunk status of a chunk's NBT ({@code Status}), e.g. {@code minecraft:full}. */
    static String status(byte[] raw) {
        return nbt(raw).getString("Status").orElse("");
    }

    // --- the CLI ---------------------------------------------------------------------------------------------------

    record CliResult(int exitCode, String output) {}

    /** Runs {@code strata-cli <args>} (the shadow jar) and returns its exit code and combined output. */
    static CliResult cli(Path logDir, String... args) throws IOException {
        List<String> command = new ArrayList<>(List.of(JAVA.toString(), "-jar", CLI_JAR.toString()));
        command.addAll(List.of(args));
        Path out = Files.createTempFile(logDir, "cli-", ".log");
        Process p = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(out.toFile()).start();
        try {
            if (!p.waitFor(20, TimeUnit.MINUTES)) {
                p.destroyForcibly();
                throw new AssertionError("strata-cli " + String.join(" ", args) + " did not finish");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("interrupted", e);
        }
        String output = Files.readString(out, StandardCharsets.UTF_8);
        Files.writeString(out, "$ " + String.join(" ", command) + "\n" + output + "exit " + p.exitValue() + "\n");
        return new CliResult(p.exitValue(), output);
    }

    // --- /strata status --------------------------------------------------------------------------------------------

    /** The numbers of one world block of {@code /strata status}. */
    record Status(String world, int openRegions, long read, long written, long generated, long errors,
            long quarantined, String text) {}

    private static final Pattern STATUS_WORLD = Pattern.compile("World (\\S+): mode (\\S+), (\\d+) open region files");
    private static final Pattern STATUS_CHUNKS =
            Pattern.compile("chunks: (\\d+) read, (\\d+) written, (\\d+) generated");
    private static final Pattern STATUS_ERRORS = Pattern.compile("errors: (\\d+), quarantined: (\\d+)");

    /** Runs {@code strata status} and parses the block of {@code world}. */
    static Status status(PaperServer server, String world) throws IOException {
        server.command("strata status");
        server.awaitLog(STATUS_ERRORS, Duration.ofMinutes(1));
        PaperServer.sleep(200); // all blocks are printed in one go; let the other worlds' lines arrive
        List<String> lines = server.linesSinceMark();
        for (int i = 0; i < lines.size(); i++) {
            Matcher w = STATUS_WORLD.matcher(lines.get(i));
            if (w.find() && w.group(1).equals(world)) {
                int last = i + 1; // the block's last line is the one with the errors
                while (last < lines.size() && !STATUS_ERRORS.matcher(lines.get(last)).find()) {
                    last++;
                }
                if (last == lines.size()) {
                    throw new AssertionError("unexpected /strata status output:\n" + String.join("\n", lines));
                }
                Matcher c = STATUS_CHUNKS.matcher(lines.get(i + 1));
                Matcher e = STATUS_ERRORS.matcher(lines.get(last));
                if (!c.find() || !e.find()) {
                    throw new AssertionError("unexpected /strata status output:\n" + String.join("\n", lines));
                }
                return new Status(world, Integer.parseInt(w.group(3)), Long.parseLong(c.group(1)),
                        Long.parseLong(c.group(2)), Long.parseLong(c.group(3)), Long.parseLong(e.group(1)),
                        Long.parseLong(e.group(2)), String.join("\n", lines.subList(i, last + 1)));
            }
        }
        throw new AssertionError("no status block for world " + world + ":\n" + String.join("\n", lines));
    }

    // --- debug pregen ----------------------------------------------------------------------------------------------

    private static final Pattern PREGEN_DONE = Pattern.compile(
            "debug pregen (\\S+) done: (\\d+) chunks \\(radius (\\d+)\\) in ([\\d.]+) s, (\\d+) failed");

    record Pregen(long chunks, double seconds, long failed, String line) {}

    /** {@code strata debug pregen <world> <radius> [rewrite]}, waiting for its last line. */
    static Pregen pregen(PaperServer server, String world, int radius, boolean rewrite, Duration timeout)
            throws IOException {
        server.command("strata debug pregen " + world + " " + radius + (rewrite ? " rewrite" : ""));
        var m = server.awaitLog(PREGEN_DONE, timeout);
        return new Pregen(Long.parseLong(m.group(2)), Double.parseDouble(m.group(4)), Long.parseLong(m.group(5)),
                m.group());
    }

    /** {@code save-all flush}, waiting until Paper reports it saved. */
    static void saveAllFlush(PaperServer server) throws IOException {
        server.command("save-all flush");
        server.awaitLog(Pattern.compile("Saved the game|Saved the world"), Duration.ofMinutes(5));
    }

    // --- logs ------------------------------------------------------------------------------------------------------

    /** The JVM's warning about JNI without {@code --enable-native-access} (checklist 15: zstd-jni in the plugin). */
    static final Pattern NATIVE_ACCESS = Pattern.compile("(?i)restricted method|enable-native-access");

    /**
     * Lines that must never appear in any run: class loading failures at shutdown (checklist 8, 11), a bridge used
     * after release (checklist 9), chunk read failures and regeneration (spec 5), a world the guard could not arm,
     * an uncaught exception in a thread, a native-access warning.
     */
    static final List<Pattern> NEVER = List.of(
            Pattern.compile("NoClassDefFoundError|ClassNotFoundException"),
            Pattern.compile("region .* is closed"),
            Pattern.compile("is not open \\(released more often than acquired"),
            Pattern.compile("(?i)failed to (read|load|parse) chunk|couldn'?t load chunk|chunk data will be lost"),
            Pattern.compile("is not protected against servers without Strata"),
            Pattern.compile("Exception in thread"),
            NATIVE_ACCESS);

    /** The lines of {@code text} that match any of {@link #NEVER} or {@code extra}. */
    static List<String> forbidden(List<String> lines, List<Pattern> extra) {
        List<Pattern> all = new ArrayList<>(NEVER);
        all.addAll(extra);
        List<String> bad = new ArrayList<>();
        for (String line : lines) {
            for (Pattern p : all) {
                if (p.matcher(line).find()) {
                    bad.add(line);
                    break;
                }
            }
        }
        return bad;
    }

    /** The lines that match. */
    static List<String> grep(List<String> lines, String regex) {
        Pattern p = Pattern.compile(regex);
        return lines.stream().filter(l -> p.matcher(l).find()).toList();
    }

    static Optional<String> first(List<String> lines, String regex) {
        return grep(lines, regex).stream().findFirst();
    }

    // --- timings ---------------------------------------------------------------------------------------------------

    /** Appends one line to {@code run/live/timings.tsv}. */
    static synchronized void timing(String version, String scenario, String what, double seconds) {
        try {
            Files.createDirectories(LIVE);
            Files.writeString(LIVE.resolve("timings.tsv"), String.format(Locale.ROOT, "%s\t%s\t%s\t%s\t%.2f%n",
                    LocalDateTime.now().withNano(0), version, scenario, what, seconds), StandardOpenOption.CREATE,
                    StandardOpenOption.APPEND);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Appends free text (measurements, observations) to {@code run/live/observations.txt}. */
    static synchronized void note(String version, String scenario, String text) {
        try {
            Files.createDirectories(LIVE);
            Files.writeString(LIVE.resolve("observations.txt"), "[" + LocalDateTime.now().withNano(0) + "] "
                    + version + " " + scenario + ": " + text + "\n", StandardOpenOption.CREATE,
                    StandardOpenOption.APPEND);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
