import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordedFrame;
import jdk.jfr.consumer.RecordedStackTrace;
import jdk.jfr.consumer.RecordedThread;
import jdk.jfr.consumer.RecordingFile;

/**
 * R19 (Task 14): where the server thread spends its time during a {@code debug pregen}, from a flight recording of the
 * server. Plain JDK, no class path:
 *
 * <pre>
 * java docs/research/ServerThreadProfile.java &lt;recording.jfr&gt; &lt;window.txt&gt; [&lt;methods.tsv&gt;]
 * </pre>
 *
 * {@code window.txt} is what {@code BenchDriver mspt} writes into the server folder: the epoch millis of the pregen
 * command and of its last line; only events in between count. Prints, for the thread {@code Server thread}: execution
 * samples (all, and those with an {@code org.alex_melan} frame anywhere in the stack, by the first such frame), the
 * methods it spends its own time in, contended monitor entries and parks (with the Strata frames among them), and for
 * the whole JVM the garbage collection pauses and the samples of Strata code per thread. With a third argument it
 * also writes, per method, the server thread's samples in which it is the leaf ({@code self}) and in which it is
 * anywhere on the stack ({@code total}), to compare two recordings.
 */
public class ServerThreadProfile {

    static final String SERVER = "Server thread";
    static final String STRATA = "org.alex_melan.";

