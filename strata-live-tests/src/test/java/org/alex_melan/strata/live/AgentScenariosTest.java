package org.alex_melan.strata.live;

import static org.alex_melan.strata.live.LiveScenariosTest.EXIT;
import static org.alex_melan.strata.live.LiveScenariosTest.INCOMPATIBLE;
import static org.alex_melan.strata.live.LiveScenariosTest.PAPER_26_1_2;
import static org.alex_melan.strata.live.LiveScenariosTest.PAPER_26_3;
import static org.alex_melan.strata.live.LiveScenariosTest.START;
import static org.alex_melan.strata.live.LiveScenariosTest.armedFile;
import static org.alex_melan.strata.live.LiveScenariosTest.assertClosedCleanly;
import static org.alex_melan.strata.live.LiveScenariosTest.assertNoForbiddenLines;
import static org.alex_melan.strata.live.LiveScenariosTest.selected;
import static org.alex_melan.strata.live.LiveScenariosTest.selection;
import static org.alex_melan.strata.live.LiveScenariosTest.version;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.alex_melan.strata.format.StorageType;
import org.alex_melan.strata.format.guard.WorldGuard;
import org.alex_melan.strata.live.LiveScenariosTest.Paper;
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
 * Mode B on real servers (spec 6.2): {@code -javaagent:plugins/strata.jar}. Every scenario makes its own world. Names
 * start with {@code agent}, so {@code -Dstrata.live.only=agent} selects them.
 */
