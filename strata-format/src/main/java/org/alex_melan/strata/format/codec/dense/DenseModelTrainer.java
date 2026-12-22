package org.alex_melan.strata.format.codec.dense;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.function.Consumer;
import org.alex_melan.strata.format.StrataFormatException;
import org.alex_melan.strata.format.nbt.CompoundTag;
import org.alex_melan.strata.format.nbt.ListTag;
import org.alex_melan.strata.format.nbt.NbtIo;
import org.alex_melan.strata.format.nbt.StringTag;
import org.alex_melan.strata.format.nbt.Tag;

/**
 * Builds a {@link DenseModel} from sample chunks. First it counts, over most samples, how often each question was
 * answered with yes in each context; then it encodes the remaining samples and lets the mixers find their weights.
 *
 * <p>The same samples in the same order give the same model, whatever the number of threads.
 */
public final class DenseModelTrainer {

    /**
     * The tables together fit into the second-level cache of today's processors, which matters more for the speed than
     * anything else: tables eight times as big make the chunks 5 % smaller and take a third longer to decode.
     */
    private static final int CELL_TABLE_BITS = 18;

    private static final int TABLE_BITS = 18;
    private static final int MAX_VOCABULARY = 6000;
    private static final int LEAST_USES = 4;
    /** The learning rate of the weights in each pass over the held-out samples, as a power of two: ever slower. */
    private static final int[] LEARN_SHIFTS = {13, 14, 15};

    /** A sample chunk: its uncompressed NBT and the seed of its world. */
    public record Sample(byte[] raw, long seed) {}

    private final byte[] stateText;
    private final StateTable states;
    private final int threads;
    private final Consumer<String> log;

    /**
     * @param stateText the block states, see {@link StateTable}
     * @param log receives a line per step
     */
    public DenseModelTrainer(byte[] stateText, int threads, Consumer<String> log) throws StrataFormatException {
        this.stateText = stateText;
        this.states = new StateTable(stateText);
        this.threads = threads;
        this.log = log;
    }

    public DenseModel train(List<Sample> samples) throws IOException {
        String[] vocabulary = vocabulary(samples);
        byte[] materials = materials(samples);
        log.accept("vocabulary: " + vocabulary.length + " strings");

        AtomicLongArray cellCounts = new AtomicLongArray(1 << CELL_TABLE_BITS);
        AtomicLongArray counts = new AtomicLongArray(1 << TABLE_BITS);
        int[] cellWeights = new int[CellPredictor.SETS * CellPredictor.WIDTH];
        int[] weights = new int[Contexts.SETS * Contexts.WIDTH];
        DenseModel empty = new DenseModel(
                stateText, vocabulary, materials, new byte[1 << CELL_TABLE_BITS], cellWeights,
                new byte[1 << TABLE_BITS], weights);
        List<Sample> counted = new ArrayList<>();
        List<Sample> mixed = new ArrayList<>();
        for (int i = 0; i < samples.size(); i++) {
            (i % 5 == 4 ? mixed : counted).add(samples.get(i));
        }
        parallel(counted, sample -> run(
                sample, empty, RangeCoder.encoder(),
                new Workspace(empty, new CountingContexts(counts), new CountingCells(cellCounts))));
        byte[] cellTable = freeze(cellCounts);
        byte[] table = freeze(counts);
        log.accept("tables: from " + counted.size() + " chunks, " + used(cellTable) + " + " + used(table) + " entries");

        Arrays.fill(cellWeights, (1 << Contexts.WEIGHT_SHIFT) / 10);
        Arrays.fill(weights, (1 << Contexts.WEIGHT_SHIFT) / 6);
        for (int i = 0; i < Contexts.SETS; i++) {
            weights[i * Contexts.WIDTH + Contexts.WIDTH - 1] = 0;
        }
        DenseModel model =
                new DenseModel(stateText, vocabulary, materials, cellTable, cellWeights, table, weights);
        double[] cellSum = new double[cellWeights.length];
        double[] sum = new double[weights.length];
        for (int pass = 0; pass < LEARN_SHIFTS.length; pass++) {
            boolean last = pass == LEARN_SHIFTS.length - 1;
            double bits = 0;
            Workspace workspace = new Workspace(
                    model,
                    new LearningContexts(table, weights, LEARN_SHIFTS[pass]),
                    new LearningCells(cellTable, cellWeights, LEARN_SHIFTS[pass]));
            for (Sample sample : mixed) {
                RangeCoder coder = RangeCoder.encoder();
                run(sample, model, coder, workspace);
                bits += coder.finish().length * 8.0;
                if (last) {
                    add(cellSum, cellWeights);
                    add(sum, weights);
                }
            }
            log.accept(String.format("weights: %.1f bytes a chunk in pass %d", bits / 8 / mixed.size(), pass + 1));
        }
        average(cellSum, cellWeights, mixed.size());
        average(sum, weights, mixed.size());
        // Read back, so that this object is exactly what everyone else will load.
        return DenseModel.load(
                new DenseModel(stateText, vocabulary, materials, cellTable, cellWeights, table, weights).toBytes());
    }

