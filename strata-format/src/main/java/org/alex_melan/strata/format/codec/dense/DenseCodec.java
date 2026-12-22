package org.alex_melan.strata.format.codec.dense;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.zip.CRC32C;
import org.alex_melan.strata.format.StrataFormatException;
import org.alex_melan.strata.format.nbt.CompoundTag;
import org.alex_melan.strata.format.nbt.NbtEquality;
import org.alex_melan.strata.format.nbt.NbtIo;
import org.alex_melan.strata.format.nbt.NumericTags.IntTag;
import org.alex_melan.strata.format.nbt.Tag;
import org.jspecify.annotations.Nullable;

/**
 * The dense chunk codec: predicts a chunk from what it knows about Minecraft worlds and stores only what the
 * predictions get wrong. Much slower than zstd to write, slower to read, and a third of the size.
 *
 * <p>Lossless in the sense of {@link NbtEquality#semanticEquals}: the decoded NBT has the same content; the order of
 * the keys in some compounds may differ. {@link #encode} proves this for every chunk by decoding it again.
 *
 * <p>The body: a byte with the noise profile (bits 0-1) and whether zstd frames follow (bit 2); the world seed, if
 * there is a profile; the CRC-32C of the decoded NBT; the chunk's x and z; the zstd frames; the arithmetic code.
 */
public final class DenseCodec {

    private static final int PROFILE_MASK = 3;
    private static final int HAS_BLOBS = 4;

    /** Fields bigger than this go to zstd without trying: tables of contents of a warehouse, not terrain. */
    private static final int BLOB_BYTES = 24 << 10;
    /** The time limit for everything but terrain, in coded bits: about a third of the decoding time of a big chunk. */
    private static final int MAX_DECISIONS = 24_000;
    /** The same for what is in the sections besides blocks, biomes and light: normally next to nothing. */
    private static final int MAX_SECTION_DECISIONS = 1_000_000;
    /** After so many attempts to keep to the limits the chunk is left to zstd. */
    private static final int MAX_ROUNDS = 6;
    /** Chunks with more NBT than this are left to zstd. */
    private static final int MAX_RAW = 16 << 20;
    /** Workspaces that have coded more NBT than this are not kept. */
    private static final int KEEP_RAW = 1 << 20;

    private DenseCodec() {}

    /**
     * Encodes a chunk.
     *
     * @param raw the chunk's uncompressed NBT: a named root compound and nothing else
     * @param seed the world's seed if it is known; a wrong one does no harm
     * @return the body, or null if this codec cannot represent the chunk, or not one that decodes fast enough
     * @throws IllegalStateException if the codec fails or does not give the chunk back: a bug in it
     */
    public static byte @Nullable [] encode(byte[] raw, DenseModel model, @Nullable Long seed) {
        if (raw.length > MAX_RAW) {
            return null;
        }
        CompoundTag root;
        try {
            root = NbtIo.readNamedRoot(new DataInputStream(new ByteArrayInputStream(raw)));
        } catch (IOException e) {
            return null;
        }
        Workspace workspace = model.borrow();
        byte[] body;
        try {
            body = encode(root, raw.length, model, seed, workspace);
        } catch (StrataFormatException e) {
            return null;
        } catch (RuntimeException e) {
            throw new IllegalStateException("The dense codec failed; this is a bug in Strata, please report it", e);
        }
        if (body != null) {
            verify(body, root, raw.length, model, workspace);
        }
        giveBack(model, workspace, raw.length);
        return body;
    }

    private static void verify(byte[] body, CompoundTag root, int rawLength, DenseModel model, Workspace workspace) {
        IOException failure = null;
        workspace.scramble();
        try {
            byte[] decoded = decode(body, rawLength, model, workspace);
            if (NbtEquality.semanticEquals(
                    root, NbtIo.readNamedRoot(new DataInputStream(new ByteArrayInputStream(decoded))))) {
                return;
            }
        } catch (IOException e) {
            failure = e;
        }
        throw new IllegalStateException(
                "The dense codec does not give this chunk back; this is a bug in Strata, please report it", failure);
    }

    private static void giveBack(DenseModel model, Workspace workspace, int rawLength) {
        if (rawLength <= KEEP_RAW) {
            model.giveBack(workspace);
        }
    }