@Tag("live")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class AgentScenariosTest {

    private static final int RADIUS = 6;
    private static final Pattern MODE_B = Pattern.compile("Paper integration: mode B \\(Strata agent\\): region cache"
            + " made replaceable, level\\.dat written protected by the server itself");
    private static final Pattern MODE_A = Pattern.compile("Paper integration: mode A"
            + " \\(reflection, no Strata agent\\)");
    private static final Pattern OPENED = Pattern.compile("\\[Strata\\] World '(\\S+)' \\((.+)\\) holds Strata data:"
            + " this server opens it through the Strata agent");
    /** JEP 500: the JVM's warning when reflection changes a final field. */
    private static final Pattern FINAL_FIELD = Pattern.compile("(?i)final field");
    private static final String AGENT = "-javaagent:plugins/strata.jar";
    /** The agent of a server without the plugin. */
    private static final String AGENT_ELSEWHERE = "-javaagent:" + Live.PLUGIN_JAR;
    /** A JDK that knows JEP 500 (26 or newer), unpacked by hand from adoptium.net after checking its sha256. */
    private static final Path NEWER_JDK = Live.RUN.resolve("cache/jdk/temurin-26");

    static Stream<Paper> versions() {
        return LiveScenariosTest.versions();
    }

    @BeforeEach
    void only(TestInfo info) {
        List<String> only = selection("strata.live.only");
        String method = info.getTestMethod().map(java.lang.reflect.Method::getName).orElse("");
        assumeTrue(only.isEmpty() || only.stream().anyMatch(method::contains), "not selected by strata.live.only");
    }

    private static PaperServer server(Paper paper, String folder) throws Exception {
        return paper.prepare(Live.fresh(paper.root().resolve(folder))).jvmArgs(AGENT);
    }

    /** A new world with some chunks in {@code .strata} files, saved and closed. */
    private static void makeWorld(PaperServer server) throws Exception {
        server.start(true).awaitStarted(START);
        assertThat(Live.pregen(server, "world", RADIUS, false, Duration.ofMinutes(10)).failed()).isZero();
        assertThat(server.stop()).isZero();
        assertThat(WorldGuard.isArmed(server.world())).isTrue();
    }

    private static void assertRefused(PaperServer server) throws Exception {
        Map<String, String> hashes = Live.strataHashes(server.world());
        server.awaitExit(EXIT);
        assertThat(Live.grep(server.lines(), INCOMPATIBLE.pattern())).as(server.tail(40)).isNotEmpty();
        assertThat(Live.grep(server.lines(), PaperServer.DONE.pattern())).isEmpty();
        assertThat(Live.anvilFiles(server.world())).isEmpty();
        assertThat(Live.strataHashes(server.world())).isEqualTo(hashes);
    }

    /**
     * The whole life of a world: created, saved, stopped, opened again, ended by SIGTERM, refused by plain Paper. From
     * its first save on its {@code level.dat} is never seen unarmed, and every chunk is read back.
     */
    @Order(1)
    @ParameterizedTest(name = "{0}")
    @MethodSource("versions")
    void agentWholeLifeCycle(Paper paper) throws Exception {
        String scenario = "agentWholeLifeCycle";
        try (PaperServer server = server(paper, "agent-life")) {
            Path world = server.world();
            Files.createDirectories(world);
            try (ArmedWatch watch = new ArmedWatch(world)) {
                server.start(true).awaitStarted(START);
                assertThat(Live.grep(server.lines(), MODE_B.pattern())).as(server.tail(40)).hasSize(1);
                for (String w : List.of("world", "world_nether", "world_the_end")) {
                    String installed = "Strata \\(LAZY\\) installed in world '" + w + "'$";
                    assertThat(Live.grep(server.lines(), installed)).hasSize(1);
                }
                assertThat(Live.pregen(server, "world", RADIUS, false, Duration.ofMinutes(10)).failed()).isZero();
                Live.saveAllFlush(server);
                assertThat(Live.status(server, "world").errors()).isZero();
                assertThat(Live.grep(server.linesSinceMark(), MODE_B.pattern())).as("/strata status").hasSize(1);
                assertThat(server.stop()).isZero();
                assertThat(Live.grep(server.lines(), "Strata waited|did not see the server stop")).isEmpty();
                assertThat(WorldGuard.isArmed(world)).isTrue();
                assertThat(armedFile(world.resolve("level.dat_old"))).isTrue();
                assertThat(Live.anvilFiles(world)).isEmpty();
                assertClosedCleanly(world);
                Map<String, byte[]> chunks = Live.decodeAllStrata(world);

                server.start(true).awaitStarted(START);
                assertThat(Live.grep(server.lines(), OPENED.pattern())).as(server.tail(40)).hasSize(1);
                assertThat(Live.pregen(server, "world", RADIUS, false, Duration.ofMinutes(10)).failed()).isZero();
                Live.Status status = Live.status(server, "world");
                assertThat(status.read()).isGreaterThanOrEqualTo(LiveScenariosTest.square(RADIUS));
                assertThat(status.generated()).as("nothing is generated anew").isZero();
                assertThat(status.errors()).isZero();
                server.command("save-off");
                Live.saveAllFlush(server);
                server.sigterm();
                assertThat(WorldGuard.isArmed(world)).isTrue();
                assertThat(Live.decodeAllStrata(world).keySet()).containsAll(chunks.keySet());

                assertThat(watch.versions()).as("saves seen").isGreaterThan(3);
                assertThat(watch.unarmed()).as("unarmed level.dat").isEmpty();
                Live.note(paper.version(), scenario, watch.summary());
            }
            assertNoForbiddenLines(server, List.of(FINAL_FIELD, LiveScenariosTest.STRATA_ERROR));

            server.jvmArgs().start(false);
            assertRefused(server);
        }
    }

    /**
     * {@code kill -9} at the moments at which mode A leaves the world open (ruling T12-a): while the server starts,
     * and around a save. Each time the world is armed, and plain Paper refuses it.
     */
    @Order(2)
    @ParameterizedTest(name = "{0}")
    @MethodSource("versions")
    void agentKill9NeverLeavesTheWorldOpen(Paper paper) throws Exception {
        String scenario = "agentKill9";
        try (PaperServer server = server(paper, "agent-kill9")) {
            Path world = server.world();
            // The very first level.dat of a new world is born armed
            server.start(true).awaitStarted(START);
            server.command("save-all flush");
            server.awaitLog(Pattern.compile("Saving the game"), Duration.ofMinutes(1));
            long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
            while (!Files.exists(world.resolve("level.dat"))) {
                assertThat(System.nanoTime()).as("the first level.dat").isLessThan(deadline);
                Thread.onSpinWait();
            }
            server.kill9();
            assertThat(WorldGuard.isArmed(world)).as("the first level.dat").isTrue();

            // "Preparing spawn area: n%" is only logged if that takes a while, "Prepared ..." always
            for (String moment : List.of("opens it through the Strata agent", "Preparing level",
                    "Prepar(ing|ed) spawn area", "Done \\(")) {
                server.start(true);
                server.awaitLog(Pattern.compile(moment), START);
                server.kill9();
                assertThat(WorldGuard.isArmed(world)).as("kill -9 at '" + moment + "'").isTrue();
            }
            server.jvmArgs().start(false); // as the last kill left it
            assertRefused(server);
            server.jvmArgs(AGENT);

            List<String> outcomes = new ArrayList<>();
            for (int millis : new int[] {0, 10, 20, 40}) {
                server.start(true).awaitStarted(START);
                Object before = version(world.resolve("level.dat"));
                server.command("save-all");
                server.awaitLog(Pattern.compile("Saving the game"), Duration.ofMinutes(1));
                PaperServer.sleep(millis);
                server.kill9();
                assertThat(WorldGuard.isArmed(world)).as("kill -9 " + millis + " ms after the save began").isTrue();
                Path file = Files.exists(world.resolve("level.dat")) ? world.resolve("level.dat")
                        : world.resolve("level.dat_old");
                outcomes.add(millis + " ms: rewritten=" + !version(file).equals(before));
            }
            // while the final save runs, after the plugins are disabled
            server.start(true).awaitStarted(START);
            server.command("stop");
            server.awaitLog(Pattern.compile("Saving worlds"), Duration.ofMinutes(1));
            server.kill9();
            assertThat(WorldGuard.isArmed(world)).as("kill -9 in the final save").isTrue();
            Live.note(paper.version(), scenario, "kill -9 after 'Saving the game': " + String.join(", ", outcomes)
                    + "; always armed");

            server.start(true).awaitStarted(START);
            assertThat(server.stop()).isZero();
            assertNoForbiddenLines(server, List.of(LiveScenariosTest.STRATA_ERROR));
        }
    }

    /** The agent without the plugin changes nothing: a normal world runs, an armed one is refused. */
    @Order(3)
    @ParameterizedTest(name = "{0}")
    @MethodSource("versions")
    void agentWithoutThePluginChangesNothing(Paper paper) throws Exception {
        try (PaperServer server = server(paper, "agent-alone")) {
            server.jvmArgs(AGENT_ELSEWHERE).start(false).awaitStarted(START);
            Live.saveAllFlush(server);
            assertThat(server.stop()).isZero();
            assertThat(armedFile(server.world().resolve("level.dat"))).isFalse();
            assertThat(Live.anvilFiles(server.world())).isNotEmpty();
            assertThat(server.world().resolve("strata")).doesNotExist();
            assertNoForbiddenLines(server, List.of(Pattern.compile("(?i)strata agent")));

            Live.fresh(server.world());
            makeWorld(server.jvmArgs(AGENT));
            server.jvmArgs(AGENT_ELSEWHERE).start(false);
            assertRefused(server);
            assertThat(WorldGuard.isArmed(server.world())).isTrue();
        }
    }

    /**
     * The bootstrapper opened the world, but Paper then does not create the plugin and goes on without it (here a
     * plugin it is made to depend on is missing, which Paper checks after the bootstrappers): the server is halted
     * before it generates anything, in both modes.
     */
    @Order(7)
    @ParameterizedTest(name = "{0}")
    @MethodSource("versions")
    void agentOrNotAPluginThatIsNotCreatedHaltsTheServer(Paper paper) throws Exception {
        String scenario = "agentPluginNotCreated";
        try (PaperServer server = server(paper, "agent-no-plugin")) {
            makeWorld(server);
            Map<String, String> hashes = Live.strataHashes(server.world());
            server.plugin(dependingOnAMissingPlugin(server.dir().resolve("depends.jar")));
            for (boolean agent : new boolean[] {true, false}) {
                (agent ? server.jvmArgs(AGENT) : server.jvmArgs()).start(true);
                int code = server.awaitExit(EXIT);
                assertThat(Live.grep(server.lines(), "UnknownDependencyException")).as(server.tail(40)).isNotEmpty();
                assertThat(Live.grep(server.lines(), INCOMPATIBLE.pattern())).as("the world was opened").isEmpty();
                LiveScenariosTest.assertHaltedBeforeDone(server, code, "The Strata plugin did not start");
                assertThat(Live.strataHashes(server.world())).isEqualTo(hashes);
                Live.note(paper.version(), scenario, (agent ? "mode B" : "mode A") + ": exit " + code + "; last lines "
                        + server.tail(3).replace('\n', '|'));
            }
        }
    }

    /** The Strata jar, but Paper needs a plugin that is not there before it creates Strata. */
    private static Path dependingOnAMissingPlugin(Path jar) throws Exception {
        Files.copy(Live.PLUGIN_JAR, jar, StandardCopyOption.REPLACE_EXISTING);
        try (FileSystem zip = FileSystems.newFileSystem(jar)) {
            Files.writeString(zip.getPath("paper-plugin.yml"), """

                    dependencies:
                      server:
                        NoSuchPlugin:
                          load: BEFORE
                          required: true
                    """, StandardOpenOption.APPEND);
        }
        return jar;
    }

    /** {@code -javaagent} given twice: the second one steps aside. */
    @Order(4)
    @Test
    void agentGivenTwiceRunsOnce() throws Exception {
        assumeTrue(selected(PAPER_26_3.version()), "26.3 is not selected");
        try (PaperServer server = server(PAPER_26_3, "agent-twice")) {
            server.jvmArgs(AGENT, AGENT_ELSEWHERE);
            makeWorld(server);
            assertThat(Live.grep(server.lines(), "Another Strata agent runs in this JVM already")).hasSize(1);
            assertThat(Live.grep(server.lines(), MODE_B.pattern())).hasSize(1);
            assertNoForbiddenLines(server, List.of(LiveScenariosTest.STRATA_ERROR));
        }
    }

    /**
     * JEP 500: a JVM that refuses to change final fields by reflection. Mode A cannot install Strata and halts before
     * the world is loaded; mode B works, without a word from the JVM.
     */
    @Order(5)
    @ParameterizedTest(name = "{0}")
    @MethodSource("versions")
    void agentWorksWhereFinalFieldsAreFinal(Paper paper) throws Exception {
        String scenario = "agentFinalFields";
        assumeTrue(Files.isExecutable(NEWER_JDK.resolve("bin/java")), "needs a JDK 26 in " + NEWER_JDK);
        String deny = "--illegal-final-field-mutation=deny";
        try (PaperServer server = server(paper, "agent-final").java(NEWER_JDK.resolve("bin/java"))) {
            server.jvmArgs(deny, AGENT);
            makeWorld(server);
            assertThat(Live.grep(server.lines(), MODE_B.pattern())).hasSize(1);
            assertNoForbiddenLines(server, List.of(FINAL_FIELD, LiveScenariosTest.STRATA_ERROR));

            Map<String, String> hashes = Live.strataHashes(server.world());
            server.jvmArgs(deny).start(true);
            int code = server.awaitExit(EXIT);
            assertThat(Live.grep(server.lines(), MODE_A.pattern())).hasSize(1);
            assertThat(Live.grep(server.lines(), "refuses to replace the final field.*-javaagent")).isNotEmpty();
            LiveScenariosTest.assertHaltedBeforeDone(server, code, "Strata could not be installed in world 'world'");
            assertThat(Live.strataHashes(server.world())).as("nothing was written").isEqualTo(hashes);

            // the default of that JDK: mode A works and the JVM warns
            server.jvmArgs().start(true).awaitStarted(START);
            Live.note(paper.version(), scenario, "mode A on " + NEWER_JDK.getFileName() + " without options: "
                    + Live.grep(server.lines(), FINAL_FIELD.pattern()));
            assertThat(server.stop()).isZero();

            server.jvmArgs(deny, AGENT).start(true).awaitStarted(START);
            assertThat(Live.pregen(server, "world", RADIUS, false, Duration.ofMinutes(10)).failed()).isZero();
            assertThat(Live.status(server, "world").generated()).isZero();
            assertThat(server.stop()).isZero();
            assertThat(WorldGuard.isArmed(server.world())).isTrue();
        }
    }

    /**
     * A world of 26.1.2 is opened by 26.3, which upgrades it by rebuilding its folder and writes a {@code level.dat}
     * of its own on the way: with the agent, it is armed in the new folder before that replaces the old one.
     */
    @Order(6)
    @Test
    void agentKeepsTheGuardWhilePaperUpgradesTheWorld() throws Exception {
        String scenario = "agentUpgrade";
        assumeTrue(selected(PAPER_26_3.version()) && selected(PAPER_26_1_2.version()), "needs both versions");
        Path old = PAPER_26_3.root().resolve("agent-upgrade-26.1.2");
        try (PaperServer server = PAPER_26_1_2.prepare(Live.fresh(old)).jvmArgs(AGENT)) {
            makeWorld(server);
        }
        for (boolean agent : new boolean[] {true, false}) {
            try (PaperServer server = server(PAPER_26_3, "agent-upgrade-" + (agent ? "b" : "a"))) {
                Path world = server.world();
                Live.copyTree(old.resolve("world"), world);
                Map<String, byte[]> chunks = Live.decodeAllStrata(world);
                if (!agent) {
                    server.jvmArgs();
                }
                try (ArmedWatch watch = new ArmedWatch(world)) {
                    server.start(true).awaitStarted(START);
                    assertThat(Live.grep(server.lines(), "Starting upgrade for world")).as(server.tail(40))
                            .isNotEmpty();
                    assertThat(Live.pregen(server, "world", RADIUS, false, Duration.ofMinutes(10)).failed()).isZero();
                    Live.Status status = Live.status(server, "world");
                    assertThat(status.generated()).as("nothing is generated anew").isZero();
                    assertThat(status.errors()).isZero();
                    assertThat(server.stop()).isZero();
                    Live.note(PAPER_26_3.version(), scenario, (agent ? "mode B: " : "mode A: ") + watch.summary());
                    if (agent) {
                        assertThat(watch.unarmed()).isEmpty();
                    } else {
                        assertThat(watch.unarmed()).as("the startup window of mode A (T12-a)").isNotEmpty();
                    }
                }
                assertThat(WorldGuard.isArmed(world)).isTrue();
                assertThat(WorldGuard.originalSeries(world)).isEqualTo("main");
                assertThat(Live.anvilFiles(world)).isEmpty();
                assertThat(Live.files(Live.overworld(world, StorageType.CHUNK), ".strata")).isNotEmpty();
                assertThat(Live.decodeAllStrata(world).keySet()).containsAll(chunks.keySet());
                assertNoForbiddenLines(server, List.of(LiveScenariosTest.STRATA_ERROR));
            }
        }
    }
}