    public static void main(String[] args) throws Exception {
        String[] window = Files.readString(Path.of(args[1])).trim().split("\t");
        Instant from = Instant.ofEpochMilli(Long.parseLong(window[0]));
        Instant to = Instant.ofEpochMilli(Long.parseLong(window[1]));
        long serverSamples = 0;
        long serverStrata = 0;
        long serverNative = 0;
        long serverNativeStrata = 0;
        Map<String, Long> strataFirstFrame = new HashMap<>();
        Map<String, Long> strataStacks = new HashMap<>();
        Map<String, Long> selfTime = new HashMap<>();
        Map<String, Long> inclusive = new HashMap<>();
        Map<String, Long> workerStrata = new HashMap<>();
        Map<String, Long> strataByThread = new HashMap<>();
        Map<String, long[]> monitors = new HashMap<>(); // count, nanos
        Map<String, long[]> parks = new HashMap<>();
        Map<String, long[]> fileIo = new HashMap<>(); // per "<event> <file kind>": count, bytes
        double[] cpu = new double[3]; // samples, jvm user+system, machine total
        double[] serverCpu = new double[2]; // samples, user+system
        long gcCount = 0;
        Duration gcPauses = Duration.ZERO;
        long monitorStrata = 0;
        Duration monitorStrataTime = Duration.ZERO;
        long parkStrata = 0;
        Duration parkStrataTime = Duration.ZERO;
        try (RecordingFile file = new RecordingFile(Path.of(args[0]))) {
            while (file.hasMoreEvents()) {
                RecordedEvent e = file.readEvent();
                if (e.getStartTime().isBefore(from) || e.getStartTime().isAfter(to)) {
                    continue;
                }
                String type = e.getEventType().getName();
                RecordedThread thread = thread(e);
                String threadName = thread == null ? "?" : String.valueOf(thread.getJavaName());
                boolean server = SERVER.equals(threadName);
                switch (type) {
                    case "jdk.ExecutionSample", "jdk.NativeMethodSample" -> {
                        RecordedStackTrace stack = e.getStackTrace();
                        String first = firstStrataFrame(stack);
                        if (first != null) {
                            strataByThread.merge(threadName.replaceAll("[-#]?\\d+$", "-N") + " ("
                                    + (type.endsWith("NativeMethodSample") ? "native" : "java") + ")", 1L, Long::sum);
                        }
                        if (!server) {
                            if (first != null) {
                                workerStrata.merge(first, 1L, Long::sum);
                            }
                            continue;
                        }
                        boolean nat = type.equals("jdk.NativeMethodSample");
                        if (nat) {
                            serverNative++;
                        } else {
                            serverSamples++;
                            selfTime.merge(frame(stack, 0), 1L, Long::sum);
                            java.util.Set<String> seen = new java.util.HashSet<>();
                            for (int i = 0; stack != null && i < stack.getFrames().size(); i++) {
                                if (seen.add(frame(stack, i))) {
                                    inclusive.merge(frame(stack, i), 1L, Long::sum);
                                }
                            }
                        }
                        if (first != null) {
                            if (nat) {
                                serverNativeStrata++;
                            } else {
                                serverStrata++;
                            }
                            strataFirstFrame.merge(first, 1L, Long::sum);
                            strataStacks.merge(top(stack, 8), 1L, Long::sum);
                        }
                    }
                    case "jdk.JavaMonitorEnter" -> {
                        if (!server) {
                            continue;
                        }
                        String key = className(e, "monitorClass") + " <- " + firstAppFrame(e.getStackTrace())
                                + " (owner " + ownerName(e) + ")";
                        add(monitors, key, e.getDuration());
                        if (firstStrataFrame(e.getStackTrace()) != null
                                || className(e, "monitorClass").startsWith(STRATA)
                                || ownerName(e).contains("Strata")) {
                            monitorStrata++;
                            monitorStrataTime = monitorStrataTime.plus(e.getDuration());
                        }
                    }
                    case "jdk.ThreadPark" -> {
                        if (!server) {
                            continue;
                        }
                        String key = className(e, "parkedClass") + " <- " + firstAppFrame(e.getStackTrace());
                        add(parks, key, e.getDuration());
                        if (firstStrataFrame(e.getStackTrace()) != null) {
                            parkStrata++;
                            parkStrataTime = parkStrataTime.plus(e.getDuration());
                        }
                    }
                    case "jdk.FileRead", "jdk.FileWrite", "jdk.FileForce" -> {
                        String path = e.getString("path");
                        String kind = path == null ? "?" : path.replaceAll("^.*(\\.[A-Za-z_]+)(\\.tmp)?$", "$1$2");
                        long[] v = fileIo.computeIfAbsent(type.substring(4) + " " + kind, k -> new long[2]);
                        v[0]++;
                        if (e.hasField("bytesRead")) {
                            v[1] += Math.max(0, e.getLong("bytesRead"));
                        } else if (e.hasField("bytesWritten")) {
                            v[1] += Math.max(0, e.getLong("bytesWritten"));
                        }
                    }
                    case "jdk.CPULoad" -> {
                        cpu[0]++;
                        cpu[1] += e.getFloat("jvmUser") + e.getFloat("jvmSystem");
                        cpu[2] += e.getFloat("machineTotal");
                    }
                    case "jdk.ThreadCPULoad" -> {
                        if (server) {
                            serverCpu[0]++;
                            serverCpu[1] += e.getFloat("user") + e.getFloat("system");
                        }
                    }
                    case "jdk.GarbageCollection" -> {
                        gcCount++;
                        gcPauses = gcPauses.plus(e.getDuration("sumOfPauses"));
                    }
                    default -> { }
                }
            }
        }
        System.out.printf(Locale.ROOT, "window %s .. %s (%.1f s)%n", from, to,
                Duration.between(from, to).toMillis() / 1e3);
        System.out.printf(Locale.ROOT, "Server thread: %d java samples, %d with a Strata frame (%.2f %%); %d native"
                + " samples, %d with a Strata frame%n", serverSamples, serverStrata,
                serverSamples == 0 ? 0 : 100.0 * serverStrata / serverSamples, serverNative, serverNativeStrata);
        print("Server thread samples by first Strata frame", strataFirstFrame, 15);
        print("Server thread stacks (top 8 frames) with a Strata frame", strataStacks, 10);
        print("Server thread self time (leaf method of java samples)", selfTime, 25);
        System.out.printf(Locale.ROOT, "%nServer thread contended monitor entries: %d, %.1f ms; involving Strata: %d,"
                + " %.1f ms%n", monitors.values().stream().mapToLong(v -> v[0]).sum(),
                monitors.values().stream().mapToLong(v -> v[1]).sum() / 1e6, monitorStrata,
                monitorStrataTime.toNanos() / 1e6);
        printTimes(monitors, 12);
        System.out.printf(Locale.ROOT, "%nServer thread parks: %d, %.1f ms; with a Strata frame: %d, %.1f ms%n",
                parks.values().stream().mapToLong(v -> v[0]).sum(),
                parks.values().stream().mapToLong(v -> v[1]).sum() / 1e6, parkStrata, parkStrataTime.toNanos() / 1e6);
        printTimes(parks, 12);
        System.out.printf(Locale.ROOT, "%nGC: %d collections, %.1f ms of pauses%n", gcCount, gcPauses.toNanos() / 1e6);
        System.out.printf(Locale.ROOT, "CPU load (mean of %d samples): JVM %.1f %%, machine %.1f %%; server thread"
                + " %.2f %% of one core (%d samples)%n", (long) cpu[0], cpu[0] == 0 ? 0 : 100 * cpu[1] / cpu[0],
                cpu[0] == 0 ? 0 : 100 * cpu[2] / cpu[0], serverCpu[0] == 0 ? 0 : 100 * serverCpu[1] / serverCpu[0]
                        * Runtime.getRuntime().availableProcessors(), (long) serverCpu[0]);
        System.out.println();
        System.out.println("File I/O events (all threads; count, bytes):");
        fileIo.entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(en -> System.out.printf(Locale.ROOT,
                "  %-24s %8d  %,14d%n", en.getKey(), en.getValue()[0], en.getValue()[1]));
        print("Samples with a Strata frame, by thread (all threads)", strataByThread, 20);
        print("Samples of other threads by first Strata frame", workerStrata, 15);
        if (args.length > 2) {
            StringBuilder tsv = new StringBuilder("method\tself\ttotal\n");
            inclusive.forEach((m, n) -> tsv.append(m).append('\t').append(selfTime.getOrDefault(m, 0L)).append('\t')
                    .append(n).append('\n'));
            Files.writeString(Path.of(args[2]), tsv);
        }
    }

