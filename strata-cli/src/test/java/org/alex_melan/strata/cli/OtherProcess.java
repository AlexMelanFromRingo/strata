package org.alex_melan.strata.cli;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.TimeUnit;

/**
 * Another JVM that holds a {@code session.lock} as a running server does, or tries to take it as a starting one does.
 * Within one JVM neither can be told from the other's: Java itself refuses the second lock, and closing any channel of
 * the file releases the lock of the whole process on Linux.
 */
final class OtherProcess implements AutoCloseable {

    private final Process process;

    private OtherProcess(Process process) {
        this.process = process;
    }

    /** Locks {@code file} in another process; returns once it is locked. */
    static OtherProcess holding(Path file) throws IOException {
        Process process = start("hold", file);
        String answer = firstLine(process);
        if (!"locked".equals(answer)) {
            process.destroyForcibly();
            throw new IOException("the other process could not lock " + file + ": " + answer);
        }
        return new OtherProcess(process);
    }

    /** What a process that starts now finds: {@code held} or {@code free}. */
    static String probe(Path file) throws IOException {
        return firstLine(start("probe", file));
    }

    private static String firstLine(Process process) throws IOException {
        return new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8)).readLine();
    }

    private static Process start(String mode, Path file) throws IOException {
        return new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-Xmx32m",
                "-cp", System.getProperty("java.class.path"), OtherProcess.class.getName(), mode, file.toString())
                .redirectError(ProcessBuilder.Redirect.INHERIT)
                .start();
    }

    @Override
    public void close() throws IOException {
        process.getOutputStream().close(); // the other process waits for the end of its input
        try {
            if (!process.waitFor(30, TimeUnit.SECONDS)) {
                process.destroyForcibly();
            }
        } catch (InterruptedException e) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
        }
    }

    /** The other process. */
    public static void main(String[] args) throws IOException {
        try (FileChannel channel = FileChannel.open(Path.of(args[1]), StandardOpenOption.WRITE)) {
            FileLock lock = channel.tryLock();
            if (args[0].equals("probe")) {
                System.out.println(lock == null ? "held" : "free");
                return;
            }
            System.out.println(lock == null ? "busy" : "locked");
            System.out.flush();
            System.in.read();
        }
    }
}