    private static byte @Nullable [] encode(
            CompoundTag root, int rawLength, DenseModel model, @Nullable Long seed, Workspace workspace)
            throws StrataFormatException {
        ChunkParts parts = new ChunkParts(root, model.states);
        Map<String, NbtCoder.Blob> blobs = new HashMap<>();
        for (Map.Entry<String, Tag> field : root.entries().entrySet()) {
            boolean modelled = parts.sections() > 0
                    && (field.getKey().equals("sections") || field.getKey().equals("Heightmaps"));
            if (!modelled && NbtCoder.payload(field.getValue()).length > BLOB_BYTES) {
                blobs.put(field.getKey(), NbtCoder.Blob.of(field.getValue()));
            }
        }
        Gradient gradient = gradient(root, parts, seed, model.states);
        for (int round = 0; round < MAX_ROUNDS; round++) {
            Map<String, Long> spent = new HashMap<>();
            byte[] body = encode(root, parts, gradient, rawLength, model, blobs, spent, workspace);
            if (Objects.requireNonNullElse(spent.remove("sections"), 0L) > MAX_SECTION_DECISIONS) {
                return null;
            }
            spent.remove("Heightmaps");
            long excess = spent.values().stream().mapToLong(Long::longValue).sum() - MAX_DECISIONS;
            if (excess <= 0) {
                return body;
            }
            // The most expensive fields become zstd frames, as many as it takes.
            List<Map.Entry<String, Long>> candidates = new ArrayList<>(spent.entrySet());
            candidates.removeIf(field -> blobs.containsKey(field.getKey()));
            candidates.sort(Map.Entry.<String, Long>comparingByValue()
                    .reversed()
                    .thenComparing(Map.Entry.comparingByKey()));
            for (Map.Entry<String, Long> field : candidates) {
                if (excess <= 0) {
                    break;
                }
                blobs.put(field.getKey(), NbtCoder.Blob.of(Objects.requireNonNull(root.get(field.getKey()))));
                excess -= field.getValue();
            }
        }
        return null;
    }

    private static byte[] encode(
            CompoundTag root,
            ChunkParts parts,
            Gradient gradient,
            int rawLength,
            DenseModel model,
            Map<String, NbtCoder.Blob> blobFields,
            Map<String, Long> spent,
            Workspace workspace)
            throws StrataFormatException {
        RangeCoder coder = RangeCoder.encoder();
        int x = coordinate(root, "xPos");
        int z = coordinate(root, "zPos");
        List<byte[]> blobs = new ArrayList<>();
        byte[] nbt = code(
                workspace, coder, model, gradient, x, z, rawLength, root, parts, blobFields, blobs, spent);
        CRC32C crc = new CRC32C();
        crc.update(nbt);

        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.write(gradient.profile() | (blobs.isEmpty() ? 0 : HAS_BLOBS));
        if (gradient.profile() != Gradient.NONE) {
            fixed(body, gradient.seed(), 8);
        }
        fixed(body, crc.getValue(), 4);
        varint(body, x << 1 ^ x >> 31);
        varint(body, z << 1 ^ z >> 31);
        if (!blobs.isEmpty()) {
            varint(body, blobs.size());
            for (byte[] blob : blobs) {
                varint(body, blob.length);
                body.writeBytes(blob);
            }
        }
        body.writeBytes(coder.finish());
        return body.toByteArray();
    }

    /**
     * Decodes a chunk to NBT.
     *
     * @param rawLength the length of the original NBT, which is that of the result
     * @throws StrataFormatException if the body is damaged or was not made with this model
     */
    public static byte[] decode(byte[] body, int rawLength, DenseModel model) throws StrataFormatException {
        if (rawLength > MAX_RAW) {
            throw new StrataFormatException("Damaged dense chunk: it declares " + rawLength + " bytes of NBT");
        }
        Workspace workspace = model.borrow();
        byte[] nbt = decode(body, rawLength, model, workspace);
        giveBack(model, workspace, rawLength);
        return nbt;
    }

