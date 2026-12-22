import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.stream.Stream;
import java.util.zip.DeflaterOutputStream;
import org.alex_melan.strata.format.anvil.AnvilRegionReader;
import org.alex_melan.strata.format.codec.dense.DenseCodec;
import org.alex_melan.strata.format.codec.dense.DenseModel;
import org.alex_melan.strata.format.codec.dense.DenseModelTrainer;
import org.alex_melan.strata.format.codec.dense.DenseModels;
import org.alex_melan.strata.format.nbt.NbtIo;

/**
 * Trains and measures the models of the dense codec on worlds stored by Paper ({@code .mca}). Single-file program; the
 * CLI's shadow jar has everything it needs.
 *
 * <pre>
 * java --enable-native-access=ALL-UNNAMED -Xmx12g -cp strata-cli/build/libs/strata-cli-&lt;version&gt;.jar \
 *     docs/research/dense/DenseTool.java &lt;command&gt; ...
 * </pre>
 *
 * <ul>
 *   <li>{@code train <out> <n> <old version's states> <new version's states> <seed>=<world>...}: trains a model on
 *       {@code n} random chunks of each dimension of each world (a quarter of that in the end, which has little to
 *       learn) and writes {@code <id>.stdm} and {@code index.properties} into the folder {@code out} (to
 *       add a model to Strata, keep the old files and add its id to their {@code models}). The lists of
 *       block states come from {@code DumpBlockStates}. The same input gives the same model. Only train on worlds that
 *       may be published: a model contains names that occur in them.</li>
 *   <li>{@code bench <model file or "newest"> <n> <rounds> <seed>=<world>...}: the size of {@code n} random chunks of
 *       each dimension, against what they take in the {@code .mca} (whole sectors), and the time to encode and decode
 *       them on one thread (of each chunk the best of so many rounds).</li>
 *   <li>{@code golden <file> <n> <seed>=<world>...}: encodes {@code n} chunks of each dimension with the newest model,
 *       for the test that later builds still read them.</li>
 * </ul>
 */
public class DenseTool {

    private static final String[] DIMENSIONS = {"overworld", "the_nether", "the_end"};
    private static final int SECTOR = 4096;

    private record World(long seed, Path folder) {
        static World parse(String arg) {
            int at = arg.indexOf('=');
            return new World(Long.parseLong(arg.substring(0, at)), Path.of(arg.substring(at + 1)));
        }

        Path regions(String dimension) {
            return folder.resolve("dimensions/minecraft").resolve(dimension).resolve("region");
        }
    }

    public static void main(String[] args) throws Exception {
        Locale.setDefault(Locale.ROOT);
        List<World> worlds = new ArrayList<>();
        for (String arg : args) {
            if (arg.indexOf('=') > 0) {
                worlds.add(World.parse(arg));
            }
        }
        switch (args[0]) {
            case "train" ->
                train(Path.of(args[1]), Integer.parseInt(args[2]), Path.of(args[3]), Path.of(args[4]), worlds);
            case "bench" -> bench(args[1], Integer.parseInt(args[2]), Integer.parseInt(args[3]), worlds);
            case "golden" -> golden(Path.of(args[1]), Integer.parseInt(args[2]), worlds);
            default -> throw new IllegalArgumentException(args[0]);
        }
    }

    private static void train(Path out, int n, Path oldStates, Path newStates, List<World> worlds) throws Exception {
        List<DenseModelTrainer.Sample> samples = new ArrayList<>();
        for (World world : worlds) {
            for (String dimension : DIMENSIONS) {
                for (byte[] raw : sample(world.regions(dimension), dimension.equals("the_end") ? n / 4 : n)) {
                    samples.add(new DenseModelTrainer.Sample(raw, world.seed()));
                }
            }
        }
        Collections.shuffle(samples, new Random(1));
        System.out.println(samples.size() + " chunks");
        DenseModel model = new DenseModelTrainer(
                        states(oldStates, newStates), Runtime.getRuntime().availableProcessors(), System.out::println)
                .train(samples);
        String id = String.format("%08x", model.id());
        Files.createDirectories(out);
        Files.write(out.resolve(id + ".stdm"), model.toBytes());
        Files.writeString(out.resolve("index.properties"), "# Every model that a release has written chunks with, and the"
                + " one for new chunks.\nmodels=" + id + "\ndefault=" + id + "\n");
        System.out.println("model " + id + ", " + model.toBytes().length + " bytes");
    }

    /** The states of the new version; flag 32 marks those that blocked motion in only one of the two versions. */
    private static byte[] states(Path oldFile, Path newFile) throws IOException {
        Map<String, Integer> oldFlags = new HashMap<>();
        for (String line : Files.readAllLines(oldFile)) {
            String[] f = line.split("\t");
            oldFlags.put(f[0], Integer.parseInt(f[1]));
        }
        List<String> lines = new ArrayList<>();
        for (String line : Files.readAllLines(newFile)) {
            String[] f = line.split("\t");
            int flags = Integer.parseInt(f[1]) & 31;
            Integer before = oldFlags.get(f[0]);
            if (before != null && ((before ^ flags) & 4) != 0) {
                flags |= 32;
            }
            f[1] = Integer.toString(flags);
            lines.add(String.join("\t", f));
        }
        return String.join("\n", lines).getBytes(StandardCharsets.UTF_8);
    }