    static RecordedThread thread(RecordedEvent e) {
        if (e.hasField("sampledThread")) {
            return e.getThread("sampledThread");
        }
        return e.getThread();
    }

    static String ownerName(RecordedEvent e) {
        if (!e.hasField("previousOwner")) {
            return "?";
        }
        RecordedThread owner = e.getThread("previousOwner");
        return owner == null ? "?" : String.valueOf(owner.getJavaName());
    }

    static String className(RecordedEvent e, String field) {
        if (!e.hasField(field) || e.getClass(field) == null) {
            return "?";
        }
        return e.getClass(field).getName();
    }

    static String frame(RecordedStackTrace stack, int i) {
        if (stack == null || stack.getFrames().size() <= i) {
            return "?";
        }
        RecordedFrame f = stack.getFrames().get(i);
        return f.getMethod().getType().getName() + "." + f.getMethod().getName();
    }

    static String top(RecordedStackTrace stack, int n) {
        List<String> frames = new ArrayList<>();
        for (int i = 0; stack != null && i < Math.min(n, stack.getFrames().size()); i++) {
            frames.add(frame(stack, i));
        }
        return String.join("\n      <- ", frames);
    }

    static String firstStrataFrame(RecordedStackTrace stack) {
        if (stack == null) {
            return null;
        }
        for (RecordedFrame f : stack.getFrames()) {
            String type = f.getMethod().getType().getName();
            if (type.startsWith(STRATA)) {
                return type + "." + f.getMethod().getName();
            }
        }
        return null;
    }

    /** The first frame outside the JDK (or the leaf if there is none). */
    static String firstAppFrame(RecordedStackTrace stack) {
        if (stack == null) {
            return "?";
        }
        for (RecordedFrame f : stack.getFrames()) {
            String type = f.getMethod().getType().getName();
            if (!type.startsWith("java.") && !type.startsWith("jdk.") && !type.startsWith("sun.")) {
                return type + "." + f.getMethod().getName();
            }
        }
        return frame(stack, 0);
    }

    static void add(Map<String, long[]> map, String key, Duration d) {
        long[] v = map.computeIfAbsent(key, k -> new long[2]);
        v[0]++;
        v[1] += d.toNanos();
    }

    static void print(String title, Map<String, Long> counts, int n) {
        System.out.println();
        System.out.println(title + ":");
        counts.entrySet().stream().sorted(Map.Entry.<String, Long>comparingByValue().reversed()).limit(n)
                .forEach(en -> System.out.printf(Locale.ROOT, "  %6d  %s%n", en.getValue(), en.getKey()));
    }

    static void printTimes(Map<String, long[]> map, int n) {
        map.entrySet().stream().sorted(Comparator.comparingLong((Map.Entry<String, long[]> en) -> en.getValue()[1])
                .reversed()).limit(n).forEach(en -> System.out.printf(Locale.ROOT, "  %6d  %9.1f ms  %s%n",
                        en.getValue()[0], en.getValue()[1] / 1e6, en.getKey()));
    }
}
