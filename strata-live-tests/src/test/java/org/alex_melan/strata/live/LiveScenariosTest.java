package org.alex_melan.strata.live;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.Deflater;
import org.alex_melan.strata.format.StorageType;
import org.alex_melan.strata.format.anvil.AnvilRegionReader;
import org.alex_melan.strata.format.anvil.RegionCoords;
import org.alex_melan.strata.format.anvil.RegionFileNames;
import org.alex_melan.strata.format.codec.CodecId;
import org.alex_melan.strata.format.container.ChunkEntry;
import org.alex_melan.strata.format.container.RegionContainer;
import org.alex_melan.strata.format.guard.WorldGuard;
import org.alex_melan.strata.format.nbt.NbtEquality;
import org.alex_melan.strata.plugin.PaperFingerprint;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * The end-to-end scenarios of Task 13 on real Paper servers, each for Paper 26.1.2 and 26.3, plus the live checks
 * collected by the earlier reviews ({@code t13-live-checklist.md}, Task 12's L1-L15). Most scenarios start from the
 * world the first one leaves behind ({@code run/live/<version>/snapshots/after-pregen}); a scenario whose snapshot is
 * missing is skipped (its producer failed). Server folders, console logs ({@code console-<n>.log}), timings
 * ({@code run/live/timings.tsv}) and observations ({@code run/live/observations.txt}) stay under {@code run/live/}.
 */
@Tag("live")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class LiveScenariosTest {

    /** A Paper build under test. */
    record Paper(String version, int build, String sha256) {
        @Override
        public String toString() {
            return "Paper " + version + " build " + build;
        }

        PaperServer prepare(Path dir) throws IOException {
            return PaperServer.prepare(version, build, sha256, dir);
        }

        Path root() {
            return Live.LIVE.resolve(version);
        }

        Path snapshot(String name) {
            return root().resolve("snapshots").resolve(name);
        }
    }

    static final Paper PAPER_26_1_2 =
            new Paper("26.1.2", 74, "1d70b1dab9cf4a6de615209a536f3a45a2186240253c428213ce2188ab95e5f7");
    static final Paper PAPER_26_3 =
            new Paper("26.3", 277, "7b1ede07ecd07adea3b6fa1f6438a4e05c9ad7884306f9f91529e702be66c425");
    /** An untested build of 26.3; sha256 from the fill API ({@code downloads."server:default".checksums}). */
    static final Paper PAPER_26_3_B276 =
            new Paper("26.3", 276, "f2602d5cf0786b3a09a7b45a9ea00f91fe4589a8e807fb1e5fdf07341d237e70");

    static final Duration START = Duration.ofMinutes(10);
    static final Duration EXIT = Duration.ofMinutes(5);
    static final Duration PREGEN = Duration.ofMinutes(30);
    static final int RADIUS = 24;
    static final String AFTER_PREGEN = "after-pregen";
    static final String MCA_WORLD = "mca-world";
    static final String LAZY_WORLD = "lazy-world";

    /** Paper's own refusal (Strata's messages quote it, so the line must start with it). */
    static final Pattern INCOMPATIBLE =
            Pattern.compile("^\\[[^\\]]+\\]: This world was created by an incompatible version");
    static final Pattern LIFTED = Pattern.compile("\\[Strata\\] World '(\\S+)' \\((.+)\\) holds Strata data: its"
            + " protection against servers without Strata is lifted for this run");
    static final Pattern STAYS = Pattern.compile("\\[Strata\\] World '(\\S+)' \\((.+)\\) holds Strata data and stays"
            + " protected");
    /** An error that Strata logged (console format {@code [hh:mm:ss ERROR]: [Strata] ...}). */
    static final Pattern STRATA_ERROR = Pattern.compile("ERROR\\]: \\[Strata\\]");
    /** Paper's lines when a chunk read failed and the chunk is generated anew. */
    static final List<Pattern> CHUNK_READ_FAILURE = List.of(
            Pattern.compile("(?i)failed to (read|load|parse) chunk|couldn'?t load chunk|chunk data will be lost"));

    static Stream<Paper> versions() {
        List<String> only = selection("strata.live.versions");
        return Stream.of(PAPER_26_1_2, PAPER_26_3).filter(p -> only.isEmpty() || only.contains(p.version()));
    }

    /**
     * A selection that matches nothing must fail, not skip every scenario and pass: each name in
     * {@code strata.live.only} must be part of a scenario's method name, each version in {@code strata.live.versions}
     * a version under test.
     */
    @BeforeAll
    static void selectionMatchesSomething() {
        List<String> scenarios = Stream.of(LiveScenariosTest.class, AgentScenariosTest.class)
                .flatMap(c -> Arrays.stream(c.getDeclaredMethods()))
                .filter(m -> m.isAnnotationPresent(Test.class) || m.isAnnotationPresent(ParameterizedTest.class))
                .map(java.lang.reflect.Method::getName).toList();
        for (String name : selection("strata.live.only")) {
            assertThat(scenarios).as("strata.live.only=%s: no scenario method name contains '%s'",
                    System.getProperty("strata.live.only"), name).anyMatch(s -> s.contains(name));
        }
        for (String version : selection("strata.live.versions")) {
            assertThat(List.of(PAPER_26_1_2.version(), PAPER_26_3.version())).as("strata.live.versions=%s",
                    System.getProperty("strata.live.versions")).contains(version);
        }
    }

    /** The comma-separated, non-blank names of a selection property (empty when it is not set). */
    static List<String> selection(String property) {
        return Arrays.stream(System.getProperty(property, "").split(",")).map(String::trim)
                .filter(s -> !s.isEmpty()).toList();
    }

    /** {@code -Dstrata.live.only=<a>,<b>}: run only the scenarios whose method name contains one of them. */
    @BeforeEach
    void only(TestInfo info) {
        List<String> only = selection("strata.live.only");
        String method = info.getTestMethod().map(java.lang.reflect.Method::getName).orElse("");
        assumeTrue(only.isEmpty() || only.stream().anyMatch(method::contains), "not selected by strata.live.only");
    }

    static boolean selected(String version) {
        return versions().anyMatch(p -> p.version().equals(version));
    }

    // =================================================================================================================
    // Step 1
    // =================================================================================================================

    /**
     * Step 1, checklist 2, 3, 5, 6, 10, 15, L1, L4: a new world with Strata; {@code debug pregen world 24} (and the
     * nether, radius 4, for the excluded-world check); {@code save-all flush}; {@code stop}. Only {@code .strata} in
     * every storage, armed, one {@code strata/} folder. Measures sizes against vanilla deflate.
     */
    @Order(1)
    @ParameterizedTest(name = "{0}")
    @MethodSource("versions")
    void pregenWritesOnlyStrata(Paper paper) throws Exception {
        String scenario = "pregenWritesOnlyStrata";
        Live.deleteTree(paper.snapshot(AFTER_PREGEN)); // a failure here must not feed later scenarios an old world
        try (PaperServer server = paper.prepare(Live.fresh(paper.root().resolve("pregen")))) {
            server.start(true);
            Live.timing(paper.version(), scenario, "start (new world)", server.awaitStarted(START));
            List<String> boot = server.lines();
            // checklist 2, 3: paper-plugin.yml accepted, the build is seen
            assertThat(Live.grep(boot, "\\[Strata\\] Enabling Strata v")).hasSize(1);
            assertThat(Live.grep(boot, "\\[Strata\\] Tested Paper build: Paper " + Pattern.quote(paper.version())
                    + " build " + paper.build() + "$")).hasSize(1);
            // checklist 5: installed into every world (WorldInitEvent) before it loads chunks
            for (String w : List.of("world", "world_nether", "world_the_end")) {
                assertThat(Live.grep(boot, "\\[Strata\\] Strata \\(LAZY\\) installed in world '" + w + "'$"))
                        .as(w).hasSize(1);
            }
            assertThat(indexOf(boot, "installed in world 'world'$"))
                    .isLessThan(indexOf(boot, "Prepar(ing|ed) spawn area"));
            // L4: armed once the server has started (ServerLoadEvent + end-of-startup save); Paper's 0600 kept
            awaitArmed(server.world(), Duration.ofSeconds(10));
            if (server.world().getFileSystem().supportedFileAttributeViews().contains("posix")) { // not on Windows
                assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(
                        server.world().resolve("level.dat")))).isEqualTo("rw-------");
            }

            Live.Pregen pregen = Live.pregen(server, "world", RADIUS, false, PREGEN);
            Live.timing(paper.version(), scenario, "pregen world r" + RADIUS + " with Strata", pregen.seconds());
            assertThat(pregen.failed()).isZero();
            assertThat(Live.pregen(server, "world_nether", 4, false, PREGEN).failed()).isZero();
            Live.saveAllFlush(server);
            Live.Status status = Live.status(server, "world");
            Live.note(paper.version(), scenario, "status after pregen\n" + status.text());
            assertThat(status.written()).isPositive();
            assertThat(status.generated()).isGreaterThanOrEqualTo(square(RADIUS));
            assertThat(status.errors()).isZero();
            assertThat(status.quarantined()).isZero();
            assertThat(status.openRegions()).isPositive(); // checklist 10 (Paper's cache holds them now)

            long stopping = System.nanoTime();
            assertThat(server.stop()).isZero();
            Live.timing(paper.version(), scenario, "stop", (System.nanoTime() - stopping) / 1e9);
            assertThat(Live.grep(server.lines(), "Strata waited")).isEmpty(); // L3: no wait for the final save

            Path world = server.world();
            for (StorageType type : StorageType.values()) {
                assertThat(Live.files(Live.overworld(world, type), ".strata")).as(type.dirName()).isNotEmpty();
            }
            assertThat(Live.files(world.resolve("dimensions/minecraft/the_nether/region"), ".strata")).isNotEmpty();
            assertThat(Live.anvilFiles(world)).isEmpty();
            assertThat(WorldGuard.isArmed(world)).isTrue();
            assertThat(armedFile(world.resolve("level.dat_old"))).isTrue(); // L1
            assertThat(strataFolders(world)).containsExactly(world.resolve("strata")); // checklist 6
            assertClosedCleanly(world); // checklist 10: every container was closed at the stop
            assertNoForbiddenLines(server, List.of());
            measure(paper, scenario, world);
            Live.snapshot(world, paper.snapshot(AFTER_PREGEN));
        }
    }

    /**
     * The same pregen without Strata (the plugin is installed, but no world is listed in {@code worlds}): the time to
     * compare with, and a world that Paper stored in {@code .mca} files for the lazy migration scenario.
     */
    @Order(2)
    @ParameterizedTest(name = "{0}")
    @MethodSource("versions")
    void pregenWithoutStrataForComparison(Paper paper) throws Exception {
        String scenario = "pregenWithoutStrata";
        Live.deleteTree(paper.snapshot(MCA_WORLD));
        try (PaperServer server = paper.prepare(Live.fresh(paper.root().resolve("pregen-vanilla-storage")))) {
            server.strataConfig("worlds: [\"no-such-world\"]\n").start(true);
            server.awaitStarted(START);
            assertThat(Live.grep(server.lines(), "World 'world' is not listed in 'worlds'; Strata leaves it alone"))
                    .hasSize(1);
            Live.Pregen pregen = Live.pregen(server, "world", RADIUS, false, PREGEN);
            Live.timing(paper.version(), scenario, "pregen world r" + RADIUS + " without Strata", pregen.seconds());
            assertThat(pregen.failed()).isZero();
            Live.saveAllFlush(server);
            assertThat(server.stop()).isZero();
            Path world = server.world();
            assertThat(Live.files(world, ".strata")).isEmpty();
            assertThat(Live.files(Live.overworld(world, StorageType.CHUNK), ".mca")).isNotEmpty();
            assertThat(WorldGuard.isArmed(world)).isFalse();
            long mca = Live.bytes(Live.anvilFiles(world));
            Live.note(paper.version(), scenario, "vanilla storage after pregen r" + RADIUS + ": " + mca
                    + " bytes in .mca/.mcc (" + Live.anvilFiles(world).size() + " files)");
            Live.snapshot(world, paper.snapshot(MCA_WORLD));
        }
    }

    // =================================================================================================================
    // Step 2
    // =================================================================================================================

    /**
     * Step 2, checklist 6, L4: the world of step 1 restarts; the same pregen reads every chunk (0 generated);
     * {@code /strata verify world} and {@code strata verify} find nothing.
     */
    @Order(3)
    @ParameterizedTest(name = "{0}")
    @MethodSource("versions")
    void restartReadsEverything(Paper paper) throws Exception {
        String scenario = "restartReadsEverything";
        try (PaperServer server = fromSnapshot(paper, "restart", AFTER_PREGEN)) {
            Path world = server.world();
            assertThat(WorldGuard.isArmed(world)).isTrue();
            server.start(true);
            Live.timing(paper.version(), scenario, "start (existing world)", server.awaitStarted(START));
            List<String> boot = server.lines();
            // L4: the bootstrapper lifts the guard before Paper loads the world
            int lifted = indexOf(boot, LIFTED.pattern());
            assertThat(lifted).isNotNegative().isLessThan(indexOf(boot, "Preparing level"));
            assertThat(LIFTED.matcher(boot.get(lifted)).results().findFirst().orElseThrow().group(2))
                    .isEqualTo(world.toString());
            awaitArmed(world, Duration.ofSeconds(10));

            Live.Pregen pregen = Live.pregen(server, "world", RADIUS, false, PREGEN);
            Live.timing(paper.version(), scenario, "pregen world r" + RADIUS + " (read back)", pregen.seconds());
            assertThat(pregen.failed()).isZero();
            Live.Status status = Live.status(server, "world");
            Live.note(paper.version(), scenario, "status after the second pregen\n" + status.text());
            assertThat(status.generated()).isZero();
            assertThat(status.read()).isGreaterThanOrEqualTo(square(RADIUS));
            assertThat(status.errors()).isZero();
            assertThat(status.quarantined()).isZero();

            server.command("strata verify world");
            var verified = server.awaitLog(Pattern.compile("(OK|PROBLEMS): (\\d+) region files, (\\d+) chunks verified,"
                    + " (\\d+) unreadable"), Duration.ofMinutes(10));
            assertThat(verified.group(1)).isEqualTo("OK");
            assertThat(verified.group(4)).isEqualTo("0");
            Live.note(paper.version(), scenario, "online verify: " + verified.group());
            assertThat(server.stop()).isZero();
            assertNoForbiddenLines(server, List.of());

            Live.CliResult cli = Live.cli(server.dir(), "verify", world.toString());
            Live.note(paper.version(), scenario, "strata verify: exit " + cli.exitCode() + ": " + cli.output().trim());
            assertThat(cli.exitCode()).as(cli.output()).isZero();
            assertThat(strataFolders(world)).containsExactly(world.resolve("strata")); // checklist 6 after restart
            assertThat(Live.anvilFiles(world)).isEmpty();
            assertClosedCleanly(world);
        }
    }

    // =================================================================================================================
    // Step 3
    // =================================================================================================================

    /**
     * Step 3, L2 (kill -9 after "Done"): pregen radius 48 on a new world, {@code kill -9} 5 s after the first
     * {@code .strata} bytes reach the disk. The world is armed; {@code strata verify} passes before and after the
     * restart; the restart reads every chunk without a read error and without quarantine.
     */
    @Order(4)
    @ParameterizedTest(name = "{0}")
    @MethodSource("versions")
    void kill9DuringWritesIsRecoverable(Paper paper) throws Exception {
        String scenario = "kill9DuringWrites";
        try (PaperServer server = paper.prepare(Live.fresh(paper.root().resolve("kill9")))) {
            server.start(true);
            server.awaitStarted(START);
            Path world = server.world();
            long before = Live.bytes(Live.files(world, ".strata"));
            server.command("strata debug pregen world 48");
            long deadline = System.nanoTime() + Duration.ofMinutes(5).toNanos();
            while (Live.bytes(Live.files(world, ".strata")) <= before) {
                assertThat(System.nanoTime()).as("writes start").isLessThan(deadline);
                PaperServer.sleep(20);
            }
            PaperServer.sleep(5_000);
            List<String> done = Live.grep(server.lines(), "debug pregen world done");
            int code = server.kill9();
            Live.note(paper.version(), scenario, "killed (exit " + code + ") 5 s after the first write; pregen finished"
                    + " before the kill: " + !done.isEmpty() + "; .strata bytes " + Live.bytes(Live.files(world,
                    ".strata")));
            assertThat(done).as("kill -9 must land while the pregen still writes").isEmpty();
            assertThat(WorldGuard.isArmed(world)).as("armed after kill -9 after Done (L2)").isTrue();
            assertThat(Live.anvilFiles(world)).isEmpty();

            Live.CliResult cold = Live.cli(server.dir(), "verify", world.toString());
            Live.note(paper.version(), scenario, "strata verify right after kill -9: exit " + cold.exitCode() + ": "
                    + cold.output().trim());
            assertThat(cold.exitCode()).as(cold.output()).isZero();

            server.start(true);
            Live.timing(paper.version(), scenario, "start after kill -9", server.awaitStarted(START));
            Live.Pregen again = Live.pregen(server, "world", 48, false, PREGEN);
            assertThat(again.failed()).isZero();
            Live.Status status = Live.status(server, "world");
            Live.note(paper.version(), scenario, "status after the restart's pregen\n" + status.text());
            assertThat(status.errors()).isZero();
            assertThat(status.quarantined()).isZero();
            assertThat(status.read()).isPositive();
            assertThat(server.stop()).isZero();
            // the console prints the level before the plugin: "[12:00:00 ERROR]: [Strata] ..."
            assertNoForbiddenLines(server, List.of(STRATA_ERROR, Pattern.compile("\\[Strata\\].*quarantin")));
            Live.CliResult warm = Live.cli(server.dir(), "verify", world.toString());
            assertThat(warm.exitCode()).as(warm.output()).isZero();
            assertThat(Files.exists(world.resolve("strata/quarantine"))).isFalse();
        }
    }

    // =================================================================================================================
    // Step 4
    // =================================================================================================================

    /**
     * Step 4, L1: the world of step 1 on Paper without the plugin: Paper refuses it ("incompatible version") before
     * creating any chunk; no {@code .mca}; the {@code .strata} files are unchanged byte for byte.
     */
    @Order(5)
    @ParameterizedTest(name = "{0}")
    @MethodSource("versions")
    void guardBlocksPlainPaper(Paper paper) throws Exception {
        String scenario = "guardBlocksPlainPaper";
        try (PaperServer server = fromSnapshot(paper, "guard-plain", AFTER_PREGEN)) {
            Path world = server.world();
            Map<String, String> hashes = Live.strataHashes(world);
            assertThat(WorldGuard.isArmed(world)).isTrue();
            assertThat(armedFile(world.resolve("level.dat_old"))).isTrue();
            server.start(false);
            int code = server.awaitExit(EXIT);
            List<String> lines = server.lines();
            Live.note(paper.version(), scenario, "plain Paper exit code " + code + "; "
                    + Live.first(lines, INCOMPATIBLE.pattern()).orElse("(no incompatible line)"));
            assertThat(Live.grep(lines, INCOMPATIBLE.pattern())).isNotEmpty();
            assertThat(Live.grep(lines, PaperServer.DONE.pattern())).isEmpty();
            assertThat(Live.anvilFiles(world)).isEmpty();
            assertThat(Live.strataHashes(world)).isEqualTo(hashes);
            assertThat(WorldGuard.isArmed(world)).isTrue();
        }
    }

    // =================================================================================================================
    // Step 5
    // =================================================================================================================

    /**
     * Step 5: {@code strata export} turns the world of step 1 back into {@code .mca}; every chunk equals (bytes, and
     * NBT {@code semanticEquals}) what the {@code .strata} files decoded to; plain Paper opens the world.
     */
    @Order(6)
    @ParameterizedTest(name = "{0}")
    @MethodSource("versions")
    void exportOpensInPlainPaper(Paper paper) throws Exception {
        String scenario = "exportOpensInPlainPaper";
        try (PaperServer server = fromSnapshot(paper, "export", AFTER_PREGEN)) {
            Path world = server.world();
            Map<String, byte[]> strata = Live.decodeAllStrata(world);
            assertThat(strata).isNotEmpty();
            Live.CliResult export = Live.cli(server.dir(), "export", world.toString());
            Live.note(paper.version(), scenario, "strata export: exit " + export.exitCode() + ": "
                    + export.output().trim());
            assertThat(export.exitCode()).as(export.output()).isZero();
            assertThat(Live.files(world, ".strata")).isEmpty();
            assertThat(WorldGuard.isArmed(world)).isFalse();
            Map<String, byte[]> mca = Live.readAllMca(world);
            assertThat(mca.keySet()).isEqualTo(strata.keySet());
            int semantic = 0;
            for (Map.Entry<String, byte[]> e : strata.entrySet()) {
                byte[] exported = mca.get(e.getKey());
                assertThat(exported).as(e.getKey()).isEqualTo(e.getValue());
                assertThat(NbtEquality.semanticEquals(Live.nbt(exported), Live.nbt(e.getValue()))).as(e.getKey())
                        .isTrue();
                semantic++;
            }
            Live.note(paper.version(), scenario, semantic + " chunks byte-identical and semanticEquals after export");

            server.start(false);
            Live.timing(paper.version(), scenario, "plain Paper start on the exported world",
                    server.awaitStarted(START));
            assertThat(Live.grep(server.lines(), INCOMPATIBLE.pattern())).isEmpty();
            assertThat(server.stop()).isZero();
            assertNoForbiddenLines(server, List.of());
            assertThat(Live.files(world, ".strata")).isEmpty();
        }
    }

    // =================================================================================================================
    // Step 6
    // =================================================================================================================

    /**
     * Step 6, checklist 11: the {@code .mca} world Paper stored by itself gets Strata in LAZY mode. A pregen that
     * covers every chunk of its {@code .mca} files, with {@code rewrite}, reads the old chunks (only chunks that were
     * not complete are generated) and writes every one of them to Strata; at the stop the region {@code .mca} files
     * are deleted. A restart reads everything from Strata (0 generated).
     */
    @Order(7)
    @ParameterizedTest(name = "{0}")
    @MethodSource("versions")
    void lazyMigrationOfExistingWorld(Paper paper) throws Exception {
        String scenario = "lazyMigration";
        Live.deleteTree(paper.snapshot(LAZY_WORLD));
        try (PaperServer server = fromSnapshot(paper, "lazy", MCA_WORLD)) {
            Path world = server.world();
            Path regionDir = Live.overworld(world, StorageType.CHUNK);
            Map<String, byte[]> old = Live.readAllMca(world);
            Map<Long, String> oldStatus = new TreeMap<>();
            int extent = 0;
            for (Map.Entry<String, byte[]> e : old.entrySet()) {
                if (!e.getKey().startsWith(world.relativize(regionDir) + "|")) {
                    continue;
                }
                long chunk = chunkOf(e.getKey());
                int cx = (int) (chunk >> 32);
                int cz = (int) chunk;
                extent = Math.max(extent, Math.max(Math.max(-cx, cx), Math.max(-cz, cz)));
                oldStatus.put(chunk, Live.status(e.getValue()));
            }
            int radius = extent;
            long oldFullInSquare = oldStatus.entrySet().stream()
                    .filter(e -> inSquare(e.getKey(), radius) && e.getValue().equals("minecraft:full")).count();
            long expectedGenerated = square(radius) - oldFullInSquare;
            Live.note(paper.version(), scenario, oldStatus.size() + " chunks in the old region .mca files ("
                    + oldFullInSquare + " complete), extent " + extent + "; pregen radius " + radius
                    + " with rewrite; expected generated "
                    + expectedGenerated);

            server.start(true);
            server.awaitStarted(START);
            Live.Pregen pregen = Live.pregen(server, "world", radius, true, PREGEN);
            Live.timing(paper.version(), scenario, "pregen r" + radius + " rewrite (lazy)", pregen.seconds());
            assertThat(pregen.failed()).isZero();
            Live.saveAllFlush(server);
            Live.Status status = Live.status(server, "world");
            Live.note(paper.version(), scenario, "status after the lazy pregen\n" + status.text());
            assertThat(status.generated()).isEqualTo(expectedGenerated);
            assertThat(status.read()).isGreaterThanOrEqualTo(oldFullInSquare);
            assertThat(status.errors()).isZero();
            assertThat(status.quarantined()).isZero();
            long stopping = System.nanoTime();
            assertThat(server.stop()).isZero();
            double stopSeconds = (System.nanoTime() - stopping) / 1e9;
            Live.timing(paper.version(), scenario, "stop (retiring .mca files)", stopSeconds);
            List<String> retired = Live.grep(server.lines(), "Every chunk of .* is now stored by Strata; deleted it");
            Live.note(paper.version(), scenario, retired.size() + " .mca files retired; stop took "
                    + String.format(Locale.ROOT, "%.1f s", stopSeconds) + "; left: " + Live.anvilFiles(world).stream()
                    .map(p -> world.relativize(p).toString()).toList());
            assertThat(Live.files(regionDir, ".mca")).as("region .mca files left").isEmpty();
            assertThat(Live.files(regionDir, ".mcc")).isEmpty();
            assertNoForbiddenLines(server, List.of());
            // every chunk of the old region files is in Strata now
            Map<String, byte[]> strata = Live.decodeAllStrata(world);
            for (String key : old.keySet()) {
                if (key.startsWith(world.relativize(regionDir) + "|")) {
                    assertThat(strata).as(key).containsKey(key);
                }
            }

            server.start(true);
            server.awaitStarted(START);
            assertThat(Live.pregen(server, "world", radius, false, PREGEN).failed()).isZero();
            Live.Status again = Live.status(server, "world");
            Live.note(paper.version(), scenario, "status after the restart's pregen\n" + again.text());
            assertThat(again.generated()).isZero();
            assertThat(again.errors()).isZero();
            server.command("strata verify world");
            var verified = server.awaitLog(Pattern.compile("(OK|PROBLEMS): (\\d+) region files, (\\d+) chunks verified,"
                    + " (\\d+) unreadable"), Duration.ofMinutes(10));
            assertThat(verified.group(4)).isEqualTo("0");
            assertThat(server.stop()).isZero();
            assertClosedCleanly(world);
            Live.snapshot(world, paper.snapshot(LAZY_WORLD));
        }
    }

    // =================================================================================================================
    // Step 7
    // =================================================================================================================

    /**
     * Step 7, checklist 4, 12, 17, L8: Paper 26.3 build 276, which Strata was not tested on. {@link PaperFingerprint}
     * decides the expected outcome: a match lets Strata run (also lifting the guard of a Strata world at bootstrap);
     * a mismatch refuses unless {@code paper-compatibility: allow-untested}. Then {@code strict} refuses either way:
     * an armed Strata world stays armed and Paper refuses it; an unarmed one makes the plugin halt before "Done".
     */
    @Order(8)
    @Test
    void untestedBuildPolicy() throws Exception {
        assumeTrue(selected("26.3"), "26.3 not selected");
        String scenario = "untestedBuildPolicy";
        Paper paper = PAPER_26_3_B276;
        Path root = Live.LIVE.resolve("26.3-b276");
        Path snapshot = requireSnapshot(PAPER_26_3, AFTER_PREGEN);
        String expected = PaperFingerprint.loadTested().get("26.3");
        String b276;
        try (PaperServer probe = paper.prepare(Live.fresh(root.resolve("fingerprint")))) {
            b276 = PaperFingerprint.compute(probe.patchedJar());
        }
        boolean match = b276.equals(expected);
        Live.note("26.3-b276", scenario, "fingerprint of build 276 " + b276 + (match ? " matches" : " differs from")
                + " the tested build's " + expected);

        if (match) {
            try (PaperServer server = paper.prepare(Live.fresh(root.resolve("match")))) {
                Live.copyTree(snapshot, server.world());
                server.start(true);
                server.awaitStarted(START);
                List<String> lines = server.lines();
                assertThat(Live.grep(lines, "\\[Strata\\] Paper 26\\.3 build 276 is not a tested build .*\\(fingerprint"
                        + " match\\); Strata runs")).hasSize(1);
                assertThat(Live.grep(lines, LIFTED.pattern())).hasSize(1); // the bootstrapper decided the same (L8)
                assertThat(Live.grep(lines, "fingerprint match").size()).isGreaterThanOrEqualTo(1);
                assertThat(Live.pregen(server, "world", 4, false, PREGEN).failed()).isZero();
                assertThat(server.stop()).isZero();
                assertThat(WorldGuard.isArmed(server.world())).isTrue();
                assertNoForbiddenLines(server, List.of());
            }
        } else {
            try (PaperServer server = paper.prepare(Live.fresh(root.resolve("mismatch")))) {
                Live.copyTree(snapshot, server.world());
                Map<String, String> hashes = Live.strataHashes(server.world());
                server.start(true);
                server.awaitExit(EXIT);
                assertThat(Live.grep(server.lines(), "fingerprint .* instead of")).isNotEmpty();
                assertThat(Live.grep(server.lines(), PaperServer.DONE.pattern())).isEmpty();
                assertThat(Live.strataHashes(server.world())).isEqualTo(hashes);
                server.start(false);
                server.awaitExit(EXIT);
                assertThat(Live.grep(server.lines(), INCOMPATIBLE.pattern())).isNotEmpty();
                server.strataConfig("paper-compatibility: allow-untested\n").start(true);
                server.awaitStarted(START);
                assertThat(Live.grep(server.lines(), "UNTESTED Paper build")).isNotEmpty();
                assertThat(server.stop()).isZero();
            }
        }

        // strict, armed Strata world: the bootstrapper keeps the guard, Paper refuses (checklist 12, L8)
        try (PaperServer server = paper.prepare(Live.fresh(root.resolve("strict-armed")))) {
            Live.copyTree(snapshot, server.world());
            Map<String, String> hashes = Live.strataHashes(server.world());
            server.strataConfig("paper-compatibility: strict\n").start(true);
            int code = server.awaitExit(EXIT);
            List<String> lines = server.lines();
            Live.note("26.3-b276", scenario, "strict + armed world: exit " + code + "; "
                    + Live.first(lines, STAYS.pattern()).orElse("(no bootstrap line)"));
            assertThat(Live.grep(lines, STAYS.pattern() + ".*not a tested build.*strict")).hasSize(1);
            assertThat(Live.grep(lines, INCOMPATIBLE.pattern())).isNotEmpty();
            assertThat(Live.grep(lines, PaperServer.DONE.pattern())).isEmpty();
            assertThat(indexOf(lines, STAYS.pattern())).isLessThan(indexOf(lines, INCOMPATIBLE.pattern()));
            assertThat(WorldGuard.isArmed(server.world())).isTrue();
            assertThat(Live.strataHashes(server.world())).isEqualTo(hashes);
            assertThat(Live.anvilFiles(server.world())).isEmpty();
            assertNoForbiddenLines(server, List.of());
        }
        // strict, unarmed world with Strata data: the plugin refuses in onEnable and halts before "Done" (checklist 17)
        try (PaperServer server = paper.prepare(Live.fresh(root.resolve("strict-unarmed")))) {
            Live.copyTree(snapshot, server.world());
            WorldGuard.disarm(server.world());
            Map<String, String> hashes = Live.strataHashes(server.world());
            server.strataConfig("paper-compatibility: strict\n").start(true);
            int code = server.awaitExit(EXIT);
            assertHaltedBeforeDone(server, code, "Strata cannot start: Paper 26\\.3 build 276 is not a tested build");
            assertThat(Live.strataHashes(server.world())).isEqualTo(hashes);
            Live.note("26.3-b276", scenario, "strict + unarmed world: exit " + code + "; "
                    + Live.first(server.lines(), "Strata cannot start").orElse("?"));
        }
    }

    // =================================================================================================================
    // Live checks of the world guard (Task 12 L2, L3, L5, L6, L7, L9, L14)
    // =================================================================================================================

    /**
     * L2. Asserted: {@code kill -9} one second after {@code save-all flush} has completed leaves the world armed, and
     * plain Paper refuses it as the kill left it. Recorded only (accepted windows, ruling T12-a): {@code kill -9} 0, 20
     * and 40 ms after {@code save-all} starts (the milliseconds between Paper's {@code level.dat} write and Strata's
     * re-arm), and {@code kill -9} before "Done" (the startup window).
     */
    @Order(9)
    @ParameterizedTest(name = "{0}")
    @MethodSource("versions")
    void guardSurvivesKill9(Paper paper) throws Exception {
        String scenario = "guardSurvivesKill9";
        try (PaperServer server = fromSnapshot(paper, "guard-kill9", AFTER_PREGEN)) {
            Path world = server.world();
            List<String> outcomes = new ArrayList<>();
            for (int attempt = 0; attempt < 3; attempt++) {
                server.start(true);
                server.awaitStarted(START);
                awaitArmed(world, Duration.ofSeconds(10));
                Object before = version(world.resolve("level.dat"));
                server.command("save-all");
                server.awaitLog(Pattern.compile("Saving the game"), Duration.ofMinutes(1));
                PaperServer.sleep(attempt * 20L);
                server.kill9();
                outcomes.add("kill -9 " + (attempt * 20) + " ms after 'Saving the game': level.dat rewritten="
                        + !version(world.resolve("level.dat")).equals(before) + ", armed=" + WorldGuard.isArmed(world));
            }
            Live.note(paper.version(), scenario, String.join("; ", outcomes));

            // The hard check: kill -9 after a save has completed, clear of the accepted window (the milliseconds
            // between Paper's level.dat write and the re-arm). A start with Strata re-arms whatever the probes left.
            server.start(true);
            server.awaitStarted(START);
            awaitArmed(world, Duration.ofSeconds(10));
            Object before = version(world.resolve("level.dat"));
            server.command("save-all flush");
            server.awaitLog(Pattern.compile("Saved the game"), Duration.ofMinutes(5));
            PaperServer.sleep(1000);
            server.kill9();
            assertThat(version(world.resolve("level.dat"))).as("the save wrote level.dat").isNotEqualTo(before);
            assertThat(WorldGuard.isArmed(world)).as("armed after kill -9 1 s after 'Saved the game' (L2)").isTrue();
            assertThat(armedFile(world.resolve("level.dat_old"))).isTrue();

            // ...so plain Paper refuses that world as the kill left it (nothing repaired in between)
            Map<String, String> hashes = Live.strataHashes(world);
            server.start(false);
            int code = server.awaitExit(EXIT);
            assertThat(Live.grep(server.lines(), INCOMPATIBLE.pattern())).as("plain Paper after kill -9").isNotEmpty();
            assertThat(Live.grep(server.lines(), PaperServer.DONE.pattern())).isEmpty();
            assertThat(Live.anvilFiles(world)).isEmpty();
            assertThat(Live.strataHashes(world)).isEqualTo(hashes);
            Live.note(paper.version(), scenario, "kill -9 1 s after 'Saved the game': armed (asserted); plain Paper"
                    + " on that world: exit " + code + ", refused");

            // before "Done": expected to leave the world unarmed (known exposure, ruling T12-a)
            server.start(true);
            server.awaitLog(Pattern.compile("Preparing level"), START);
            server.kill9();
            boolean armed = WorldGuard.isArmed(world);
            Live.note(paper.version(), scenario, "kill -9 at 'Preparing level' (before Done): armed=" + armed
                    + (armed ? "" : " (the accepted startup window, T12-a)"));
            // a start with Strata repairs it: the guard is put back once the server has started
            server.start(true);
            server.awaitStarted(START);
            awaitArmed(world, Duration.ofSeconds(10));
            assertThat(server.stop()).isZero();
            assertThat(WorldGuard.isArmed(world)).isTrue();
            assertNoForbiddenLines(server, List.of());
        }
    }

    /**
     * L3, L5: {@code stop} and SIGTERM leave the world armed, without the exit hook's 30 s wait in the {@code stop}
     * case; after {@code save-off} + {@code save-all flush} the guard is back within about a tick.
     */
    @Order(10)
    @ParameterizedTest(name = "{0}")
    @MethodSource("versions")
    void stopAndSigtermLeaveTheWorldArmed(Paper paper) throws Exception {
        String scenario = "stopAndSigterm";
        try (PaperServer server = fromSnapshot(paper, "guard-stop", AFTER_PREGEN)) {
            Path world = server.world();
            server.start(true);
            server.awaitStarted(START);
            awaitArmed(world, Duration.ofSeconds(10));
            server.command("save-off");
            server.awaitLog(Pattern.compile("(?i)automatic saving is now disabled|saving is already turned off"),
                    Duration.ofMinutes(1));
            // L5: poll level.dat while Paper saves: how long is it unarmed? The poll may miss a window of milliseconds,
            // so unarmedSeen is only recorded; that the save did rewrite the file is asserted.
            Object before = version(world.resolve("level.dat"));
            long unarmedSince = -1;
            long longest = 0;
            int unarmedSeen = 0;
            server.command("save-all flush");
            long until = System.nanoTime() + Duration.ofSeconds(5).toNanos();
            while (System.nanoTime() < until) {
                boolean armed;
                try {
                    armed = WorldGuard.isArmed(world);
                } catch (IOException e) {
                    continue; // between Paper's renames
                }
                long now = System.nanoTime();
                if (!armed && unarmedSince < 0) {
                    unarmedSince = now;
                    unarmedSeen++;
                } else if (armed && unarmedSince >= 0) {
                    longest = Math.max(longest, now - unarmedSince);
                    unarmedSince = -1;
                }
            }
            assertThat(version(world.resolve("level.dat"))).as("the save wrote level.dat").isNotEqualTo(before);
            assertThat(unarmedSince).as("still unarmed 5 s after save-all").isNegative();
            Live.note(paper.version(), scenario, "save-off + save-all flush: unarmed " + unarmedSeen
                    + " time(s), longest " + String.format(Locale.ROOT, "%.1f ms", longest / 1e6));
            server.command("save-on");

            long stopping = System.nanoTime();
            assertThat(server.stop()).isZero();
            double stopSeconds = (System.nanoTime() - stopping) / 1e9;
            Live.timing(paper.version(), scenario, "stop", stopSeconds);
            assertThat(WorldGuard.isArmed(world)).isTrue();
            assertThat(Live.grep(server.lines(), "Strata waited|did not see the server stop")).isEmpty();
            assertThat(stopSeconds).as("no 30 s exit-hook wait after /stop").isLessThan(25);

            server.start(true);
            server.awaitStarted(START);
            awaitArmed(world, Duration.ofSeconds(10));
            long terminating = System.nanoTime();
            int code = server.sigterm();
            double termSeconds = (System.nanoTime() - terminating) / 1e9;
            Live.timing(paper.version(), scenario, "SIGTERM to exit", termSeconds);
            Live.note(paper.version(), scenario, "SIGTERM: exit " + code + " after "
                    + String.format(Locale.ROOT, "%.1f s", termSeconds) + "; exit-hook lines: "
                    + Live.grep(server.lines(), "Strata waited|did not see the server stop|final save"));
            assertThat(WorldGuard.isArmed(world)).isTrue();
            assertNoForbiddenLines(server, List.of());
        }
    }

    /**
     * L6, L7, L14, checklist 11 (L11 exit hook in the bootstrap-only path): how the bootstrapper finds the world for
     * {@code --universe}/{@code --world}, {@code bukkit.yml} {@code world-container}, upgrade options, and an
     * {@code @argfile} launch.
     */
    @Order(11)
    @ParameterizedTest(name = "{0}")
    @MethodSource("versions")
    void launchOptions(Paper paper) throws Exception {
        String scenario = "launchOptions";
        try (PaperServer server = paper.prepare(Live.fresh(paper.root().resolve("launch")))) {
            Path alt = server.dir().resolve("worlds/alt");
            Live.copyTree(requireSnapshot(paper, AFTER_PREGEN), alt);

            // L6: --universe worlds --world alt
            server.serverArgs("nogui", "--universe", "worlds", "--world", "alt").start(true);
            server.awaitStarted(START);
            var lifted = server.lines().stream().map(LIFTED::matcher).filter(java.util.regex.Matcher::find)
                    .findFirst().orElseThrow(() -> new AssertionError("no bootstrap line:\n" + server.tail(80)));
            assertThat(lifted.group(1)).isEqualTo("alt");
            assertThat(lifted.group(2)).isEqualTo(alt.toString());
            assertThat(Live.grep(server.lines(), "jopt|NoClassDefFoundError")).isEmpty();
            assertThat(server.stop()).isZero();
            assertThat(WorldGuard.isArmed(alt)).isTrue();

            // L6: bukkit.yml settings.world-container + level-name
            Files.writeString(server.dir().resolve("bukkit.yml"), "settings:\n  world-container: worlds\n");
            server.property("level-name", "alt").serverArgs("nogui").start(true);
            server.awaitStarted(START);
            assertThat(Live.grep(server.lines(), LIFTED.pattern())).hasSize(1);
            assertThat(server.stop()).isZero();
            assertThat(WorldGuard.isArmed(alt)).isTrue();

            // L7: --forceUpgrade, --recreateRegionFiles: the guard stays, Paper stops ("not yet implemented")
            for (String option : List.of("--forceUpgrade", "--recreateRegionFiles")) {
                Map<String, String> hashes = Live.strataHashes(alt);
                server.serverArgs("nogui", option).start(true);
                int code = server.awaitExit(EXIT);
                List<String> lines = server.lines();
                Live.note(paper.version(), scenario, option + ": exit " + code + "; "
                        + Live.first(lines, "does not know Strata's files").orElse("(no bootstrap line)") + " | "
                        + Live.first(lines, "not yet implemented").orElse("(no Paper line)"));
                assertThat(Live.grep(lines, STAYS.pattern() + ".*" + Pattern.quote(option.substring(2))
                        + ".*does not know Strata's files")).as(option).hasSize(1);
                assertThat(Live.grep(lines, "^\\[[^\\]]+\\]: World upgrade and region file recreation are not yet"
                        + " implemented")).as(option).hasSize(1);
                assertThat(Live.grep(lines, PaperServer.DONE.pattern())).isEmpty();
                assertThat(WorldGuard.isArmed(alt)).isTrue();
                assertThat(Live.strataHashes(alt)).isEqualTo(hashes);
                assertThat(Live.grep(lines, "NoClassDefFoundError|Exception in thread")).isEmpty(); // L11
            }
            // L7: --eraseCache alone: the guard stays and Paper says "incompatible version"
            server.serverArgs("nogui", "--eraseCache").start(true);
            int erase = server.awaitExit(EXIT);
            Live.note(paper.version(), scenario, "--eraseCache: exit " + erase + "; "
                    + Live.first(server.lines(), INCOMPATIBLE.pattern()).orElse("(no incompatible line)"));
            assertThat(Live.grep(server.lines(), INCOMPATIBLE.pattern())).isNotEmpty();
            assertThat(WorldGuard.isArmed(alt)).isTrue();

            // L14: @argfile launch (hosting panels): record what the bootstrapper makes of it
            Path argfile = server.dir().resolve("launch.args");
            List<String> normal = server.serverArgs("nogui").command();
            Files.writeString(argfile, String.join("\n", normal.subList(1, normal.size())
                    .stream().map(a -> a.contains(" ") ? "\"" + a + "\"" : a).toList()) + "\n");
            server.launch(List.of(Live.JAVA.toString(), "@" + argfile)).start(true);
            boolean started;
            try {
                server.awaitStarted(START);
                started = true;
            } catch (AssertionError e) {
                started = false;
            }
            Live.note(paper.version(), scenario, "@argfile launch: started=" + started + "; "
                    + Live.first(server.lines(), "\\[Strata\\] (World|Strata cannot tell)")
                    .orElse("(no bootstrap line)"));
            if (started) {
                assertThat(server.stop()).isZero();
            } else {
                server.awaitExit(EXIT);
            }
            server.launch(null);
            assertThat(WorldGuard.isArmed(alt)).isTrue();
            assertThat(Live.anvilFiles(alt)).isEmpty();
            assertNoForbiddenLines(server, List.of());
        }
    }

    /**
     * L11 (the bootstrap-only path) and ruling R18.
     *
     * <ol>
     *   <li>R18: another process holds the world's {@code session.lock} (here the test itself). The bootstrapper must
     *       leave {@code level.dat} exactly as it is (sha256), warn that the world is in use, and let Paper refuse on
     *       its own lock.
     *   <li>L11: the bootstrapper lifts the guard, then Paper gives up before it takes {@code session.lock} and before
     *       any plugin is enabled (the EULA is not accepted). The exit hook, running after Paper closed the plugin
     *       class loaders, must arm the world again, at once (no server was created), without a class loading
     *       failure.
     * </ol>
     */
    @Order(12)
    @ParameterizedTest(name = "{0}")
    @MethodSource("versions")
    void exitHookArmsWhenPaperStopsBeforeThePluginRuns(Paper paper) throws Exception {
        try (PaperServer server = fromSnapshot(paper, "exit-hook", AFTER_PREGEN)) {
            Path world = server.world();
            Map<String, String> hashes = Live.strataHashes(world);
            String levelDat = PaperServer.sha256(world.resolve("level.dat"));
            try (java.nio.channels.FileChannel lock = java.nio.channels.FileChannel.open(world.resolve("session.lock"),
                    java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.WRITE);
                    java.nio.channels.FileLock held = lock.lock()) {
                server.start(true);
                int code = server.awaitExit(EXIT);
                List<String> lines = server.lines();
                Live.note(paper.version(), "exitHook", "R18, session.lock held by another process: exit " + code
                        + "; " + Live.first(lines, "in use by another process").orElse("(no in-use warning)") + "; "
                        + Live.first(lines, "(?i)already locked").orElse("(no Paper lock line)"));
                assertThat(Live.grep(lines, "in use by another process")).hasSize(1);
                assertThat(Live.grep(lines, LIFTED.pattern())).isEmpty();
                assertThat(Live.grep(lines, PaperServer.DONE.pattern())).isEmpty();
                assertThat(Live.grep(lines, "Enabling Strata")).isEmpty();
            }
            assertThat(PaperServer.sha256(world.resolve("level.dat"))).as("level.dat untouched").isEqualTo(levelDat);
            assertThat(WorldGuard.isArmed(world)).isTrue();

            Files.writeString(server.dir().resolve("eula.txt"), "eula=false\n"); // Paper returns before the lock
            server.start(true);
            long t0 = System.nanoTime();
            int code = server.awaitExit(EXIT);
            double seconds = (System.nanoTime() - t0) / 1e9;
            List<String> lines = server.lines();
            Live.note(paper.version(), "exitHook", "EULA not accepted: exit " + code + " after "
                    + String.format(Locale.ROOT, "%.1f s", seconds) + "; "
                    + Live.first(lines, LIFTED.pattern()).map(l -> "bootstrap lifted the guard").orElse("not lifted")
                    + "; " + Live.first(lines, "(?i)EULA").orElse("(no EULA line)"));
            assertThat(Live.grep(lines, LIFTED.pattern())).hasSize(1);
            assertThat(Live.grep(lines, PaperServer.DONE.pattern())).isEmpty();
            assertThat(Live.grep(lines, "Enabling Strata")).isEmpty();
            assertThat(Live.grep(lines, "Strata waited|did not see the server stop")).isEmpty();
            assertThat(WorldGuard.isArmed(world)).as("armed by the exit hook").isTrue();
            assertThat(Live.strataHashes(world)).isEqualTo(hashes);
            assertThat(Live.anvilFiles(world)).isEmpty();
            assertNoForbiddenLines(server, List.of());
        }
    }

    /**
     * Ruling R18 with two real servers: server A runs the world; server B is started on the same world folder
     * ({@code --universe} pointing at A's folder). B's bootstrapper must leave the world exactly as it is (it is A's),
     * B must not start, and A's {@code level.dat} must stay armed and byte for byte the same.
     */
    @Order(13)
    @ParameterizedTest(name = "{0}")
    @MethodSource("versions")
    void aSecondServerLeavesAHeldWorldAlone(Paper paper) throws Exception {
        String scenario = "secondServer";
        try (PaperServer a = fromSnapshot(paper, "two-servers-a", AFTER_PREGEN);
                PaperServer b = paper.prepare(Live.fresh(paper.root().resolve("two-servers-b")))) {
            Path world = a.world();
            a.start(true);
            a.awaitStarted(START);
            awaitArmed(world, Duration.ofSeconds(10));
            String levelDat = PaperServer.sha256(world.resolve("level.dat"));
            String levelDatOld = PaperServer.sha256(world.resolve("level.dat_old"));
            String record = PaperServer.sha256(world.resolve("strata/guard.properties"));
            Map<String, String> hashes = Live.strataHashes(world);

            b.serverArgs("nogui", "--universe", a.dir().toString());
            b.start(true);
            int code = b.awaitExit(EXIT);
            List<String> lines = b.lines();
            Live.note(paper.version(), scenario, "server B on A's world: exit " + code + "; "
                    + Live.first(lines, "in use by another process").orElse("(no in-use warning)") + "; "
                    + Live.first(lines, "(?i)already locked").orElse("(no Paper lock line)"));
            assertThat(Live.grep(lines, "in use by another process")).hasSize(1);
            assertThat(Live.grep(lines, LIFTED.pattern())).isEmpty();
            assertThat(Live.grep(lines, PaperServer.DONE.pattern())).isEmpty();
            assertThat(Live.grep(lines, "Enabling Strata")).isEmpty();

            assertThat(PaperServer.sha256(world.resolve("level.dat"))).as("A's level.dat").isEqualTo(levelDat);
            assertThat(PaperServer.sha256(world.resolve("level.dat_old"))).isEqualTo(levelDatOld);
            assertThat(PaperServer.sha256(world.resolve("strata/guard.properties"))).isEqualTo(record);
            assertThat(WorldGuard.isArmed(world)).isTrue();
            assertThat(a.isRunning()).isTrue();

            assertThat(a.stop()).isZero();
            assertThat(WorldGuard.isArmed(world)).isTrue();
            assertThat(Live.strataHashes(world).keySet()).containsAll(hashes.keySet());
            assertThat(Live.anvilFiles(world)).isEmpty();
            assertNoForbiddenLines(a, List.of());
        }
    }

    /**
     * L9: {@code worlds: [world]} while the nether holds Strata data: the bootstrapper keeps the guard and Paper
     * refuses the world.
     */
    @Order(14)
    @ParameterizedTest(name = "{0}")
    @MethodSource("versions")
    void excludedWorldWithDataKeepsTheGuard(Paper paper) throws Exception {
        try (PaperServer server = fromSnapshot(paper, "excluded", AFTER_PREGEN)) {
            Path world = server.world();
            Map<String, String> hashes = Live.strataHashes(world);
            server.strataConfig("worlds: [world]\n").start(true);
            int code = server.awaitExit(EXIT);
            List<String> lines = server.lines();
            Live.note(paper.version(), "excludedWorld", "exit " + code + "; "
                    + Live.first(lines, STAYS.pattern()).orElse("(no bootstrap line)"));
            assertThat(Live.grep(lines, STAYS.pattern() + ".*'world_nether' hold Strata data but are not listed"))
                    .hasSize(1);
            assertThat(Live.grep(lines, INCOMPATIBLE.pattern())).isNotEmpty();
            assertThat(WorldGuard.isArmed(world)).isTrue();
            assertThat(Live.strataHashes(world)).isEqualTo(hashes);
            assertThat(Live.anvilFiles(world)).isEmpty();
        }
    }

    /**
     * L13, L9 (worlds of plugins): a world manager creates world {@code arena} after the startup
     * ({@code WorldCreator.createWorld}, here a helper plugin compiled by the test). Strata is installed before its
     * first chunk is read or written: only {@code .strata} files. Then, with {@code arena} not listed in
     * {@code worlds}, its Strata data keeps the whole world protected: the bootstrapper refuses and Paper does not open
     * it (Paper 26.x keeps API worlds in the main world, {@code dimensions/minecraft/arena}).
     */
    @Order(15)
    @ParameterizedTest(name = "{0}")
    @MethodSource("versions")
    void worldsCreatedByPluginsGetStrataBeforeTheirFirstChunk(Paper paper) throws Exception {
        String scenario = "apiWorld";
        try (PaperServer server = fromSnapshot(paper, "api-world", AFTER_PREGEN)) {
            HelperPlugin.build(PaperServer.cacheDir(paper.version(), paper.build()), server.dir().resolve("helper"),
                    server.dir().resolve("plugins/strata-live-helper.jar"));
            server.jvmArgs("-Dstrata.live.createWorld=arena").start(true);
            server.awaitStarted(START);
            var created = server.awaitLog(Pattern.compile("created world arena at (\\S+)"), Duration.ofMinutes(5));
            List<String> lines = server.lines();
            int installed = indexOf(lines, "\\[Strata\\] Strata \\(LAZY\\) installed in world 'arena'$");
            assertThat(installed).isNotNegative()
                    .isGreaterThan(indexOf(lines, "creating world arena"))
                    .isLessThan(indexOf(lines, "created world arena"));
            Path arena = server.dir().resolve(created.group(1)).normalize(); // Paper gives it relative to its folder
            Live.note(paper.version(), scenario, "arena at " + server.dir().relativize(arena) + "; "
                    + lines.get(installed));
            assertThat(Live.pregen(server, "arena", 3, false, PREGEN).failed()).isZero();
            Live.saveAllFlush(server);
            assertThat(server.stop()).isZero();
            Path world = server.world();
            assertThat(arena.startsWith(world)).as("API worlds live in the main world in 26.x").isTrue();
            assertThat(Live.files(arena, ".strata")).isNotEmpty();
            assertThat(Live.anvilFiles(world)).isEmpty();
            assertThat(WorldGuard.isArmed(world)).isTrue();
            assertNoForbiddenLines(server, List.of());

            Map<String, String> hashes = Live.strataHashes(world);
            server.strataConfig("worlds: [world, world_nether, world_the_end]\n").start(true);
            int code = server.awaitExit(EXIT);
            List<String> refused = server.lines();
            Live.note(paper.version(), scenario, "arena not listed: exit " + code + "; "
                    + Live.first(refused, STAYS.pattern()).orElse("(no bootstrap line)"));
            assertThat(Live.grep(refused, STAYS.pattern() + ".*'arena' hold Strata data but are not listed"))
                    .hasSize(1);
            assertThat(Live.grep(refused, INCOMPATIBLE.pattern())).isNotEmpty();
            assertThat(Live.grep(refused, "created world arena")).isEmpty();
            assertThat(Live.strataHashes(world)).isEqualTo(hashes);
            assertThat(WorldGuard.isArmed(world)).isTrue();
        }
    }

    // =================================================================================================================
    // Refusals during the startup (checklist 12, 17; L15)
    // =================================================================================================================

    /**
     * Checklist 17: {@code mode: OFF} on an UNARMED world with Strata data: the plugin arms it and halts the JVM
     * (exit code 1) before "Done", with the reason flushed to {@code logs/latest.log}.
     */
    @Order(16)
    @ParameterizedTest(name = "{0}")
    @MethodSource("versions")
    void modeOffOnAnUnarmedStrataWorldHalts(Paper paper) throws Exception {
        try (PaperServer server = fromSnapshot(paper, "mode-off", AFTER_PREGEN)) {
            Path world = server.world();
            WorldGuard.disarm(world);
            Map<String, String> hashes = Live.strataHashes(world);
            server.strataConfig("mode: OFF\n").start(true);
            int code = server.awaitExit(EXIT);
            assertHaltedBeforeDone(server, code, "'mode' is OFF, but the worlds hold Strata data");
            assertThat(Live.strataHashes(world)).isEqualTo(hashes);
            Live.note(paper.version(), "modeOff", "exit " + code + "; " + Live.first(server.lines(), "mode' is OFF")
                    .orElse("?"));
        }
    }

    /**
     * L15: the adapter cannot be installed in a world with Strata data during the startup (its
     * {@code default.properties} names a dictionary that does not exist): halt with exit code 1 before "Done", the
     * reason in {@code logs/latest.log}, the world armed, no {@code .mca}.
     */
    @Order(17)
    @ParameterizedTest(name = "{0}")
    @MethodSource("versions")
    void brokenDictionaryHaltsBeforeDone(Paper paper) throws Exception {
        try (PaperServer server = fromSnapshot(paper, "broken-dict", AFTER_PREGEN)) {
            Path world = server.world();
            Files.createDirectories(world.resolve("strata/dicts"));
            Files.writeString(world.resolve("strata/dicts/default.properties"), "region=deadbeef\n");
            Map<String, String> hashes = Live.strataHashes(world);
            server.start(true);
            int code = server.awaitExit(EXIT);
            assertHaltedBeforeDone(server, code, "Strata could not be installed in world 'world'");
            assertThat(server.latestLog()).contains("0xdeadbeef");
            assertThat(Live.strataHashes(world)).isEqualTo(hashes);
            Live.note(paper.version(), "brokenDictionary", "exit " + code + "; "
                    + Live.first(server.lines(), "could not be installed").orElse("?"));
        }
    }

    // =================================================================================================================
    // Damaged records (checklist 7, 8, 14)
    // =================================================================================================================

    /**
     * Checklist 8, 14: bit rot in a quarter of the chunk records of {@code r.0.0} and in the entity and POI records of
     * {@code r.0.0}. Paper regenerates what it cannot read (spec 5); every damaged slot that gets overwritten or
     * deleted must have been copied to {@code strata/quarantine/} first ("quarantine gap" instrument). No class
     * loading failure at the shutdown save.
     */
    @Order(18)
    @ParameterizedTest(name = "{0}")
    @MethodSource("versions")
    void damagedRecordsAreQuarantinedBeforeTheyAreOverwritten(Paper paper) throws Exception {
        String scenario = "quarantine";
        try (PaperServer server = fromSnapshot(paper, "quarantine", AFTER_PREGEN)) {
            Path world = server.world();
            List<Damage.Damaged> damaged = new ArrayList<>();
            damaged.addAll(Damage.damage(Live.overworld(world, StorageType.CHUNK).resolve("r.0.0.strata"), 0, 0,
                    i -> i % 4 == 1));
            damaged.addAll(Damage.damage(Live.overworld(world, StorageType.ENTITIES).resolve("r.0.0.strata"), 0, 0,
                    i -> true));
            damaged.addAll(Damage.damage(Live.overworld(world, StorageType.POI).resolve("r.0.0.strata"), 0, 0,
                    i -> true));
            Live.note(paper.version(), scenario, "damaged " + damaged.size() + " records: " + countByType(damaged));

            server.start(true);
            server.awaitStarted(START);
            assertThat(Live.pregen(server, "world", RADIUS, false, PREGEN).failed()).isZero();
            Live.saveAllFlush(server);
            Live.Status status = Live.status(server, "world");
            Live.note(paper.version(), scenario, "status\n" + status.text());
            assertThat(server.stop()).isZero();
            assertNoForbiddenLines(server, List.of(), CHUNK_READ_FAILURE);
            Live.note(paper.version(), scenario, "Paper's lines on the damaged chunks (first 3): "
                    + Live.grep(server.lines(), "(?i)chunk|poi|entit").stream()
                    .filter(l -> l.contains("ERROR") || l.contains("WARN")).limit(3).toList());
            gapCheck(paper, scenario, world, damaged);
            assertThat(WorldGuard.isArmed(world)).isTrue();
        }
    }

    /**
     * Checklist 7, 8: {@code on-corrupt-chunk: shutdown}: the first undecodable chunk stops the server
     * ({@code Bukkit.shutdown()} from Paper's I/O or compression thread); the shutdown save quarantines before it
     * overwrites; no class loading failure after Paper closed the plugin's class loader.
     */
    @Order(19)
    @ParameterizedTest(name = "{0}")
    @MethodSource("versions")
    void corruptChunkShutdownPolicyStopsTheServer(Paper paper) throws Exception {
        String scenario = "shutdownPolicy";
        try (PaperServer server = fromSnapshot(paper, "shutdown-policy", AFTER_PREGEN)) {
            Path world = server.world();
            List<Damage.Damaged> damaged = Damage.damage(Live.overworld(world, StorageType.CHUNK)
                    .resolve("r.0.0.strata"), 0, 0, i -> i % 32 < 8 && i / 32 < 8 && i % 3 == 0);
            server.strataConfig("on-corrupt-chunk: shutdown\n").start(true);
            server.awaitStarted(START);
            server.command("strata debug pregen world " + RADIUS);
            int code = server.awaitExit(PREGEN);
            List<String> lines = server.lines();
            Live.note(paper.version(), scenario, "damaged " + damaged.size() + " chunk records; exit " + code + "; "
                    + Live.first(lines, "'on-corrupt-chunk' is shutdown").orElse("(no Strata line)") + " | "
                    + Live.first(lines, "Stopping server").orElse("(no 'Stopping server')"));
            assertThat(Live.grep(lines, "Stopping server")).isNotEmpty();
            assertThat(code).isZero();
            // checklist 7: the reason is logged, and Bukkit.shutdown() called right after it (StrataPlugin's
            // ServerShutdown), on Paper's I/O thread, which read the chunk
            assertThat(server.latestLog()).containsPattern("\\[Paper I/O Worker #\\d+/ERROR\\]: \\[Strata\\] Strata:"
                    + " stored data of \\S+ chunk \\(\\d+, \\d+\\) cannot be read, and 'on-corrupt-chunk' is shutdown");
            assertNoForbiddenLines(server, List.of(), CHUNK_READ_FAILURE);
            gapCheck(paper, scenario, world, damaged);
            assertThat(WorldGuard.isArmed(world)).isTrue();
        }
    }

    // =================================================================================================================
    // Checklist 13, 16
    // =================================================================================================================

    /**
     * Checklist 13: the adapters pass Paper's effective {@code sync-chunk-writes} to Strata. Paper honours
     * {@code sync-chunk-writes=true} only with {@code -DPaper.enable-sync-chunk-writes=true}; both runs have the
     * property, only the first the flag. JFR's {@code jdk.FileForce} events count {@code force()} calls on
     * {@code .strata} files: about one per chunk written when Paper syncs, few (checkpoints, flushes) when it does not.
     */
    @Order(20)
    @ParameterizedTest(name = "{0}")
    @MethodSource("versions")
    void syncChunkWritesReachesStrata(Paper paper) throws Exception {
        String scenario = "syncChunkWrites";
        Map<Boolean, double[]> forcesPerWrite = new TreeMap<>();
        for (boolean sync : List.of(true, false)) {
            Path dir = Live.fresh(paper.root().resolve("sync-" + sync));
            Path jfc = dir.resolve("forces.jfc");
            Files.writeString(jfc, """
                    <?xml version="1.0" encoding="UTF-8"?>
                    <configuration version="2.0" label="strata forces">
                      <event name="jdk.FileForce">
                        <setting name="enabled">true</setting>
                        <setting name="stackTrace">false</setting>
                        <setting name="threshold">0 ms</setting>
                      </event>
                    </configuration>
                    """);
            Path jfr = dir.resolve("forces.jfr");
            try (PaperServer server = paper.prepare(dir)) {
                server.property("sync-chunk-writes", "true").paperSyncChunkWrites(sync)
                        .jvmArgs("-XX:StartFlightRecording=settings=" + jfc + ",filename=" + jfr + ",dumponexit=true")
                        .start(true);
                server.awaitStarted(START);
                assertThat(Live.pregen(server, "world", 8, false, PREGEN).failed()).isZero();
                Live.Status status = Live.status(server, "world");
                assertThat(server.stop()).isZero();
                long forces = Jfr.forces(jfr, ".strata");
                forcesPerWrite.put(sync, new double[] {forces, status.written()});
                Live.note(paper.version(), scenario, "sync-chunk-writes=true, -DPaper.enable-sync-chunk-writes="
                        + sync + ": " + forces + " force() calls on"
                        + " .strata files for " + status.written() + " chunks written at status time");
            }
        }
        double[] on = forcesPerWrite.get(true);
        double[] off = forcesPerWrite.get(false);
        assertThat(on[0]).as("forces with sync").isGreaterThanOrEqualTo(on[1] * 0.9);
        assertThat(off[0]).as("forces without sync").isLessThan(off[1] * 0.25);
    }

    /**
     * Checklist 16 (ruling R16): a plugin enabled into a running server ({@code /reload}) that refuses (here: an
     * invalid {@code config.yml}) while the worlds hold Strata data must stop the server gracefully, never halt it.
     */
    @Order(21)
    @ParameterizedTest(name = "{0}")
    @MethodSource("versions")
    void reloadIntoARunningServerNeverHalts(Paper paper) throws Exception {
        String scenario = "reload";
        try (PaperServer server = fromSnapshot(paper, "reload", AFTER_PREGEN)) {
            server.start(true);
            server.awaitStarted(START);
            Files.writeString(server.dir().resolve("plugins/Strata/config.yml"), PaperServer.BASE_CONFIG
                    + "zstd-level: 99\n");
            server.command("bukkit:reload confirm");
            // Strata itself must be enabled again, refuse, and stop the server: nobody else stops it here (awaitExit
            // kills it and fails after the timeout)
            server.awaitLog(Pattern.compile("\\[Strata\\] Strata was enabled while the server is running"),
                    Duration.ofMinutes(2));
            server.awaitLog(Pattern.compile("\\[Strata\\] Strata cannot start: plugins/Strata/config.yml: 'zstd-level'"
                    + " must be a whole number from 1 to 22, but is 99"), Duration.ofMinutes(2));
            server.awaitLog(Pattern.compile("Stopping server"), Duration.ofMinutes(2));
            int code = server.awaitExit(EXIT);
            List<String> after = server.linesSinceMark();
            Live.note(paper.version(), scenario, "after 'bukkit:reload confirm' with an invalid config: Strata stopped"
                    + " the server, exit " + code + "; lines: " + Live.grep(after, "(?i)reload|Strata|Stopping|halt")
                    .stream().limit(12).toList());
            assertThat(code).as("a graceful stop, never a halt (exit code 1)").isZero();
            assertThat(Live.grep(server.lines(), "is halted now")).isEmpty();
            assertThat(server.latestLog()).containsPattern(
                    "\\[Server thread/ERROR\\]: \\[Strata\\] Strata cannot start: plugins/Strata/config.yml")
                    .containsPattern("\\[Server thread/INFO\\]: Stopping server");
            assertThat(WorldGuard.isArmed(server.world())).isTrue();
            assertNoForbiddenLines(server, List.of());
        }
    }

    // =================================================================================================================
    // Across versions and from vanilla (L10, L12)
    // =================================================================================================================

    /** L12: a world armed by a 26.1.2 run is refused by plain 26.3 (its data fixer keeps {@code Version.Series}). */
    @Order(22)
    @Test
    void worldArmedOn26_1_2IsRefusedByPlain26_3() throws Exception {
        assumeTrue(selected("26.1.2") && selected("26.3"), "needs both versions");
        Path snapshot = requireSnapshot(PAPER_26_1_2, AFTER_PREGEN);
        try (PaperServer server = PAPER_26_3.prepare(Live.fresh(Live.LIVE.resolve("cross-version")))) {
            Live.copyTree(snapshot, server.world());
            Map<String, String> hashes = Live.strataHashes(server.world());
            server.start(false);
            int code = server.awaitExit(EXIT);
            Live.note("26.1.2->26.3", "crossVersion", "plain 26.3 on the armed 26.1.2 world: exit " + code + "; "
                    + Live.first(server.lines(), INCOMPATIBLE.pattern()).orElse("(no incompatible line)"));
            assertThat(Live.grep(server.lines(), INCOMPATIBLE.pattern())).isNotEmpty();
            assertThat(Live.anvilFiles(server.world())).isEmpty();
            assertThat(Live.strataHashes(server.world())).isEqualTo(hashes);
            assertThat(WorldGuard.isArmed(server.world())).isTrue();
        }
    }

    /**
     * L10: a world made by the vanilla server (dimension folders without Paper's data), converted by
     * {@code strata convert}, starts on Paper with Strata: Paper's migration of the nether and the end runs while the
     * guard is lifted.
     */
    @Order(23)
    @ParameterizedTest(name = "{0}")
    @MethodSource("versions")
    void vanillaWorldConvertedByTheCliStartsWithStrata(Paper paper) throws Exception {
        String scenario = "vanillaConverted";
        try (PaperServer server = paper.prepare(Live.fresh(paper.root().resolve("vanilla")))) {
            Path vanillaJar = server.vanillaJar();
            Path vanillaRepo = Live.RUN.resolve("cache/vanilla").resolve(paper.version());
            Files.createDirectories(vanillaRepo);
            server.launch(List.of(Live.JAVA.toString(), "-Xmx2G", "-DbundlerRepoDir=" + vanillaRepo, "-jar",
                    vanillaJar.toString(), "nogui")).start(false);
            Live.timing(paper.version(), scenario, "vanilla start", server.awaitStarted(START));
            assertThat(server.stop()).isZero();
            server.launch(null);
            Path world = server.world();
            List<Path> mca = Live.files(world, ".mca");
            Live.note(paper.version(), scenario, "vanilla world: " + mca.size() + " .mca files: " + mca.stream()
                    .map(p -> world.relativize(p).toString()).toList() + "; folders "
                    + listDirs(world.resolve("dimensions/minecraft")));
            assertThat(mca).isNotEmpty();

            Live.CliResult convert = Live.cli(server.dir(), "convert", world.toString());
            Live.note(paper.version(), scenario, "strata convert: exit " + convert.exitCode() + ": "
                    + convert.output().trim());
            assertThat(convert.exitCode()).as(convert.output()).isZero();
            assertThat(WorldGuard.isArmed(world)).isTrue();
            assertThat(Live.files(world, ".mca")).isEmpty();

            server.start(true);
            server.awaitStarted(START);
            assertThat(Live.grep(server.lines(), LIFTED.pattern())).hasSize(1);
            assertThat(Live.pregen(server, "world", 6, false, PREGEN).failed()).isZero();
            Live.Status status = Live.status(server, "world");
            Live.note(paper.version(), scenario, "status\n" + status.text());
            assertThat(status.errors()).isZero();
            assertThat(server.stop()).isZero();
            assertThat(Live.grep(server.lines(), Live.NATIVE_ACCESS.pattern())).isEmpty();
            assertNoForbiddenLines(server, List.of(), List.of(Live.NATIVE_ACCESS)); // the vanilla server's own
            assertThat(WorldGuard.isArmed(world)).isTrue();
            assertThat(Live.anvilFiles(world)).isEmpty();
            Live.CliResult cli = Live.cli(server.dir(), "verify", world.toString());
            assertThat(cli.exitCode()).as(cli.output()).isZero();
        }
    }

    /**
     * The CLI on a world that LAZY mode migrated in part (the world of step 6: some storages still have their
     * {@code .mca}, overlaid by newer Strata records and tombstones). What a server with Strata reads there is, per
     * slot, the latest Strata record (a tombstone reads as no chunk), else the {@code .mca} chunk.
     * {@code strata verify} must accept the world, and {@code strata export} must produce exactly those chunks.
     *
     * <p>Fails on HEAD 8e0d411: the CLI treats every {@code .mca}/{@code .strata} pair as an interrupted conversion
     * that must hold identical chunks (escalated in the Task 13 report).
     */
    @Order(24)
    @ParameterizedTest(name = "{0}")
    @MethodSource("versions")
    void cliHandlesALazilyMigratedWorld(Paper paper) throws Exception {
        String scenario = "cliOnLazyWorld";
        Path dir = Live.fresh(paper.root().resolve("cli-lazy"));
        Path world = dir.resolve("world");
        Live.copyTree(requireSnapshot(paper, LAZY_WORLD), world);
        Map<String, byte[]> effective = Live.effectiveChunks(world);
        Set<String> hidden = new TreeSet<>(Live.tombstones(world));
        hidden.retainAll(Live.readAllMca(world).keySet()); // tombstones that hide an .mca copy
        Live.note(paper.version(), scenario, hidden.size() + " .mca chunks hidden by Strata tombstones: "
                + hidden.stream().limit(5).toList());
        Live.CliResult verify = Live.cli(dir, "verify", world.toString());
        Live.note(paper.version(), scenario, "strata verify: exit " + verify.exitCode() + ": "
                + verify.output().lines().limit(6).toList());
        Live.CliResult export = Live.cli(dir, "export", world.toString());
        Live.note(paper.version(), scenario, "strata export: exit " + export.exitCode() + ": "
                + export.output().lines().filter(l -> !l.startsWith("error: ") || l.contains("exists"))
                .limit(6).toList());
        assertThat(verify.exitCode()).as(verify.output()).isZero();
        assertThat(export.exitCode()).as(export.output()).isZero();
        assertThat(Live.files(world, ".strata")).isEmpty();
        Map<String, byte[]> mca = Live.readAllMca(world);
        assertThat(mca.keySet()).isEqualTo(effective.keySet());
        assertThat(hidden.stream().filter(mca::containsKey).toList()).as("chunks hidden by tombstones").isEmpty();
        for (Map.Entry<String, byte[]> e : effective.entrySet()) {
            assertThat(mca.get(e.getKey())).as(e.getKey()).isEqualTo(e.getValue());
        }
    }

    /**
     * A Strata tombstone over an {@code .mca} copy, made on purpose (E1 follow-up): in a LAZY world that Paper stored
     * in {@code .mca} files, the entities of one chunk are killed, so Paper saves its entity chunk as a DELETE and
     * Strata writes a tombstone (R11) while the region's entities {@code .mca} still holds the old entities.
     * {@code strata verify} and {@code strata export} must keep that chunk deleted: the exported {@code .mca} has no
     * such chunk, and every other chunk is exactly what the LAZY world held.
     */
    @Order(25)
    @ParameterizedTest(name = "{0}")
    @MethodSource("versions")
    void deletedEntitiesStayDeletedThroughTheCli(Paper paper) throws Exception {
        String scenario = "tombstoneThroughExport";
        try (PaperServer server = fromSnapshot(paper, "tombstone", MCA_WORLD)) {
            Path world = server.world();
            Path entities = Live.overworld(world, StorageType.ENTITIES);
            String target = null;
            for (Map.Entry<String, byte[]> e : Live.readAllMca(world).entrySet()) {
                boolean entityChunk = e.getKey().startsWith(world.relativize(entities) + "|");
                if (entityChunk && Live.nbt(e.getValue()).get("Entities")
                        instanceof org.alex_melan.strata.format.nbt.ListTag list && !list.isEmpty()) {
                    target = e.getKey();
                    break;
                }
            }
            assertThat(target).as("an entity chunk with entities in the .mca world").isNotNull();
            long chunk = chunkOf(target);
            int bx = (int) (chunk >> 32) * 16;
            int bz = (int) chunk * 16;
            String box = "x=" + bx + ",y=-64,z=" + bz + ",dx=15,dy=383,dz=15";
            Pattern test = Pattern.compile("Test (passed|failed)");

            server.start(true);
            server.awaitStarted(START);
            server.command("forceload add " + bx + " " + bz);
            server.awaitLog(Pattern.compile("(?i)force ?load"), Duration.ofMinutes(1));
            boolean loaded = false;
            for (int i = 0; i < 60 && !loaded; i++) {
                server.command("execute if entity @e[type=!player," + box + "]");
                loaded = server.awaitLog(test, Duration.ofMinutes(1)).group(1).equals("passed");
                if (!loaded) {
                    PaperServer.sleep(1000);
                }
            }
            assertThat(loaded).as("the chunk's entities are loaded").isTrue();
            int emptyInARow = 0;
            for (int i = 0; i < 20 && emptyInARow < 2; i++) {
                server.command("kill @e[type=!player," + box + "]");
                PaperServer.sleep(1500); // dying mobs drop their loot; the next round kills it
                server.command("execute if entity @e[type=!player," + box + "]");
                emptyInARow = server.awaitLog(test, Duration.ofMinutes(1)).group(1).equals("failed")
                        ? emptyInARow + 1 : 0;
            }
            assertThat(emptyInARow).as("no entity left in the chunk").isEqualTo(2);
            server.command("forceload remove all");
            server.awaitLog(Pattern.compile("(?i)force ?load|unmarked"), Duration.ofMinutes(1));
            PaperServer.sleep(3000);
            Live.saveAllFlush(server);
            assertThat(server.stop()).isZero();
            assertNoForbiddenLines(server, List.of());

            Set<String> tombstones = Live.tombstones(world);
            Map<String, byte[]> mcaBefore = Live.readAllMca(world);
            Live.note(paper.version(), scenario, "killed the entities of " + target + " (blocks " + bx + ", " + bz
                    + "); tombstone written: " + tombstones.contains(target) + "; .mca copy still there: "
                    + mcaBefore.containsKey(target) + "; " + tombstones.size() + " tombstones in the world");
            assertThat(tombstones).as("Paper's DELETE became a tombstone").contains(target);
            assertThat(mcaBefore).as("the entities .mca still holds the old chunk").containsKey(target);
            Map<String, byte[]> effective = Live.effectiveChunks(world);
            assertThat(effective).doesNotContainKey(target);

            Live.CliResult verify = Live.cli(server.dir(), "verify", world.toString());
            assertThat(verify.exitCode()).as(verify.output()).isZero();
            Live.CliResult export = Live.cli(server.dir(), "export", world.toString());
            Live.note(paper.version(), scenario, "strata verify: exit " + verify.exitCode() + "; strata export: exit "
                    + export.exitCode() + ": " + export.output().lines().limit(3).toList());
            assertThat(export.exitCode()).as(export.output()).isZero();
            assertThat(Live.files(world, ".strata")).isEmpty();
            Map<String, byte[]> mca = Live.readAllMca(world);
            assertThat(mca).as("the deleted chunk stays deleted after export").doesNotContainKey(target);
            assertThat(mca.keySet()).isEqualTo(effective.keySet());
            for (Map.Entry<String, byte[]> e : effective.entrySet()) {
                assertThat(mca.get(e.getKey())).as(e.getKey()).isEqualTo(e.getValue());
            }
        }
    }

    // =================================================================================================================
    // Compaction (final review H-I4)
    // =================================================================================================================

    /**
     * Compaction on a running server. With {@code garbage-ratio: 0.02} and {@code min-garbage-bytes: 1024} a pregen of
     * radius 8 and two {@code rewrite} passes (every chunk saved twice more) make the region files compact while Paper
     * writes them. Without compaction the two passes leave close to two thirds of the region files dead (64.9 % in a
     * control run on 26.3, the files growing from 3.04 to 8.34 MB), so the check is non-vacuous: little dead data is
     * left, and the files did not grow with the rewrites. Then
     * {@code strata-cli verify} passes and a restart reads every chunk: nothing generated, no error, no quarantine.
     */
    @Order(26)
    @ParameterizedTest(name = "{0}")
    @MethodSource("versions")
    void compactionOnALiveServerKeepsEveryChunk(Paper paper) throws Exception {
        String scenario = "compaction";
        int radius = 8;
        try (PaperServer server = paper.prepare(Live.fresh(paper.root().resolve("compaction")))) {
            Path world = server.world();
            Path regions = Live.overworld(world, StorageType.CHUNK);
            server.strataConfig("compaction:\n  garbage-ratio: 0.02\n  min-garbage-bytes: 1024\n").start(true);
            server.awaitStarted(START);
            assertThat(Live.pregen(server, "world", radius, false, PREGEN).failed()).isZero();
            Live.saveAllFlush(server);
            long afterPregen = Live.bytes(Live.files(regions, ".strata"));
            for (int pass = 1; pass <= 2; pass++) {
                assertThat(Live.pregen(server, "world", radius, true, PREGEN).failed()).as("rewrite pass " + pass)
                        .isZero();
                Live.saveAllFlush(server);
            }
            Live.Status status = Live.status(server, "world");
            assertThat(status.errors()).isZero();
            assertThat(status.written()).as("the rewrite passes saved every chunk of the square twice more")
                    .isGreaterThanOrEqualTo(3 * square(radius));
            long afterRewrites = Live.bytes(Live.files(regions, ".strata"));
            assertThat(server.stop()).isZero();

            long size = 0;
            long garbage = 0;
            for (Path file : Live.files(regions, ".strata")) {
                RegionCoords r = RegionFileNames.parse(file.getFileName().toString(), "strata").orElseThrow();
                try (RegionContainer c = RegionContainer.openReadOnly(file, r.x(), r.z())) {
                    garbage += c.garbageBytes();
                }
                size += Files.size(file);
            }
            double dead = (double) garbage / size;
            Live.note(paper.version(), scenario, String.format(Locale.ROOT, "region .strata bytes: %d after the pregen,"
                    + " %d after two rewrite passes (%d chunks written), %d after the stop with %d dead (%.1f %%)",
                    afterPregen, afterRewrites, status.written(), size, garbage, 100 * dead));
            assertThat(dead).as("dead share of the region files: compaction ran").isLessThan(0.25);
            assertThat(afterRewrites).as("the rewrites did not pile up in the files").isLessThan(afterPregen * 3 / 2);
            assertThat(Live.anvilFiles(world)).isEmpty();
            assertClosedCleanly(world);

            Live.CliResult verify = Live.cli(server.dir(), "verify", world.toString());
            Live.note(paper.version(), scenario, "strata verify: exit " + verify.exitCode() + ": "
                    + verify.output().trim());
            assertThat(verify.exitCode()).as(verify.output()).isZero();

            server.start(true);
            server.awaitStarted(START);
            assertThat(Live.pregen(server, "world", radius, false, PREGEN).failed()).isZero();
            Live.Status again = Live.status(server, "world");
            Live.note(paper.version(), scenario, "status after the restart's pregen\n" + again.text());
            assertThat(again.generated()).isZero();
            assertThat(again.read()).isGreaterThanOrEqualTo(square(radius));
            assertThat(again.errors()).isZero();
            assertThat(again.quarantined()).isZero();
            assertThat(server.stop()).isZero();
            assertNoForbiddenLines(server, List.of(STRATA_ERROR, Pattern.compile("Compaction of .* failed")));
            assertThat(Files.exists(world.resolve("strata/quarantine"))).isFalse();
        }
    }

    // =================================================================================================================
    // Open items of stage 1: lz4 regions, the command's permission, a launcher without sun.java.command
    // =================================================================================================================

    /**
     * A world that Paper stored with {@code region-file-compression=lz4}: LAZY mode reads every chunk of it (R3: Paper
     * brings lz4-java, the plugin does not bundle it).
     */
    @Order(27)
    @ParameterizedTest(name = "{0}")
    @MethodSource("versions")
    void lz4RegionFilesAreRead(Paper paper) throws Exception {
        String scenario = "lz4";
        try (PaperServer server = paper.prepare(Live.fresh(paper.root().resolve("lz4")))) {
            Path world = server.world();
            server.property("region-file-compression", "lz4").strataConfig("worlds: [\"no-such-world\"]\n").start(true);
            server.awaitStarted(START);
            assertThat(Live.pregen(server, "world", 8, false, PREGEN).failed()).isZero();
            Live.saveAllFlush(server);
            assertThat(server.stop()).isZero();
            Path region = Live.overworld(world, StorageType.CHUNK).resolve("r.0.0.mca");
            assertThat(Live.compressionIds(region)).as("compression ids in " + region).containsExactly(4); // lz4
            Map<String, byte[]> old = Live.readAllMca(world);

            server.strataConfig("").start(true);
            server.awaitStarted(START);
            assertThat(Live.pregen(server, "world", 8, true, PREGEN).failed()).isZero();
            Live.Status status = Live.status(server, "world");
            Live.note(paper.version(), scenario, old.size() + " chunks in lz4 .mca files; status\n" + status.text());
            assertThat(status.generated()).as("nothing was generated anew").isZero();
            assertThat(status.read()).isGreaterThanOrEqualTo(square(8));
            assertThat(status.errors()).isZero();
            assertThat(server.stop()).isZero();
            assertThat(Live.files(world, ".strata")).isNotEmpty();
            assertNoForbiddenLines(server, List.of(STRATA_ERROR));
        }
    }

    /**
     * {@code /strata} is for operators ({@code strata.admin}, default op): the helper plugin runs
     * {@code strata export} as a sender without operator rights (an armor stand; a player needs a client), then again
     * after giving it the permission. Only the second one exports.
     */
    @Order(28)
    @ParameterizedTest(name = "{0}")
    @MethodSource("versions")
    void onlyOperatorsMayUseTheCommand(Paper paper) throws Exception {
        try (PaperServer server = fromSnapshot(paper, "permission", AFTER_PREGEN)) {
            HelperPlugin.build(PaperServer.cacheDir(paper.version(), paper.build()), server.dir().resolve("helper"),
                    server.dir().resolve("plugins/strata-live-helper.jar"));
            Path exported = server.world().resolve("strata/export");
            server.jvmArgs("-Dstrata.live.exportAs=armor_stand").start(true);
            server.awaitStarted(START);
            server.awaitLog(Pattern.compile("dispatched without strata.admin"), Duration.ofMinutes(1));
            server.awaitLog(Pattern.compile("dispatched with strata.admin"), Duration.ofMinutes(1));
            List<String> lines = server.lines();
            assertThat(Live.grep(lines, "after the command without strata.admin: exported=false")).hasSize(1);
            long deadline = System.nanoTime() + Duration.ofMinutes(1).toNanos();
            while (Live.files(exported, "r.0.0.mca").isEmpty()) {
                assertThat(System.nanoTime()).as("the permitted export arrives").isLessThan(deadline);
                PaperServer.sleep(100);
            }
            assertThat(server.stop()).isZero();
            assertNoForbiddenLines(server, List.of(STRATA_ERROR));
        }
    }

    /**
     * A launcher that does not set {@code sun.java.command} (a JVM embedded in another program), played by a main class
     * that clears it before it calls Paperclip: Strata cannot tell which world the server opens, so an armed world
     * stays armed and Paper refuses it.
     */
    @Order(29)
    @ParameterizedTest(name = "{0}")
    @MethodSource("versions")
    void aLauncherWithoutTheCommandLineKeepsTheGuard(Paper paper) throws Exception {
        try (PaperServer server = fromSnapshot(paper, "no-command-line", AFTER_PREGEN)) {
            Map<String, String> hashes = Live.strataHashes(server.world());
            server.launch(server.commandThroughMainClass(HelperPlugin.launcher(server.dir().resolve("launcher")),
                    HelperPlugin.LAUNCHER)).start(true);
            int code = server.awaitExit(EXIT);
            List<String> lines = server.lines();
            Live.note(paper.version(), "noCommandLine", "exit " + code + "; "
                    + Live.first(lines, "Strata cannot tell").orElse("(no bootstrap line)"));
            assertThat(Live.grep(lines, "\\[Strata\\] Strata cannot tell which world this server opens")).hasSize(1);
            assertThat(Live.grep(lines, INCOMPATIBLE.pattern())).isNotEmpty();
            assertThat(Live.grep(lines, PaperServer.DONE.pattern())).isEmpty();
            assertThat(WorldGuard.isArmed(server.world())).isTrue();
            assertThat(Live.strataHashes(server.world())).isEqualTo(hashes);
        }
    }

    // =================================================================================================================
    // The background recompression (spec 6.9)
    // =================================================================================================================

    private static final Pattern BACKGROUND = Pattern.compile("Background recompression: (.*)");
    private static final String IDLE = "waiting for chunks to become cold";

    /** The state of the background recompression in {@code /strata status}. */
    private static String background(PaperServer server) throws IOException {
        server.command("strata status");
        return server.awaitLog(BACKGROUND, Duration.ofMinutes(1)).group(1);
    }

    private static void awaitBackground(PaperServer server, java.util.function.Predicate<String> state)
            throws IOException {
        long deadline = System.nanoTime() + PREGEN.toNanos();
        String now = background(server);
        while (!state.test(now)) {
            assertThat(System.nanoTime()).as("background recompression: " + now).isLessThan(deadline);
            PaperServer.sleep(500);
            now = background(server);
        }
    }

    /**
     * The world of step 1 with {@code cold-after: 0s}: the first run stops in the middle of the recompression, the
     * second one saves chunks at the same time and lets it finish. Every chunk the server did not save keeps its
     * content; the third run reads everything back and generates nothing.
     */
    @Order(30)
    @ParameterizedTest(name = "{0}")
    @MethodSource("versions")
    void coldChunksAreRecompressedWhileTheServerRuns(Paper paper) throws Exception {
        String scenario = "coldChunksAreRecompressed";
        String config = "recompression:\n  cold-after: 0s\n  cpu-percent: 100\n  max-mspt: 1000\n";
        try (PaperServer server = fromSnapshot(paper, "recompression", AFTER_PREGEN)) {
            Path world = server.world();
            Map<String, byte[]> before = Live.decodeAllStrata(world);
            Map<String, ChunkEntry> entriesBefore = Live.strataEntries(world);
            long bytesBefore = Live.bytes(Live.files(world, ".strata"));

            server.strataConfig(config).start(true);
            server.awaitStarted(START);
            awaitBackground(server, state -> state.startsWith("recompressing"));
            PaperServer.sleep(1_000);
            long stopping = System.nanoTime();
            assertThat(server.stop()).isZero();
            Live.timing(paper.version(), scenario, "stop while recompressing", (System.nanoTime() - stopping) / 1e9);
            Map<String, ChunkEntry> halfway = Live.strataEntries(world);
            assertThat(dense(halfway)).as("dense chunks after the first run").isPositive();
            assertClosedCleanly(world);

            server.start(true);
            server.awaitStarted(START);
            awaitBackground(server, state -> state.startsWith("recompressing"));
            long working = System.nanoTime();
            assertThat(Live.pregen(server, "world", 8, true, PREGEN).failed()).isZero();
            awaitBackground(server, IDLE::equals);
            Live.timing(paper.version(), scenario, "the rest of the recompression", (System.nanoTime() - working) / 1e9);
            Live.Status status = Live.status(server, "world");
            Live.note(paper.version(), scenario, "status after the recompression\n" + status.text());
            assertThat(status.text()).contains("recompressed: ");
            assertThat(status.errors()).isZero();
            assertThat(status.quarantined()).isZero();
            assertThat(server.stop()).isZero();
            assertClosedCleanly(world);

            Map<String, byte[]> after = Live.decodeAllStrata(world);
            Map<String, ChunkEntry> entriesAfter = Live.strataEntries(world);
            assertThat(after.keySet()).containsAll(before.keySet());
            int compared = 0;
            for (Map.Entry<String, byte[]> chunk : before.entrySet()) {
                String key = chunk.getKey();
                if (entriesAfter.get(key).timestamp() == entriesBefore.get(key).timestamp()) {
                    assertThat(NbtEquality.semanticEquals(Live.nbt(after.get(key)), Live.nbt(chunk.getValue())))
                            .as(key).isTrue();
                    compared++;
                }
            }
            long bytesAfter = Live.bytes(Live.files(world, ".strata"));
            Live.note(paper.version(), scenario, String.format(Locale.ROOT, "%d of %d chunks not saved since and equal;"
                    + " %d dense; .strata files %d -> %d bytes (%.2fx)", compared, before.size(), dense(entriesAfter),
                    bytesBefore, bytesAfter, (double) bytesBefore / bytesAfter));
            assertThat(compared).as("chunks the server did not save").isGreaterThan(before.size() / 2);
            assertThat(dense(entriesAfter)).isGreaterThan(before.size() / 2);
            assertThat(bytesAfter).isLessThan(bytesBefore / 2);
            Live.CliResult cli = Live.cli(server.dir(), "verify", world.toString());
            assertThat(cli.exitCode()).as(cli.output()).isZero();

            server.strataConfig("recompression:\n  enabled: false\n").start(true);
            server.awaitStarted(START);
            assertThat(background(server)).isEqualTo("off");
            Live.Pregen pregen = Live.pregen(server, "world", RADIUS, false, PREGEN);
            Live.timing(paper.version(), scenario, "pregen world r" + RADIUS + " (dense, read back)",
                    pregen.seconds());
            assertThat(pregen.failed()).isZero();
            status = Live.status(server, "world");
            assertThat(status.generated()).isZero();
            assertThat(status.errors()).isZero();
            assertThat(server.stop()).isZero();
            assertNoForbiddenLines(server, List.of(STRATA_ERROR));
        }
    }

    private static long dense(Map<String, ChunkEntry> entries) {
        return entries.values().stream().filter(e -> e.codec() == CodecId.DENSE).count();
    }

    /** {@code convert-mca}: a world that Paper stored in {@code .mca} files has none once the pass is over. */
    @Order(31)
    @ParameterizedTest(name = "{0}")
    @MethodSource("versions")
    void mcaFilesAreConvertedInTheBackground(Paper paper) throws Exception {
        String scenario = "mcaFilesAreConvertedInTheBackground";
        try (PaperServer server = fromSnapshot(paper, "background-convert", MCA_WORLD)) {
            Path world = server.world();
            Map<String, byte[]> before = Live.effectiveChunks(world);
            server.strataConfig("recompression:\n  cold-after: 1h\n  cpu-percent: 100\n  max-mspt: 1000\n"
                    + "  convert-mca: true\n").start(true);
            server.awaitStarted(START);
            awaitBackground(server, IDLE::equals);
            Live.Status status = Live.status(server, "world");
            Live.note(paper.version(), scenario, "status after the pass\n" + status.text());
            assertThat(status.text()).contains("moved from .mca files: ");
            assertThat(status.errors()).isZero();
            assertThat(server.stop()).isZero();
            assertClosedCleanly(world);
            assertNoForbiddenLines(server, List.of(STRATA_ERROR));

            assertThat(Live.anvilFiles(world)).isEmpty();
            Map<String, byte[]> after = Live.decodeAllStrata(world);
            assertThat(after.keySet()).containsAll(before.keySet());
            long equal = 0;
            for (Map.Entry<String, byte[]> chunk : before.entrySet()) {
                if (NbtEquality.semanticEquals(Live.nbt(after.get(chunk.getKey())), Live.nbt(chunk.getValue()))) {
                    equal++;
                }
            }
            Live.note(paper.version(), scenario, equal + " of " + before.size() + " chunks as before; the server wrote "
                    + status.written());
            assertThat(before.size() - equal).as("only chunks that the server saved differ")
                    .isLessThan(before.size() / 10);
        }
    }

    // =================================================================================================================
    // helpers
    // =================================================================================================================

    /** A fresh server folder with a copy of a snapshot as its world. */
    static PaperServer fromSnapshot(Paper paper, String name, String snapshot) throws IOException {
        Path from = requireSnapshot(paper, snapshot);
        PaperServer server = paper.prepare(Live.fresh(paper.root().resolve(name)));
        Live.copyTree(from, server.world());
        return server;
    }

    static Path requireSnapshot(Paper paper, String name) {
        Path snapshot = paper.snapshot(name);
        assumeTrue(Files.isDirectory(snapshot), "needs " + snapshot + " (from an earlier scenario)");
        return snapshot;
    }

    static long square(int radius) {
        return (2L * radius + 1) * (2L * radius + 1);
    }

    static boolean inSquare(long chunk, int radius) {
        int x = (int) (chunk >> 32);
        int z = (int) chunk;
        return Math.abs(x) <= radius && Math.abs(z) <= radius;
    }

    /** Chunk coordinates of a {@link Live#key}, packed as {@code x << 32 | z}. */
    static long chunkOf(String key) {
        String[] parts = key.split("\\|");
        String[] r = parts[1].substring(2).split("\\.");
        int index = Integer.parseInt(parts[2]);
        int x = Integer.parseInt(r[0]) * 32 + index % 32;
        int z = Integer.parseInt(r[1]) * 32 + index / 32;
        return ((long) x << 32) | (z & 0xFFFFFFFFL);
    }

    static int indexOf(List<String> lines, String regex) {
        Pattern p = Pattern.compile(regex);
        for (int i = 0; i < lines.size(); i++) {
            if (p.matcher(lines.get(i)).find()) {
                return i;
            }
        }
        return -1;
    }

    /** Which version of a file lies at {@code file}: another one after every replacement (time and inode). */
    static Object version(Path file) throws IOException {
        var attributes = Files.readAttributes(file, java.nio.file.attribute.BasicFileAttributes.class);
        return attributes.lastModifiedTime() + " " + attributes.fileKey();
    }

    static void awaitArmed(Path world, Duration timeout) throws IOException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (true) {
            try {
                if (WorldGuard.isArmed(world)) {
                    return;
                }
            } catch (IOException e) {
                // between Paper's renames
            }
            assertThat(System.nanoTime()).as("%s armed within %s", world, timeout).isLessThan(deadline);
            PaperServer.sleep(20);
        }
    }

    /** Whether a {@code level.dat}-like file has {@code Data.Version.Series = "strata"}. */
    static boolean armedFile(Path levelDat) throws IOException {
        return org.alex_melan.strata.format.nbt.NbtIo.readGzip(levelDat).getCompound("Data")
                .flatMap(d -> d.getCompound("Version")).flatMap(v -> v.getString("Series"))
                .map("strata"::equals).orElse(false);
    }

    /**
     * Every {@code .strata} file ends with the checkpoint its header points to: a container writes one when it is
     * closed after a change, so a file whose last records are not covered was not closed (a bridge still open at the
     * end, checklist 10).
     */
    static void assertClosedCleanly(Path world) throws IOException {
        List<String> open = new ArrayList<>();
        for (Path file : Live.files(world, ".strata")) {
            if (!Live.endsWithItsCheckpoint(file)) {
                open.add(world.relativize(file).toString());
            }
        }
        assertThat(open).as(".strata files not closed cleanly").isEmpty();
    }

    /** Every folder named {@code strata} below the world (Strata's own folder must be the only one). */
    static List<Path> strataFolders(Path world) throws IOException {
        try (Stream<Path> walk = Files.walk(world)) {
            return walk.filter(Files::isDirectory).filter(p -> p.getFileName().toString().equals("strata")).toList();
        }
    }

    static List<String> listDirs(Path dir) throws IOException {
        if (!Files.isDirectory(dir)) {
            return List.of();
        }
        try (Stream<Path> list = Files.list(dir)) {
            return list.map(p -> p.getFileName().toString()).sorted().toList();
        }
    }

    static void assertNoForbiddenLines(PaperServer server, List<Pattern> extra) {
        assertNoForbiddenLines(server, extra, List.of());
    }

    /** {@link Live#NEVER} (minus {@code allowed}) plus {@code extra} must not appear in any run of the server. */
    static void assertNoForbiddenLines(PaperServer server, List<Pattern> extra, List<Pattern> allowed) {
        List<String> bad = Live.forbidden(server.allLines(), extra).stream()
                .filter(l -> allowed.stream().noneMatch(a -> a.matcher(l).find())).toList();
        assertThat(bad).as("forbidden console lines").isEmpty();
    }

    /** Exit code 1 without "Done", the reason in {@code logs/latest.log}, the world armed, no {@code .mca}. */
    static void assertHaltedBeforeDone(PaperServer server, int code, String reason) throws IOException {
        assertThat(code).as("exit code\n" + server.tail(40)).isEqualTo(1);
        assertThat(Live.grep(server.lines(), PaperServer.DONE.pattern())).isEmpty();
        String latest = server.latestLog();
        assertThat(Pattern.compile(reason).matcher(latest).find()).as("latest.log has /%s/:\n%s", reason,
                server.tail(30)).isTrue();
        assertThat(latest).contains("is halted now");
        assertThat(WorldGuard.isArmed(server.world())).isTrue();
        assertThat(Live.anvilFiles(server.world())).isEmpty();
        assertThat(Live.grep(server.lines(), "NoClassDefFoundError")).isEmpty();
    }

    static Map<String, Integer> countByType(List<Damage.Damaged> damaged) {
        Map<String, Integer> byType = new TreeMap<>();
        damaged.forEach(d -> byType.merge(d.file().getParent().getFileName().toString(), 1, Integer::sum));
        return byType;
    }

    /**
     * The quarantine gap instrument (checklist 14): every damaged slot whose latest record changed (overwritten or
     * deleted) must have a quarantine copy ({@code <type>-r.<x>.<z>-<index>-<epochSec>.rec}).
     */
    static void gapCheck(Paper paper, String scenario, Path world, List<Damage.Damaged> damaged) throws IOException {
        assertThat(damaged).as("the scenario damaged no record: nothing to check").isNotEmpty();
        Path quarantine = world.resolve("strata/quarantine");
        Set<String> quarantined = new HashSet<>();
        for (Path rec : Live.files(quarantine, ".rec")) {
            String name = rec.getFileName().toString();
            quarantined.add(name.substring(0, name.lastIndexOf('-')));
        }
        int overwritten = 0;
        int untouched = 0;
        List<String> gaps = new ArrayList<>();
        for (Damage.Damaged d : damaged) {
            String region = d.file().getFileName().toString().replace(".strata", "");
            RegionCoords r = RegionFileNames.parse(d.file().getFileName().toString(), "strata").orElseThrow();
            long offset;
            try (RegionContainer c = RegionContainer.openReadOnly(d.file(), r.x(), r.z())) {
                offset = c.entry(d.index() % 32, d.index() / 32).map(ChunkEntry::offset).orElse(-1L);
            }
            if (offset == d.offset()) {
                untouched++;
                continue;
            }
            overwritten++;
            String key = d.file().getParent().getFileName() + "-" + region + "-" + d.index();
            if (!quarantined.contains(key)) {
                gaps.add(key);
            }
        }
        Live.note(paper.version(), scenario, "quarantine gap check: " + overwritten + " damaged slots overwritten, "
                + untouched + " untouched, " + quarantined.size() + " quarantine copies, " + gaps.size() + " gaps"
                + (gaps.isEmpty() ? "" : ": " + gaps.stream().limit(20).toList()));
        assertThat(overwritten).as("no damaged slot was overwritten: the gap check proves nothing").isPositive();
        assertThat(gaps).as("damaged slots overwritten without a quarantine copy").isEmpty();
    }

    /**
     * Sizes after step 1: per storage type, the {@code .strata} bytes against what vanilla would store, estimated
     * from the same chunks: Paper's default {@code Deflater} (level 6) per chunk, 5-byte chunk header, 4 KiB sectors,
     * 8 KiB region header.
     */
    static void measure(Paper paper, String scenario, Path world) throws IOException {
        Map<String, byte[]> chunks = Live.decodeAllStrata(world);
        Map<String, long[]> byType = new TreeMap<>(); // chunks, raw, deflated sectors bytes, regions
        Map<String, Set<String>> regions = new TreeMap<>();
        Deflater deflater = new Deflater(Deflater.DEFAULT_COMPRESSION);
        byte[] buffer = new byte[1 << 20];
        for (Map.Entry<String, byte[]> e : chunks.entrySet()) {
            String[] parts = e.getKey().split("\\|");
            String type = parts[0];
            deflater.reset();
            deflater.setInput(e.getValue());
            deflater.finish();
            long deflated = 0;
            while (!deflater.finished()) {
                deflated += deflater.deflate(buffer);
            }
            long sectors = (5 + deflated + 4095) / 4096 * 4096;
            long[] t = byType.computeIfAbsent(type, k -> new long[3]);
            t[0]++;
            t[1] += e.getValue().length;
            t[2] += sectors;
            regions.computeIfAbsent(type, k -> new HashSet<>()).add(parts[1]);
        }
        deflater.end();
        StringBuilder text = new StringBuilder("sizes (vanilla = deflate-6 in 4 KiB sectors + 8 KiB headers):");
        for (Map.Entry<String, long[]> e : byType.entrySet()) {
            Path dir = world.resolve(e.getKey());
            long strata = Live.bytes(Live.files(dir, ".strata"));
            long vanilla = e.getValue()[2] + 8192L * regions.get(e.getKey()).size();
            text.append(String.format(Locale.ROOT, "%n  %s: %d chunks, NBT %d B, .strata %d B, vanilla ~%d B (%.2fx)",
                    e.getKey(), e.getValue()[0], e.getValue()[1], strata, vanilla, (double) vanilla / strata));
        }
        Live.note(paper.version(), scenario, text.toString());
    }
}