    private static void bench(String file, int n, int rounds, List<World> worlds) throws Exception {
        DenseModel model =
                file.equals("newest") ? DenseModels.newest() : DenseModel.load(Files.readAllBytes(Path.of(file)));
        for (World world : worlds) {
            for (String dimension : DIMENSIONS) {
                List<byte[]> raws = sample(world.regions(dimension), n);
                if (raws.isEmpty()) {
                    continue;
                }
                long sectors = 0;
                long bytes = 0;
                int refused = 0;
                List<byte[]> bodies = new ArrayList<>();
                long start = System.nanoTime();
                for (byte[] raw : raws) {
                    byte[] body = DenseCodec.encode(raw, model, world.seed());
                    refused += body == null ? 1 : 0;
                    bodies.add(body);
                    bytes += body == null ? raw.length : body.length;
                }
                double encode = (System.nanoTime() - start) / 1e6 / raws.size();
                for (byte[] raw : raws) {
                    sectors += (paperBytes(raw) + 5 + SECTOR - 1) / SECTOR * SECTOR;
                }
                long[] best = new long[raws.size()];
                Arrays.fill(best, Long.MAX_VALUE);
                for (int r = 0; r < rounds; r++) {
                    for (int i = 0; i < best.length; i++) {
                        if (bodies.get(i) != null) {
                            long t = System.nanoTime();
                            DenseCodec.decode(bodies.get(i), raws.get(i).length, model);
                            best[i] = Math.min(best[i], System.nanoTime() - t);
                        }
                    }
                }
                long[] times = Arrays.stream(best).filter(t -> t != Long.MAX_VALUE).sorted().toArray();
                System.out.printf(
                        "%s %-10s %d chunks, %d refused: Paper %.0f B, dense %.1f B (%.2fx); encode and verify %.2f ms;"
                                + " decode p50 %.2f, p90 %.2f, p99 %.2f ms%n",
                        world.folder().getParent().getFileName(), dimension, raws.size(), refused,
                        (double) sectors / raws.size(), (double) bytes / raws.size(), (double) sectors / bytes, encode,
                        times[times.length / 2] / 1e6, times[times.length * 9 / 10] / 1e6,
                        times[times.length * 99 / 100] / 1e6);
            }
        }
    }

    private static void golden(Path file, int n, List<World> worlds) throws Exception {
        List<byte[]> raws = new ArrayList<>();
        List<byte[]> bodies = new ArrayList<>();
        for (World world : worlds) {
            for (String dimension : DIMENSIONS) {
                for (byte[] raw : sample(world.regions(dimension), n)) {
                    raws.add(raw);
                    bodies.add(DenseCodec.encode(raw, DenseModels.newest(), world.seed()));
                }
            }
        }
        try (DataOutputStream out = new DataOutputStream(Files.newOutputStream(file))) {
            out.writeInt(raws.size());
            for (int i = 0; i < raws.size(); i++) {
                out.writeInt(raws.get(i).length);
                out.writeInt(bodies.get(i).length);
                out.write(bodies.get(i));
            }
        }
    }

    /** What Paper stores: deflate at its default level. */
    private static int paperBytes(byte[] raw) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (DeflaterOutputStream deflate = new DeflaterOutputStream(out)) {
            deflate.write(raw);
        }
        return out.size();
    }

    /** Up to {@code n} chunks from all over the region files of a folder; the same ones every time. */
    private static List<byte[]> sample(Path folder, int n) throws IOException {
        if (!Files.isDirectory(folder)) {
            return List.of();
        }
        List<Path> files;
        try (Stream<Path> list = Files.list(folder)) {
            files = list.filter(p -> p.toString().endsWith(".mca")).sorted().toList();
        }
        List<int[]> chunks = new ArrayList<>();
        for (int f = 0; f < files.size(); f++) {
            if (Files.size(files.get(f)) >= 2 * SECTOR) {
                try (AnvilRegionReader reader = AnvilRegionReader.open(files.get(f))) {
                    int file = f;
                    reader.presentIndexes().forEach(index -> chunks.add(new int[] {file, index}));
                }
            }
        }
        Collections.shuffle(chunks, new Random(5));
        List<int[]> chosen = new ArrayList<>(chunks.subList(0, Math.min(n, chunks.size())));
        chosen.sort((a, b) -> a[0] != b[0] ? Integer.compare(a[0], b[0]) : Integer.compare(a[1], b[1]));
        List<byte[]> raws = new ArrayList<>();
        AnvilRegionReader reader = null;
        int open = -1;
        try {
            for (int[] chunk : chosen) {
                if (chunk[0] != open) {
                    if (reader != null) {
                        reader.close();
                    }
                    reader = AnvilRegionReader.open(files.get(chunk[0]));
                    open = chunk[0];
                }
                byte[] raw = reader.readRaw(chunk[1] & 31, chunk[1] >> 5);
                NbtIo.readNamedRoot(new DataInputStream(new ByteArrayInputStream(raw)));
                raws.add(raw);
            }
        } finally {
            if (reader != null) {
                reader.close();
            }
        }
        return raws;
    }
}