    /** Decodes a chunk in a workspace, which is not fit for further use after an exception. */
    static byte[] decode(byte[] body, int rawLength, DenseModel model, Workspace workspace)
            throws StrataFormatException {
        try {
            DataInputStream in = new DataInputStream(new ByteArrayInputStream(body));
            int flags = in.readUnsignedByte();
            if (flags > (PROFILE_MASK | HAS_BLOBS) || (flags & PROFILE_MASK) > Gradient.NETHER) {
                throw new StrataFormatException("Dense chunk of an unknown version (flags " + flags + ")");
            }
            int profile = flags & PROFILE_MASK;
            Gradient gradient = new Gradient(profile, profile == Gradient.NONE ? 0 : in.readLong());
            int crc = in.readInt();
            int x = varint(in);
            int z = varint(in);
            List<byte[]> blobs = new ArrayList<>();
            if ((flags & HAS_BLOBS) != 0) {
                int count = varint(in);
                for (int i = 0; i < count; i++) {
                    int length = varint(in);
                    if (length < 0 || length > in.available()) {
                        throw new StrataFormatException("Damaged dense chunk: a zstd frame is cut off");
                    }
                    blobs.add(in.readNBytes(length));
                }
            }
            RangeCoder coder = RangeCoder.decoder(body, body.length - in.available(), in.available());
            byte[] nbt = code(
                    workspace, coder, model, gradient, x >>> 1 ^ -(x & 1), z >>> 1 ^ -(z & 1), rawLength, null, null,
                    Map.of(), blobs, null);
            CRC32C actual = new CRC32C();
            actual.update(nbt);
            if ((int) actual.getValue() != crc) {
                throw new StrataFormatException("Dense chunk is damaged: the checksum of its content is wrong");
            }
            return nbt;
        } catch (StrataFormatException e) {
            throw e;
        } catch (IOException e) {
            throw new StrataFormatException("Dense chunk is cut off", e);
        } catch (RuntimeException e) {
            // Damaged data can lead the models anywhere; whatever they trip over there is a symptom of the damage.
            throw new StrataFormatException("Damaged dense chunk: " + e, e);
        }
    }