    private static void add(double[] sum, int[] weights) {
        for (int i = 0; i < sum.length; i++) {
            sum[i] += weights[i];
        }
    }

    private static void average(double[] sum, int[] weights, int n) {
        for (int i = 0; i < sum.length; i++) {
            weights[i] = (int) Math.rint(sum[i] / n);
        }
    }

    private static CompoundTag parse(Sample sample) throws IOException {
        return NbtIo.readNamedRoot(new DataInputStream(new ByteArrayInputStream(sample.raw)));
    }

    private static void run(Sample sample, DenseModel model, RangeCoder coder, Workspace workspace)
            throws IOException {
        CompoundTag root = parse(sample);
        ChunkParts parts = new ChunkParts(root, model.states);
        if (parts.sections() == 0) {
            return;
        }
        Gradient gradient = DenseCodec.gradient(root, parts, sample.seed, model.states);
        DenseCodec.code(
                workspace, coder, model, gradient, DenseCodec.coordinate(root, "xPos"),
                DenseCodec.coordinate(root, "zPos"), sample.raw.length, root, parts, Map.of(), new ArrayList<>(), null);
    }

    private interface Task {
        void run(Sample sample) throws IOException;
    }

    private void parallel(List<Sample> samples, Task task) throws IOException {
        AtomicInteger next = new AtomicInteger();
        List<Exception> failures = Collections.synchronizedList(new ArrayList<>());
        List<Thread> workers = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            workers.add(Thread.ofPlatform().start(() -> {
                while (failures.isEmpty()) {
                    int i = next.getAndIncrement();
                    if (i >= samples.size()) {
                        return;
                    }
                    try {
                        task.run(samples.get(i));
                    } catch (IOException | RuntimeException e) {
                        failures.add(e);
                    }
                }
            }));
        }
        for (Thread worker : workers) {
            try {
                worker.join();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted", e);
            }
        }
        if (!failures.isEmpty()) {
            throw new IOException("A sample chunk could not be read", failures.get(0));
        }
    }

    /** Every string that several chunks use outside the block palettes, the most frequent first, then block names. */
    private String[] vocabulary(List<Sample> samples) throws IOException {
        Map<String, Integer> uses = new HashMap<>();
        parallel(samples, sample -> {
            Set<String> found = new HashSet<>();
            collect(parse(sample), found);
            synchronized (uses) {
                for (String s : found) {
                    uses.merge(s, 1, Integer::sum);
                }
            }
        });
        uses.merge(NbtCoder.END, samples.size(), Integer::sum);
        List<String> frequent = new ArrayList<>(uses.keySet());
        frequent.removeIf(s -> uses.get(s) < LEAST_USES || s.indexOf('\n') >= 0 || s.isEmpty());
        frequent.sort(Comparator.comparing((String s) -> -uses.get(s)).thenComparing(s -> s));
        Set<String> all = new LinkedHashSet<>(frequent.subList(0, Math.min(frequent.size(), MAX_VOCABULARY)));
        for (int i = 1; i <= states.size(); i++) {
            all.add(StateTable.blockOf(states.name(i)));
        }
        return all.toArray(String[]::new);
    }

    private static void collect(Tag tag, Set<String> found) {
        if (tag instanceof StringTag s) {
            found.add(s.value());
        } else if (tag instanceof ListTag l) {
            l.elements().forEach(e -> collect(e, found));
        } else if (tag instanceof CompoundTag c) {
            c.entries().forEach((key, value) -> {
                found.add(key);
                if (!key.equals("block_states")) {
                    collect(value, found);
                }
            });
        }
    }

    /** The 255 most frequent states get weights of their own. */
    private byte[] materials(List<Sample> samples) throws IOException {
        AtomicLongArray uses = new AtomicLongArray(states.size() + 1);
        parallel(samples, sample -> {
            ChunkParts parts = new ChunkParts(parse(sample), states);
            for (char state : parts.allBlocks()) {
                if (state <= states.size()) {
                    uses.getAndIncrement(state);
                }
            }
        });
        List<Integer> order = new ArrayList<>();
        for (int i = 1; i <= states.size(); i++) {
            order.add(i);
        }
        order.sort(Comparator.comparing((Integer i) -> -uses.get(i)).thenComparing(i -> i));
        byte[] materials = new byte[states.size() + 1];
        for (int i = 0; i < 255 && i < order.size() && uses.get(order.get(i)) > 1000; i++) {
            materials[order.get(i)] = (byte) (i + 1);
        }
        return materials;
    }

    private static byte[] freeze(AtomicLongArray counts) {
        byte[] table = new byte[counts.length()];
        for (int i = 0; i < table.length; i++) {
            long c = counts.get(i);
            if (c != 0) {
                double yes = c >>> 32;
                double no = c & 0xFFFFFFFFL;
                table[i] = (byte) Math.clamp(
                        Math.round(StrictMath.log((yes + 0.35) / (no + 0.35)) * 16), -127, 127);
            }
        }
        return table;
    }

    private static int used(byte[] table) {
        int n = 0;
        for (byte b : table) {
            n += b == 0 ? 0 : 1;
        }
        return n;
    }

    private static final class CountingContexts extends Contexts {

        private final AtomicLongArray counts;

        CountingContexts(AtomicLongArray counts) {
            super(new byte[1], new int[0]);
            this.counts = counts;
        }

        @Override
        int bit(int bit, int set, int inputs, int node) {
            for (int i = 0; i < inputs; i++) {
                counts.getAndAdd(context(i, node) & counts.length() - 1, bit == 0 ? 1 : 1L << 32);
            }
            return bit;
        }
    }

    private static final class CountingCells extends CellPredictor {

        private final AtomicLongArray counts;

        CountingCells(AtomicLongArray counts) {
            super(new byte[1], new int[0]);
            this.counts = counts;
        }

        @Override
        int bit(int bit, int shape, int material, int f0, int f1, int f2, int a0) {
            long one = bit == 0 ? 1 : 1L << 32;
            counts.getAndAdd(f0 & counts.length() - 1, one);
            counts.getAndAdd(f1 & counts.length() - 1, one);
            counts.getAndAdd(f2 & counts.length() - 1, one);
            return bit;
        }
    }

    /** Moves the weights after every bit so that the prediction would have been a little better. */
    private static final class LearningContexts extends Contexts {

        private final int[] weights;
        private final int shift;
        private final int[] in = new int[WIDTH];

        LearningContexts(byte[] frozen, int[] weights, int shift) {
            super(frozen, weights);
            this.weights = weights;
            this.shift = shift;
        }

        @Override
        int bit(int bit, int set, int inputs, int node) {
            inputs(in, inputs, node);
            int w = set * WIDTH;
            long dot = (long) weights[w + WIDTH - 1] << 8;
            for (int i = 0; i < 2 * inputs; i++) {
                dot += (long) in[i] * weights[w + i];
            }
            super.bit(bit, set, inputs, node);
            int error = (bit << 16) - Logistic.squash((int) (dot >> WEIGHT_SHIFT));
            for (int i = 0; i < 2 * inputs; i++) {
                weights[w + i] += in[i] * error >> shift;
            }
            weights[w + WIDTH - 1] += error << 8 >> shift;
            return bit;
        }
    }

    private static final class LearningCells extends CellPredictor {

        private final int[] weights;
        private final int shift;
        private final int[] in = new int[WIDTH];

        LearningCells(byte[] frozen, int[] weights, int shift) {
            super(frozen, weights);
            this.weights = weights;
            this.shift = shift;
        }

        @Override
        int bit(int bit, int shape, int material, int f0, int f1, int f2, int a0) {
            inputs(in, f0, f1, f2, a0);
            int s = shapeSet(shape);
            int m = materialSet(material);
            long dot = 0;
            for (int i = 0; i < WIDTH; i++) {
                dot += (long) in[i] * (weights[s + i] + weights[m + i]);
            }
            super.bit(bit, shape, material, f0, f1, f2, a0);
            int error = (bit << 16) - Logistic.squash((int) (dot >> Contexts.WEIGHT_SHIFT));
            for (int i = 0; i < WIDTH; i++) {
                int change = in[i] * error >> shift;
                weights[s + i] += change;
                weights[m + i] += change;
            }
            return bit;
        }
    }
}
