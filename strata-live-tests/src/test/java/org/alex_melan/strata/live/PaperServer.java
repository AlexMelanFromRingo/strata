package org.alex_melan.strata.live;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.UncheckedIOException;
import java.io.Writer;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.regex.MatchResult;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * One Paper server in its own folder, run as a child process: the jar comes from Paper's download API
 * ({@code fill.papermc.io}) and is cached, sha256-checked, under {@code <run>/cache/paper/}; Paperclip's patched jar
 * and libraries are kept next to it ({@code -DbundlerRepoDir}), so they are shared by every server folder.
 *
 * <p>The server folder gets {@code eula=true} (the customer accepted Mojang's EULA on 2026-12-17; the harness writes it
 * only in its own folders under {@code <repository>/run/} and {@code <repository>/corpus/}, and {@link #prepare} refuses
 * any other folder), the {@code server.properties} of the brief, bStats switched off, and on
 * {@link #start(boolean) start(true)} the Strata plugin jar with {@code plugins/Strata/config.yml}
 * ({@code debug: true}). The console is read line by line from the process output (also kept in
 * {@code console-<n>.log}); commands are written to its standard input.
 *
 * <p>Not thread-safe: one test drives one server. The tests run serially; a scenario may still run a second server
 * next to the first (R18: two servers on one world), each through its own {@code PaperServer}.
 */
public final class PaperServer implements AutoCloseable {

    /** Paper's line when the server has started. */
    public static final Pattern DONE = Pattern.compile("Done \\(\\d");

    private static final String FILL = "https://fill.papermc.io/v3/projects/paper/versions/%s/builds/%d";
    private static final Duration STOP_TIMEOUT = Duration.ofMinutes(5);

    /** Server processes still running; the shutdown hook ends them if the test JVM goes away first. */
    private static final java.util.Set<Process> RUNNING = java.util.concurrent.ConcurrentHashMap.newKeySet();

    static {
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            for (Process p : RUNNING) {
                p.descendants().forEach(ProcessHandle::destroyForcibly);
                p.destroyForcibly();
            }
        }, "paper-server-reaper"));
    }

    /** What every Strata config of the harness starts with. */
    public static final String BASE_CONFIG = "debug: true\n";

    private final String version;
    private final int build;
    private final Path cacheDir;
    private final Path paperclip;
    private final Path dir;

    private final Map<String, String> properties = new LinkedHashMap<>();
    private final List<String> jvmArgs = new ArrayList<>();
    private final List<String> serverArgs = new ArrayList<>(List.of("nogui"));
    private String strataConfig = BASE_CONFIG;
    private @Nullable List<String> launchOverride;
    private boolean paperSyncChunkWrites = true;
    private Path javaExecutable = Live.JAVA;
    private Path plugin = Live.PLUGIN_JAR;

    private @Nullable Process process;
    private @Nullable Thread pump;
    private @Nullable Writer stdin;
    private final List<String> lines = new CopyOnWriteArrayList<>();
    /** The console lines of every start of this server folder. */
    private final List<String> allLines = new CopyOnWriteArrayList<>();
    private int cursor;
    private int runs;
    private long startedNanos;

    private PaperServer(String version, int build, Path cacheDir, Path paperclip, Path dir) {
        this.version = version;
        this.build = build;
        this.cacheDir = cacheDir;
        this.paperclip = paperclip;
        this.dir = dir;
        properties.put("level-seed", "12345");
        properties.put("online-mode", "false");
        properties.put("view-distance", "4");
        properties.put("simulation-distance", "4");
        properties.put("sync-chunk-writes", "true");
        properties.put("spawn-protection", "0");
        properties.put("enable-query", "false");
        properties.put("enable-rcon", "false");
        properties.put("motd", "Strata live test");
        properties.put("server-ip", "127.0.0.1");
    }

    /**
     * Downloads (if not cached yet) and checks Paper {@code version} build {@code build}, and prepares the server
     * folder {@code runDir} (created if missing; existing files are kept, so a world can be put there first).
     *
     * @param sha256 the expected sha256 of the Paperclip jar; a cached or downloaded jar that differs is refused
     */
    public static PaperServer prepare(String version, int build, String sha256, Path runDir) throws IOException {
        Path cache = cacheDir(version, build);
        Path jar = cache.resolve("paper-" + version + "-" + build + ".jar");
        if (!Files.isRegularFile(jar)) {
            download(version, build, sha256, jar);
        }
        String actual = sha256(jar);
        if (!actual.equalsIgnoreCase(sha256)) {
            throw new IOException(jar + " has sha256 " + actual + ", expected " + sha256 + "; delete it to download"
                    + " it again");
        }
        if (!mayAcceptEula(runDir, Live.RUN)) {
            throw new IOException("refusing to accept Mojang's EULA in " + runDir + ": the harness writes eula.txt only"
                    + " below " + Live.RUN + " or " + Live.RUN.resolveSibling("corpus"));
        }
        Files.createDirectories(runDir);
        Files.writeString(runDir.resolve("eula.txt"), "# Mojang's EULA was accepted by the customer on 2026-12-17"
                + " (Strata live tests)\neula=true\n");
        Path bstats = runDir.resolve("plugins/bStats/config.yml");
        Files.createDirectories(bstats.getParent());
        Files.writeString(bstats, "enabled: false\nserverUuid: 00000000-0000-0000-0000-000000000000\n"
                + "logFailedRequests: false\n");
        return new PaperServer(version, build, cache, jar, runDir.toAbsolutePath().normalize());
    }

    /**
     * Whether the harness may write {@code eula=true} into {@code dir}: only below {@code run} ({@code <repository>/run})
     * or its sibling {@code corpus} (the customer accepted Mojang's EULA for the harness's own server folders).
     */
    static boolean mayAcceptEula(Path dir, Path run) {
        Path d = dir.toAbsolutePath().normalize();
        Path r = run.toAbsolutePath().normalize();
        return d.startsWith(r) || d.startsWith(r.resolveSibling("corpus"));
    }

    /**
     * Whether the harness may delete {@code dir}: what lies in the folders of {@code run} ({@code live/<...>},
     * {@code t14/<...>}), but not those folders themselves and nothing in {@code run/cache} (the Paper jars, shared by
     * every checkout), or in the sibling {@code corpus}.
     */
    static boolean mayDelete(Path dir, Path run) {
        Path d = dir.toAbsolutePath().normalize();
        Path r = run.toAbsolutePath().normalize();
        Path corpus = r.resolveSibling("corpus");
        return d.startsWith(r) && d.getNameCount() >= r.getNameCount() + 2 && !d.startsWith(r.resolve("cache"))
                || d.startsWith(corpus) && !d.equals(corpus);
    }

    /**
     * {@code <run>/cache/paper/<version>} if it holds this build's jar (the layout the controller set up), else
     * {@code <run>/cache/paper/<version>-b<build>}: each build needs its own folder for Paperclip's patched jar.
     */
    static Path cacheDir(String version, int build) {
        Path paper = Live.RUN.resolve("cache/paper");
        Path plain = paper.resolve(version);
        if (Files.isRegularFile(plain.resolve("paper-" + version + "-" + build + ".jar"))) {
            return plain;
        }
        return paper.resolve(version + "-b" + build);
    }

    private static void download(String version, int build, String sha256, Path jar) throws IOException {
        Files.createDirectories(jar.getParent());
        HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL)
                .connectTimeout(Duration.ofSeconds(30)).build();
        String meta = get(http, String.format(FILL, version, build), HttpResponse.BodyHandlers.ofString());
        Matcher url = Pattern.compile("\"url\"\\s*:\\s*\"(https://[^\"]+/paper-" + Pattern.quote(version) + "-" + build
                + "\\.jar)\"").matcher(meta);
        if (!url.find()) {
            throw new IOException("no download URL for Paper " + version + " build " + build + " in " + meta);
        }
        Path tmp = jar.resolveSibling(jar.getFileName() + ".download");
        get(http, url.group(1), HttpResponse.BodyHandlers.ofFile(tmp));
        String actual = sha256(tmp);
        if (!actual.equalsIgnoreCase(sha256)) {
            Files.deleteIfExists(tmp);
            throw new IOException("downloaded Paper " + version + " build " + build + " has sha256 " + actual
                    + ", expected " + sha256);
        }
        Files.move(tmp, jar, StandardCopyOption.ATOMIC_MOVE);
    }

    private static <T> T get(HttpClient http, String url, HttpResponse.BodyHandler<T> body) throws IOException {
        HttpRequest request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofMinutes(10))
                .header("User-Agent", "strata-live-tests").GET().build();
        try {
            HttpResponse<T> response = http.send(request, body);
            if (response.statusCode() != 200) {
                throw new IOException("GET " + url + ": HTTP " + response.statusCode());
            }
            return response.body();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted: GET " + url, e);
        }
    }

    public static String sha256(Path file) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        try (InputStream in = Files.newInputStream(file)) {
            byte[] buffer = new byte[1 << 16];
            for (int n; (n = in.read(buffer)) > 0; ) {
                digest.update(buffer, 0, n);
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    // --- configuration (before start) ------------------------------------------------------------------------------

    public PaperServer property(String key, String value) {
        properties.put(key, value);
        return this;
    }

    /** The Strata {@code config.yml} written on {@code start(true)}: {@link #BASE_CONFIG} plus {@code yaml}. */
    public PaperServer strataConfig(String yaml) {
        strataConfig = BASE_CONFIG + yaml;
        return this;
    }

    /** JVM options for the next starts (e.g. {@code -Dstrata.allowUntestedPaper=true}). */
    public PaperServer jvmArgs(String... args) {
        jvmArgs.clear();
        jvmArgs.addAll(List.of(args));
        return this;
    }

    /** The Strata jar of the next starts, instead of the one that was built. */
    PaperServer plugin(Path jar) {
        plugin = jar;
        return this;
    }

    /** The {@code java} of the next starts, instead of the one that runs the tests. */
    PaperServer java(Path executable) {
        javaExecutable = executable;
        return this;
    }

    /**
     * Whether to start the JVM with {@code -DPaper.enable-sync-chunk-writes=true} (the default here). Paper 26.1.2 and
     * 26.3 ignore {@code sync-chunk-writes=true} in {@code server.properties} without it
     * ({@code DedicatedServerProperties}: {@code get("sync-chunk-writes", true) &&
     * Boolean.getBoolean("Paper.enable-sync-chunk-writes")}), so the brief's {@code sync-chunk-writes=true} needs it.
     */
    public PaperServer paperSyncChunkWrites(boolean enabled) {
        paperSyncChunkWrites = enabled;
        return this;
    }

    /** Server options after the jar, replacing the default {@code nogui}. */
    public PaperServer serverArgs(String... args) {
        serverArgs.clear();
        serverArgs.addAll(List.of(args));
        return this;
    }

    /** Replaces the whole command line for the next start ({@code java} first); null for the normal one. */
    public PaperServer launch(@Nullable List<String> command) {
        launchOverride = command == null ? null : List.copyOf(command);
        return this;
    }

    // --- running ---------------------------------------------------------------------------------------------------

    /**
     * Starts the server (it does not wait for it to finish starting: see {@link #awaitStarted}). With the plugin, the
     * Strata jar is put into {@code plugins/} with the config set by {@link #strataConfig}; without, it is removed.
     */
    public PaperServer start(boolean withPlugin) throws IOException {
        if (process != null && process.isAlive()) {
            throw new IllegalStateException("the server is running");
        }
        properties.put("server-port", String.valueOf(freePort()));
        StringBuilder props = new StringBuilder("# Strata live test\n");
        properties.forEach((k, v) -> props.append(k).append('=').append(v).append('\n'));
        Files.writeString(dir.resolve("server.properties"), props);
        Path pluginJar = dir.resolve("plugins/strata.jar");
        if (withPlugin) {
            Files.createDirectories(pluginJar.getParent());
            Files.copy(plugin, pluginJar, StandardCopyOption.REPLACE_EXISTING);
            Path config = dir.resolve("plugins/Strata/config.yml");
            Files.createDirectories(config.getParent());
            Files.writeString(config, strataConfig);
        } else {
            Files.deleteIfExists(pluginJar);
        }
        List<String> command = launchOverride != null ? launchOverride : command();
        ProcessBuilder builder = new ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true);
        runs++;
        lines.clear();
        cursor = 0;
        Path consoleLog = dir.resolve("console-" + runs + ".log");
        Files.writeString(consoleLog, String.join(" ", command) + "\n");
        startedNanos = System.nanoTime();
        Process p = builder.start();
        RUNNING.add(p);
        p.onExit().thenRun(() -> RUNNING.remove(p));
        process = p;
        stdin = new BufferedWriter(new OutputStreamWriter(p.getOutputStream(), StandardCharsets.UTF_8));
        Thread t = new Thread(() -> pump(p, consoleLog), "paper-console-" + version);
        t.setDaemon(true);
        t.start();
        pump = t;
        return this;
    }

    /** The normal command line: java, heap, Paperclip's shared folder, plain console, the jar, the server options. */
    List<String> command() {
        List<String> command = new ArrayList<>();
        command.add(javaExecutable.toString());
        command.add("-Xms1G");
        command.add("-Xmx2G");
        command.add("-DbundlerRepoDir=" + cacheDir);
        command.add("-Dterminal.jline=false");
        command.add("-Dterminal.ansi=false");
        if (paperSyncChunkWrites) {
            command.add("-DPaper.enable-sync-chunk-writes=true");
        }
        command.addAll(jvmArgs);
        command.add("-jar");
        command.add(paperclip.toString());
        command.addAll(serverArgs);
        return command;
    }

    /** {@link #command()}, but started through a main class in {@code classes} instead of {@code -jar}. */
    List<String> commandThroughMainClass(Path classes, String mainClass) {
        List<String> command = command();
        int jar = command.indexOf("-jar");
        command.set(jar, "-cp");
        command.set(jar + 1, classes + java.io.File.pathSeparator + paperclip);
        command.add(jar + 2, mainClass);
        return command;
    }

    private void pump(Process p, Path consoleLog) {
        try (BufferedReader in = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8));
                Writer out = Files.newBufferedWriter(consoleLog, StandardCharsets.UTF_8,
                        java.nio.file.StandardOpenOption.APPEND)) {
            for (String line; (line = in.readLine()) != null; ) {
                lines.add(line);
                allLines.add(line);
                out.write(line);
                out.write('\n');
                out.flush();
            }
        } catch (IOException e) {
            lines.add("[harness] console read failed: " + e);
        }
    }

    /** Waits for "Done (" ; fails if the server exits first. Returns the seconds since {@link #start}. */
    public double awaitStarted(Duration timeout) {
        awaitLog(DONE, timeout);
        return (System.nanoTime() - startedNanos) / 1e9;
    }

    /** Sends a console command. Later {@link #awaitLog} calls only look at the lines printed after this one. */
    public void command(String command) throws IOException {
        Process p = Objects.requireNonNull(process, "not started");
        if (!p.isAlive()) {
            throw new IllegalStateException("the server is not running; cannot send '" + command + "'\n" + tail(40));
        }
        cursor = lines.size();
        Writer w = Objects.requireNonNull(stdin);
        w.write(command);
        w.write('\n');
        w.flush();
    }

    /** From now on, {@link #awaitLog} only looks at lines printed after this call. */
    public void mark() {
        cursor = lines.size();
    }

    /**
     * Waits until a console line printed since the last {@link #command}/{@link #mark} (or since the start) matches.
     *
     * @return the match of the first such line
     * @throws AssertionError on timeout, or if the server exits without printing such a line
     */
    public MatchResult awaitLog(Pattern pattern, Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        int from = cursor;
        while (true) {
            boolean exited = process == null || !process.isAlive();
            if (exited) {
                joinPump();
            }
            for (int i = from; i < lines.size(); i++) {
                Matcher m = pattern.matcher(lines.get(i));
                if (m.find()) {
                    return m.toMatchResult();
                }
            }
            from = Math.max(from, lines.size());
            if (exited) {
                throw new AssertionError("the server exited (code " + exitCode() + ") without printing /" + pattern
                        + "/\n" + tail(60));
            }
            if (System.nanoTime() > deadline) {
                throw new AssertionError("no /" + pattern + "/ within " + timeout + "\n" + tail(60));
            }
            sleep(100);
        }
    }

    /** Lines since the last {@link #command}/{@link #mark}. */
    public List<String> linesSinceMark() {
        return List.copyOf(lines.subList(Math.min(cursor, lines.size()), lines.size()));
    }

    /** Every console line of the current (or last) run. */
    public List<String> lines() {
        return List.copyOf(lines);
    }

    /** Every console line of every run of this server. */
    public List<String> allLines() {
        return List.copyOf(allLines);
    }

    /** {@code stop}, then waits for the process to end. */
    public int stop() throws IOException {
        command("stop");
        return awaitExit(STOP_TIMEOUT);
    }

    /** SIGKILL. */
    public int kill9() {
        Process p = Objects.requireNonNull(process, "not started");
        p.destroyForcibly();
        return awaitExit(Duration.ofMinutes(1));
    }

    /** SIGTERM (what a hosting panel's "stop" or a service manager sends). */
    public int sigterm() {
        Process p = Objects.requireNonNull(process, "not started");
        p.destroy();
        return awaitExit(STOP_TIMEOUT);
    }

    /** Waits for the process to end on its own; kills it and fails after the timeout. */
    public int awaitExit(Duration timeout) {
        Process p = Objects.requireNonNull(process, "not started");
        try {
            if (!p.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                p.destroyForcibly();
                p.waitFor(1, TimeUnit.MINUTES);
                joinPump();
                throw new AssertionError("the server did not exit within " + timeout + "\n" + tail(60));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("interrupted", e);
        }
        joinPump();
        return p.exitValue();
    }

    public boolean isRunning() {
        return process != null && process.isAlive();
    }

    /** The exit code of the ended process. */
    public int exitCode() {
        Process p = Objects.requireNonNull(process, "not started");
        return p.isAlive() ? Integer.MIN_VALUE : p.exitValue();
    }

    /** Seconds since the last start. */
    public double elapsed() {
        return (System.nanoTime() - startedNanos) / 1e9;
    }

    private void joinPump() {
        Thread t = pump;
        if (t != null) {
            try {
                t.join(10_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** The last {@code n} console lines, for failure messages. */
    public String tail(int n) {
        List<String> all = lines;
        return String.join("\n", all.subList(Math.max(0, all.size() - n), all.size()));
    }

    @Override
    public void close() {
        Process p = process;
        if (p != null && p.isAlive()) {
            p.destroyForcibly();
            try {
                p.waitFor(1, TimeUnit.MINUTES);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        joinPump();
    }

    // --- places ----------------------------------------------------------------------------------------------------

    /** The server folder. */
    public Path dir() {
        return dir;
    }

    /** The main world's folder ({@code level-name} "world"). */
    public Path world() {
        return dir.resolve("world");
    }

    /** {@code logs/latest.log} as Paper wrote it (log4j), or empty if there is none. */
    public String latestLog() {
        Path log = dir.resolve("logs/latest.log");
        try {
            return Files.isRegularFile(log) ? Files.readString(log, StandardCharsets.UTF_8) : "";
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public String version() {
        return version;
    }

    public int build() {
        return build;
    }

    /** Paperclip's patched server jar ({@code versions/<v>/paper-<v>.jar}), patching first if needed. */
    public Path patchedJar() throws IOException {
        Path patched = cacheDir.resolve("versions").resolve(version).resolve("paper-" + version + ".jar");
        if (!Files.isRegularFile(patched)) {
            Process p = new ProcessBuilder(Live.JAVA.toString(), "-DbundlerRepoDir=" + cacheDir,
                    "-Dpaperclip.patchonly=true", "-jar", paperclip.toString()).directory(dir.toFile())
                    .redirectErrorStream(true).redirectOutput(dir.resolve("paperclip-patch.log").toFile()).start();
            RUNNING.add(p);
            try {
                if (!p.waitFor(10, TimeUnit.MINUTES)) {
                    throw new IOException("Paperclip did not patch " + paperclip + " within 10 minutes; it was killed"
                            + " (see " + dir.resolve("paperclip-patch.log") + ")");
                }
                if (p.exitValue() != 0) {
                    throw new IOException("Paperclip could not patch " + paperclip + ": exit code " + p.exitValue()
                            + " (see " + dir.resolve("paperclip-patch.log") + ")");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted", e);
            } finally {
                if (p.isAlive()) { // timed out or interrupted: never leave Paperclip running
                    p.descendants().forEach(ProcessHandle::destroyForcibly);
                    p.destroyForcibly();
                }
                RUNNING.remove(p);
            }
        }
        return patched;
    }

    /**
     * The vanilla server jar that Paperclip downloaded into its cache, checked against the sha256 that this build's
     * Paperclip jar (itself checked) names for it ({@code META-INF/download-context}: {@code <sha256> <url> <file>}).
     */
    public Path vanillaJar() throws IOException {
        patchedJar(); // Paperclip downloads the vanilla jar when it patches
        String[] context;
        try (java.util.jar.JarFile jar = new java.util.jar.JarFile(paperclip.toFile());
                InputStream in = jar.getInputStream(jar.getEntry("META-INF/download-context"))) {
            context = new String(in.readAllBytes(), StandardCharsets.UTF_8).trim().split("\\s+");
        }
        Path vanilla = cacheDir.resolve("cache").resolve(context[2]);
        String actual = sha256(vanilla);
        if (!actual.equalsIgnoreCase(context[0])) {
            throw new IOException(vanilla + " has sha256 " + actual + ", but Paperclip expects " + context[0]);
        }
        return vanilla;
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            socket.setReuseAddress(true);
            return socket.getLocalPort();
        }
    }

    static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("interrupted", e);
        }
    }
}