    /** Both directions: codes the chunk and returns its NBT. */
    static byte[] code(
            Workspace workspace,
            RangeCoder coder,
            DenseModel model,
            Gradient gradient,
            int chunkX,
            int chunkZ,
            int rawLength,
            @Nullable CompoundTag root,
            @Nullable ChunkParts parts,
            Map<String, NbtCoder.Blob> blobFields,
            List<byte[]> blobs,
            @Nullable Map<String, Long> spent)
            throws StrataFormatException {
        Contexts cm = workspace.cm;
        cm.start(coder);
        workspace.cells.start(coder);
        Names names = new Names(cm, model.vocabulary, model.vocabularyIndex, rawLength);
        NbtCoder nbt = new NbtCoder(cm, names, rawLength, chunkX, chunkZ, parts, blobFields, blobs);
        NbtOut skeleton = new NbtOut(rawLength);
        skeleton.u8(Tag.TYPE_COMPOUND);
        skeleton.string("");
        nbt.root(root, skeleton);

        // The sections that have blocks, by their place in the list; their heights are consecutive.
        List<NbtCoder.SectionInfo> sections = nbt.sections;
        int first = -1;
        int count = 0;
        int[] volume = new int[sections.size()];
        for (int i = 0; i < volume.length; i++) {
            if (sections.get(i).blocks) {
                first = first < 0 ? i : first;
                if (sections.get(i).y != sections.get(first).y + count) {
                    throw new StrataFormatException("Damaged dense chunk: sections out of order");
                }
                count++;
            }
        }
        int lowest = first < 0 ? 0 : sections.get(first).y;
        for (int i = 0; i < volume.length; i++) {
            volume[i] = sections.get(i).y - lowest;
        }
        BlockCoder blocks = workspace.blocks;
        blocks.start(nbt, gradient, chunkX, chunkZ, count, lowest * 16, parts == null ? null : parts.literals);
        int[][] palettes = new int[count][];
        int[] forms = new int[count];
        if (parts != null) {
            for (int i = 0; i < volume.length; i++) {
                if (sections.get(i).blocks) {
                    System.arraycopy(
                            parts.blocks(i).cells(), 0, blocks.cell, volume[i] * ChunkParts.CELLS, ChunkParts.CELLS);
                    palettes[volume[i]] = parts.blocks(i).palette();
                    forms[volume[i]] = parts.blocks(i).form();
                }
            }
        }
        blocks.code();
        int form = 0;
        for (int s = 0; s < count; s++) {
            palettes[s] = blocks.palette(s, palettes[s]);
            form = forms[s] = blocks.form(forms[s], s == 0 ? 3 : form);
        }

        BiomeCoder biomeCoder = new BiomeCoder(cm, names);
        ChunkParts.Biomes[] biomes = new ChunkParts.Biomes[volume.length];
        for (int i = 0; i < volume.length; i++) {
            if (sections.get(i).biomes) {
                biomes[i] = biomeCoder.section(parts == null ? null : parts.biomes(i));
            }
        }

        int[][] heights = null;
        if (parts != null) {
            heights = new int[nbt.heightmaps.size()][];
            for (int i = 0; i < heights.length; i++) {
                heights[i] = HeightmapCoder.unpack(parts.heightmap(i));
            }
        }
        heights = new HeightmapCoder(cm, model.states, blocks.cell, blocks.cellCount()).code(nbt.heightmaps, heights);

        workspace.light.start(blocks.cell, blocks.cellCount());
        byte[][][] light = {
            light(false, workspace.light, sections, volume, count, parts),
            light(true, workspace.light, sections, volume, count, parts)
        };

        NbtOut[] deferred = new NbtOut[nbt.deferred.size()];
        for (int i = 0; i < deferred.length; i++) {
            long start = cm.decisions;
            deferred[i] = new NbtOut(rawLength);
            nbt.deferred(nbt.deferred.get(i), deferred[i]);
            nbt.spent.merge(nbt.deferred.get(i).name(), cm.decisions - start, Long::sum);
        }
        if (spent != null) {
            spent.putAll(nbt.spent);
        }

        NbtOut out = new NbtOut(rawLength);
        int from = 0;
        for (int i = 0; i < skeleton.holeCount(); i++) {
            int position = skeleton.holePosition(i);
            out.bytes(skeleton.buffer(), from, position - from);
            from = position;
            int index = skeleton.holeTag(i) & 0xFFFF;
            switch (skeleton.holeTag(i) & ~0xFFFF) {
                case NbtCoder.HOLE_BLOCKS -> blocks(out, blocks, volume[index], palettes, forms);
                case NbtCoder.HOLE_BIOMES -> biomes(out, biomes[index]);
                case NbtCoder.HOLE_BLOCK_LIGHT -> light(out, light[0][volume[index] + 1]);
                case NbtCoder.HOLE_SKY_LIGHT -> light(out, light[1][volume[index] + 1]);
                case NbtCoder.HOLE_HEIGHTMAP -> longs(out, HeightmapCoder.pack(heights[index]));
                default -> out.bytes(deferred[index].buffer(), 0, deferred[index].size());
            }
        }
        out.bytes(skeleton.buffer(), from, skeleton.size() - from);
        if (out.size() != rawLength) {
            throw new StrataFormatException(
                    "Dense chunk decodes to " + out.size() + " bytes instead of the " + rawLength + " it declares");
        }
        return out.toByteArray();
    }

    private static byte[][] light(
            boolean sky,
            LightCoder coder,
            List<NbtCoder.SectionInfo> sections,
            int[] volume,
            int count,
            @Nullable ChunkParts parts)
            throws StrataFormatException {
        boolean[] present = new boolean[count + 2];
        byte[][] actual = parts == null ? null : new byte[count + 2][];
        boolean any = false;
        for (int i = 0; i < volume.length; i++) {
            if (sky ? sections.get(i).skyLight : sections.get(i).blockLight) {
                int at = volume[i] + 1;
                if (at < 0 || at >= present.length || present[at]) {
                    throw new StrataFormatException("Damaged dense chunk: light in the wrong place");
                }
                any = true;
                present[at] = true;
                if (actual != null) {
                    actual[at] = parts.light(i, sky);
                }
            }
        }
        return any ? coder.code(sky, present, actual) : new byte[0][];
    }

