package org.alex_melan.strata.plugin;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

/**
 * A {@code session.lock} held, or probed, by another JVM: what a second server meets when a running server holds the
 * world (ruling R18). A lock held in the test's own JVM is a different case ({@code OverlappingFileLockException}).
 * The other JVM runs a single-file Java program from a temporary folder.
 */
final class OtherProcessLock implements AutoCloseable {

    private static final String PROGRAM = """
            import java.nio.channels.*;
            import java.nio.file.*;

            public class LockTool {
                public static void main(String[] args) throws Exception {
                    try (FileChannel ch = FileChannel.open(Path.of(args[1]), StandardOpenOption.WRITE)) {
                        FileLock lock = ch.tryLock();
                        if (args[0].equals("probe")) {
                            System.out.println(lock == null ? "held" : "free");
                            return;
                        }
                        System.out.println(lock == null ? "busy" : "locked");
                        System.out.flush();
                        System.in.read(); // until the test closes our stdin
                    }
                }
            }
            """;

    private final Process process;

    private OtherProcessLock(Process process) {
        this.process = process;
    }

    /** Locks {@code file} (which must exist) in another JVM; returns once it is locked. */
    static OtherProcessLock hold(Path file, Path scratch) throws IOException {
        Process p = start("hold", file, scratch);
        String line = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8)).readLine();
        if (!"locked".equals(line)) {
            p.destroyForcibly();
            throw new IOException("the other JVM could not lock " + file + ": " + line);
        }
        return new OtherProcessLock(p);
    }

    /** Whether another JVM finds {@code file} locked right now. */
    static boolean heldForOthers(Path file, Path scratch) throws IOException, InterruptedException {
        Process p = start("probe", file, scratch);
        String line = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8)).readLine();
        p.waitFor(30, TimeUnit.SECONDS);
        return "held".equals(line);
    }

    private static Process start(String mode, Path file, Path scratch) throws IOException {
        Path source = scratch.resolve("LockTool.java");
        if (!Files.exists(source)) {
            Files.writeString(source, PROGRAM);
        }
        Path java = Path.of(System.getProperty("java.home"), "bin", "java");
        return new ProcessBuilder(java.toString(), source.toString(), mode, file.toString())
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start();
    }

    @Override
    public void close() throws IOException {
        process.getOutputStream().close();
        try {
            if (!process.waitFor(30, TimeUnit.SECONDS)) {
                process.destroyForcibly();
            }
        } catch (InterruptedException e) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
        }
    }
}
