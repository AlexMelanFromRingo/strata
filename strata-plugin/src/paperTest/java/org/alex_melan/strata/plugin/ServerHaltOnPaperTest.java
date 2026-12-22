package org.alex_melan.strata.plugin;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.File;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The real {@link ServerHalt#now} in a JVM of its own, with Paper's logging configuration (another thread writes the
 * log) and the plugin in a class loader of its own, as in a server.
 */
class ServerHaltOnPaperTest {

    private static final String REASON = "why the server is halted";

    @TempDir
    Path dir;

    @Test
    void theReasonIsInTheLogAndOnTheConsole() throws Exception {
        Path console = dir.resolve("console.log");
        // More than the queue of Paper's asynchronous appender holds: the last line waits behind about 1000 others
        Process jvm = halting(5000).redirectOutput(console.toFile()).start();
        assertThat(jvm.waitFor(60, TimeUnit.SECONDS)).isTrue();

        assertThat(jvm.exitValue()).as(Files.readString(console)).isEqualTo(1);
        assertThat(Files.readAllLines(dir.resolve("logs/latest.log")).getLast()).contains(REASON);
        assertThat(Files.readAllLines(console).getLast()).contains(REASON);
    }

    @Test
    void aConsoleThatNobodyReadsDoesNotHoldUpTheHalt() throws Exception {
        // More than a pipe holds, less than the queue: only the thread that writes the log is stuck
        Process jvm = halting(900).start();
        try {
            assertThat(jvm.waitFor(60, TimeUnit.SECONDS)).as("halted").isTrue();
            assertThat(jvm.exitValue()).isEqualTo(1);
        } finally {
            jvm.destroyForcibly();
        }
    }

    /** A JVM that logs so many lines and then halts. */
    private ProcessBuilder halting(int lines) throws Exception {
        Path plugin = Path.of(ServerHalt.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        String others = Arrays.stream(System.getProperty("java.class.path").split(File.pathSeparator))
                .filter(entry -> !Path.of(entry).equals(plugin)).collect(Collectors.joining(File.pathSeparator));
        Path classPath = Files.writeString(dir.resolve("classpath"), "-cp \"" + others.replace("\\", "\\\\") + "\"");
        return new ProcessBuilder(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "@" + classPath, "-Dlog4j2.configurationFile=log4j2.xml", // Paper's, not log4j2-test.xml of these tests
                Halting.class.getName(), plugin.toUri().toString(), Integer.toString(lines)))
                .directory(dir.toFile()).redirectErrorStream(true);
    }

    /** The other JVM. It knows the plugin's classes by name only: they are not on its class path. */
    static final class Halting {

        private Halting() {
        }

        public static void main(String[] args) throws Exception {
            URLClassLoader loader = new URLClassLoader(new URL[] {java.net.URI.create(args[0]).toURL()},
                    Halting.class.getClassLoader());
            Class<?> guardLog = loader.loadClass("org.alex_melan.strata.plugin.GuardLog");
            Class<?> serverHalt = loader.loadClass("org.alex_melan.strata.plugin.ServerHalt");
            if (guardLog.getClassLoader() != loader || serverHalt.getClassLoader() != loader) {
                throw new IllegalStateException("the plugin is on the class path");
            }
            Logger logger = LoggerFactory.getLogger("Strata");
            var of = guardLog.getDeclaredMethod("of", Logger.class);
            of.setAccessible(true);
            Object log = of.invoke(null, logger);
            var now = serverHalt.getDeclaredMethod("now", guardLog, String.class);
            now.setAccessible(true);
            String filler = "x".repeat(200);
            for (int i = Integer.parseInt(args[1]); i > 0; i--) {
                logger.info("{} {}", i, filler);
            }
            now.invoke(null, log, REASON);
        }
    }
}