    private static void blocks(NbtOut out, BlockCoder blocks, int section, int[][] palettes, int[] forms)
            throws StrataFormatException {
        int[] palette = palettes[section];
        if (palette.length > 1) {
            blocks.pack(out, section, palette);
        }
        boolean strings = true;
        for (int state : palette) {
            strings &= blocks.isPlain(state, forms[section]);
        }
        out.u8(Tag.TYPE_LIST);
        out.string("palette");
        out.u8(strings ? Tag.TYPE_STRING : Tag.TYPE_COMPOUND);
        out.number(palette.length, 4);
        for (int state : palette) {
            boolean wrap = !strings && blocks.isPlain(state, forms[section]);
            if (wrap) {
                out.u8(Tag.TYPE_STRING);
                out.string("");
            }
            byte[] entry = blocks.entry(state, forms[section]);
            out.bytes(entry, 0, entry.length);
            if (wrap) {
                out.u8(Tag.TYPE_END);
            }
        }
        out.u8(Tag.TYPE_END);
    }

    private static void biomes(NbtOut out, ChunkParts.Biomes biomes) throws StrataFormatException {
        String[] palette = biomes.palette();
        if (palette.length > 1) {
            int bits = ChunkParts.bits(palette.length, 1);
            int perLong = 64 / bits;
            out.u8(Tag.TYPE_LONG_ARRAY);
            out.string("data");
            out.number((ChunkParts.BIOME_CELLS + perLong - 1) / perLong, 4);
            for (int i = 0; i < ChunkParts.BIOME_CELLS; i += perLong) {
                long word = 0;
                for (int k = 0; k < perLong && i + k < ChunkParts.BIOME_CELLS; k++) {
                    word |= (long) biomes.cells()[i + k] << k * bits;
                }
                out.number(word, 8);
            }
        }
        out.u8(Tag.TYPE_LIST);
        out.string("palette");
        out.u8(Tag.TYPE_STRING);
        out.number(palette.length, 4);
        for (String name : palette) {
            out.string(name);
        }
        out.u8(Tag.TYPE_END);
    }

    private static void light(NbtOut out, byte[] light) throws StrataFormatException {
        out.number(light.length, 4);
        out.bytes(light, 0, light.length);
    }

    private static void longs(NbtOut out, long[] longs) throws StrataFormatException {
        out.number(longs.length, 4);
        for (long value : longs) {
            out.number(value, 8);
        }
    }

    static int coordinate(CompoundTag root, String key) {
        return root.get(key) instanceof IntTag t ? t.value() : 0;
    }

    /** The noise that explains the chunk's bedrock, if any does. */
    static Gradient gradient(CompoundTag root, ChunkParts parts, @Nullable Long seed, StateTable states) {
        Gradient none = new Gradient(Gradient.NONE, 0);
        char[] lowest = parts.lowestBlocks();
        if (seed == null || lowest == null) {
            return none;
        }
        int bedrock = states.indexOf("minecraft:bedrock");
        int x = coordinate(root, "xPos") << 4;
        int z = coordinate(root, "zPos") << 4;
        int minY = parts.lowestSection() << 4;
        for (int profile = Gradient.OVERWORLD; profile <= Gradient.NETHER; profile++) {
            Gradient gradient = new Gradient(profile, seed);
            int wrong = 0;
            for (int i = 256; i < 5 * 256; i++) {
                boolean expected = gradient.bedrock(x + (i & 15), minY + (i >> 8), z + (i >> 4 & 15), minY);
                wrong += expected == (lowest[i] == bedrock) ? 0 : 1;
            }
            if (wrong < 100) {
                return gradient;
            }
        }
        return none;
    }

    private static void fixed(ByteArrayOutputStream out, long value, int width) {
        for (int shift = 8 * width - 8; shift >= 0; shift -= 8) {
            out.write((int) (value >>> shift));
        }
    }

    private static void varint(ByteArrayOutputStream out, int value) {
        while ((value & ~0x7F) != 0) {
            out.write(value & 0x7F | 0x80);
            value >>>= 7;
        }
        out.write(value);
    }

    private static int varint(DataInputStream in) throws IOException {
        int value = 0;
        for (int shift = 0; shift < 35; shift += 7) {
            int b = in.readUnsignedByte();
            value |= (b & 0x7F) << shift;
            if (b < 0x80) {
                return value;
            }
        }
        throw new StrataFormatException("Damaged dense chunk: number too long");
    }
}
