package org.alex_melan.strata.format.codec.dense;

import com.github.luben.zstd.Zstd;
import com.github.luben.zstd.ZstdException;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.zip.CRC32C;
import org.alex_melan.strata.format.StrataFormatException;

/**
 * Everything the dense codec has learnt in advance: the block states and names it knows, two tables of predictions and
 * the weights that combine them. A chunk names its model by {@link #id}, so a model must never change once chunks
 * have been written with it.
 */
public final class DenseModel {

    private static final int MAGIC = 0x5354444D; // "STDM"
    private static final int VERSION = 1;
    private static final int MAX_SIZE = 64 << 20;

    private static final int MAX_WORKSPACES = Runtime.getRuntime().availableProcessors();

    private final ConcurrentLinkedDeque<Workspace> workspaces = new ConcurrentLinkedDeque<>();
    private final int id;
    private final byte[] file;
    private final byte[] stateText;
    final StateTable states;
    final String[] vocabulary;
    final Map<String, Integer> vocabularyIndex;
    /** For each known state its class in the weights of {@link CellPredictor}; the last known state's for others. */
    final byte[] materials;

    final byte[] cellTable;
    final int[] cellWeights;
    final byte[] table;
    final int[] weights;

    DenseModel(
            byte[] stateText,
            String[] vocabulary,
            byte[] materials,
            byte[] cellTable,
            int[] cellWeights,
            byte[] table,
            int[] weights)
            throws StrataFormatException {
        this(null, stateText, vocabulary, materials, cellTable, cellWeights, table, weights);
    }

    private DenseModel(
            byte[] file,
            byte[] stateText,
            String[] vocabulary,
            byte[] materials,
            byte[] cellTable,
            int[] cellWeights,
            byte[] table,
            int[] weights)
            throws StrataFormatException {
        this.stateText = stateText;
        this.states = new StateTable(stateText);
        this.vocabulary = vocabulary;
        this.vocabularyIndex = new HashMap<>();
        for (int i = 0; i < vocabulary.length; i++) {
            vocabularyIndex.put(vocabulary[i], i);
        }
        this.materials = materials;
        this.cellTable = cellTable;
        this.cellWeights = cellWeights;
        this.table = table;
        this.weights = weights;
        if (materials.length != states.size() + 1
                || vocabulary.length >= 1 << 14
                || cellWeights.length != CellPredictor.SETS * CellPredictor.WIDTH
                || weights.length != Contexts.SETS * Contexts.WIDTH
                || Integer.bitCount(cellTable.length) != 1
                || Integer.bitCount(table.length) != 1) {
            throw new StrataFormatException("Dense model with parts of the wrong size");
        }
        this.file = file == null ? serialise() : file;
        CRC32C crc = new CRC32C();
        crc.update(this.file);
        this.id = (int) crc.getValue() == 0 ? 1 : (int) crc.getValue();
    }

    /** A workspace of a thread that is done with it, or a new one. */
    Workspace borrow() {
        Workspace free = workspaces.pollLast();
        return free == null ? new Workspace(this) : free;
    }

    void giveBack(Workspace workspace) {
        if (workspaces.size() < MAX_WORKSPACES) {
            workspaces.addLast(workspace);
        }
    }

    /** Names the model in every chunk that needs it; derived from the content, never 0. */
    public int id() {
        return id;
    }

    /** The model as a file; {@link #load} reads it back. */
    public byte[] toBytes() {
        return file.clone();
    }

    private byte[] serialise() {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try {
            DataOutputStream out = new DataOutputStream(bytes);
            block(out, stateText);
            block(out, String.join("\n", vocabulary).getBytes(StandardCharsets.UTF_8));
            block(out, materials);
            block(out, cellTable);
            ints(out, cellWeights);
            block(out, table);
            ints(out, weights);
            byte[] content = bytes.toByteArray();
            ByteArrayOutputStream result = new ByteArrayOutputStream();
            DataOutputStream header = new DataOutputStream(result);
            header.writeInt(MAGIC);
            header.writeInt(VERSION);
            header.writeInt(content.length);
            header.write(Zstd.compress(content, 19));
            return result.toByteArray();
        } catch (IOException e) {
            throw new AssertionError("writing to memory cannot fail", e);
        }
    }

    /**
     * Reads a model.
     *
     * @throws StrataFormatException if the bytes are not a model of a version that this code knows, or are damaged
     */
    public static DenseModel load(byte[] file) throws StrataFormatException {
        try {
            DataInputStream header = new DataInputStream(new ByteArrayInputStream(file));
            if (header.readInt() != MAGIC) {
                throw new StrataFormatException("Not a dense model");
            }
            int version = header.readInt();
            if (version != VERSION) {
                throw new StrataFormatException("Dense model of unknown version " + version);
            }
            int length = header.readInt();
            if (length < 0 || length > MAX_SIZE) {
                throw new StrataFormatException("Dense model of " + length + " bytes");
            }
            byte[] content = Zstd.decompress(header.readAllBytes(), length);
            DataInputStream in = new DataInputStream(new ByteArrayInputStream(content));
            return new DenseModel(
                    file.clone(),
                    block(in),
                    new String(block(in), StandardCharsets.UTF_8).split("\n"),
                    block(in),
                    block(in),
                    ints(in),
                    block(in),
                    ints(in));
        } catch (StrataFormatException e) {
            throw e;
        } catch (IOException | ZstdException | IllegalArgumentException e) {
            throw new StrataFormatException("Damaged dense model", e);
        }
    }

    private static void block(DataOutputStream out, byte[] data) throws IOException {
        out.writeInt(data.length);
        out.write(data);
    }

    private static byte[] block(DataInputStream in) throws IOException {
        int length = in.readInt();
        if (length < 0 || length > in.available()) {
            throw new StrataFormatException("Damaged dense model");
        }
        return in.readNBytes(length);
    }

    private static void ints(DataOutputStream out, int[] data) throws IOException {
        out.writeInt(data.length);
        for (int value : data) {
            out.writeInt(value);
        }
    }

    private static int[] ints(DataInputStream in) throws IOException {
        int length = in.readInt();
        if (length < 0 || length > in.available() / 4) {
            throw new StrataFormatException("Damaged dense model");
        }
        int[] data = new int[length];
        for (int i = 0; i < length; i++) {
            data[i] = in.readInt();
        }
        return data;
    }
}
