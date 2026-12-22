package org.alex_melan.strata.format.codec.dense;

import com.github.luben.zstd.Zstd;
import com.github.luben.zstd.ZstdException;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.alex_melan.strata.format.StrataFormatException;
import org.alex_melan.strata.format.nbt.ArrayTags.ByteArrayTag;
import org.alex_melan.strata.format.nbt.ArrayTags.IntArrayTag;
import org.alex_melan.strata.format.nbt.ArrayTags.LongArrayTag;
import org.alex_melan.strata.format.nbt.CompoundTag;
import org.alex_melan.strata.format.nbt.ListTag;
import org.alex_melan.strata.format.nbt.NbtIo;
import org.alex_melan.strata.format.nbt.NumericTags.ByteTag;
import org.alex_melan.strata.format.nbt.NumericTags.DoubleTag;
import org.alex_melan.strata.format.nbt.NumericTags.FloatTag;
import org.alex_melan.strata.format.nbt.NumericTags.IntTag;
import org.alex_melan.strata.format.nbt.NumericTags.LongTag;
import org.alex_melan.strata.format.nbt.NumericTags.ShortTag;
import org.alex_melan.strata.format.nbt.StringTag;
import org.alex_melan.strata.format.nbt.Tag;
import org.jspecify.annotations.Nullable;

/**
 * Codes any NBT tree. The parts that have a model of their own (block and biome sections, light, height maps) leave
 * holes in the output, which {@link DenseCodec} fills; so do the fields that are easier to predict once the blocks are
 * known. Encoder and decoder run the same code: the encoder passes the tags, the decoder passes nulls, and both write
 * the serialised NBT.
 */
final class NbtCoder {

    /** Hole tags: the kind in the upper bits, an index in the lower 16. */
    static final int HOLE_BLOCKS = 1 << 16;

    static final int HOLE_BIOMES = 2 << 16;
    static final int HOLE_BLOCK_LIGHT = 3 << 16;
    static final int HOLE_SKY_LIGHT = 4 << 16;
    static final int HOLE_HEIGHTMAP = 5 << 16;
    static final int HOLE_DEFERRED = 6 << 16;

    private static final int SET_KEY_TYPE = 10;
    private static final int SET_SAME_SHAPE = 11;
    private static final int SET_MODELLED = 12;
    private static final int SET_LIST_SIZE = 13; // and 14
    private static final int SET_SAME = 15;
    private static final int SET_NEAR = 16;
    private static final int SET_NUMBER = 17; // and 18
    private static final int SET_DELTA = 19; // and 20
    private static final int SET_BYTES = 21;
    private static final int SET_BLOB = 22;
    private static final int SET_OFFSET_FORM = 23;
    private static final int SET_OFFSET = 24; // to 26

    private static final int ROOT = 1;
    private static final int HEIGHTMAPS = child(ROOT, "Heightmaps");
    private static final int POST_PROCESSING = child(child(ROOT, "PostProcessing"), "[]");
    /** The root is at depth 1, the list of sections at 2. */
    private static final int SECTION_DEPTH = 3;
    private static final Set<String> DEFERRED = Set.of("block_ticks", "fluid_ticks", "PostProcessing");
    /** Stands for the end of a compound where a key could follow. */
    static final String END = "\0end";
    /** Places in the tree by the upper bits of their path's hash; two places may share a slot, it is only history. */
    private static final int SLOTS = 1 << 10;


    /** One field of a compound: compounds at the same place mostly have the same ones. */
    private record Field(String name, int type) {}

    /** A field that is stored as a zstd frame: its value as NBT, and the frame. */
    record Blob(byte[] payload, byte[] frame) {
        /** The highest level takes a second for every megabyte: too long for the contents of a warehouse. */
        private static final int SMALL = 256 << 10;

        static Blob of(Tag tag) throws StrataFormatException {
            byte[] payload = NbtCoder.payload(tag);
            return new Blob(payload, Zstd.compress(payload, payload.length <= SMALL ? 19 : 12));
        }
    }

    /** A field that is coded after the blocks. */
    record Deferred(String name, int type, @Nullable Tag tag) {}

    private final Contexts cm;
    private final Names names;
    private final int limit;
    private final int originX;
    private final int originZ;
    private final @Nullable ChunkParts parts;
    private final Map<String, Blob> blobFields;
    private final List<byte[]> blobs;
    private final Field[][] shapes = new Field[SLOTS][];
    private final long[] last = new long[SLOTS];
    private final long[] last2 = new long[SLOTS];
    private final byte[] seen = new byte[SLOTS];
    private int nextBlob;
    /** Whether the walk is in the root's list {@code sections}, whose elements are the sections. */
    private boolean inSections;
    private long sibling;

    /** What the walk found, by index of the list element in {@code sections}. */
    final List<SectionInfo> sections = new ArrayList<>();

    final List<String> heightmaps = new ArrayList<>();
    final List<Deferred> deferred = new ArrayList<>();
    final Map<String, Long> spent = new HashMap<>();

    static final class SectionInfo {
        int y;
        boolean blocks;
        boolean biomes;
        boolean blockLight;
        boolean skyLight;
    }

    /**
     * @param parts what the encoder found to have the standard form; null when decoding
     * @param blobFields the root's fields that the encoder wants stored as zstd frames
     * @param blobs receives those frames, or supplies them when decoding
     */
    NbtCoder(
            Contexts cm,
            Names names,
            int limit,
            int chunkX,
            int chunkZ,
            @Nullable ChunkParts parts,
            Map<String, Blob> blobFields,
            List<byte[]> blobs) {
        this.cm = cm;
        this.names = names;
        this.limit = limit;
        this.originX = chunkX << 4;
        this.originZ = chunkZ << 4;
        this.parts = parts;
        this.blobFields = blobFields;
        this.blobs = blobs;
    }

    private static int slot(int path) {
        return path >>> 22;
    }

    private static int child(int path, String name) {
        return Logistic.hash(path, name.hashCode());
    }

    void root(@Nullable CompoundTag in, NbtOut out) throws StrataFormatException {
        compound(in, out, ROOT, 1);
    }

    /** Codes a field that the walk has put off. */
    void deferred(Deferred field, NbtOut out) throws StrataFormatException {
        value(field.type, field.tag, out, child(ROOT, field.name), 2, 0);
    }

    /** Codes a value of any type, given its type. */
    void literal(int type, @Nullable Tag in, NbtOut out) throws StrataFormatException {
        value(type, in, out, child(ROOT, "literal"), 8, 0);
    }

    int type(int type, int context) {
        cm.base[0] = Logistic.hash(context, 201);
        cm.base[1] = 202;
        return cm.tree(type, 4, SET_KEY_TYPE, 2);
    }

    private void compound(@Nullable CompoundTag in, NbtOut out, int path, int depth) throws StrataFormatException {
        checkDepth(depth);
        SectionInfo section = null;
        if (inSections && depth == SECTION_DEPTH) {
            section = new SectionInfo();
            sections.add(section);
        }
        int slot = slot(path);
        Field[] previous = shapes[slot];
        if (previous != null) {
            cm.base[0] = Logistic.hash(path, 203);
            cm.base[1] = Logistic.hash(depth, 204);
            if (cm.flag(in != null && hasShape(in, previous), SET_SAME_SHAPE, 2)) {
                Iterator<Tag> tags = in == null ? null : in.entries().values().iterator();
                for (Field f : previous) {
                    field(f, tags == null ? null : tags.next(), out, path, depth, section);
                }
                out.u8(Tag.TYPE_END);
                return;
            }
        }
        List<Field> shape = new ArrayList<>();
        Iterator<Map.Entry<String, Tag>> it = in == null ? null : in.entries().entrySet().iterator();
        int before = 0;
        int before2 = 0;
        while (true) {
            Map.Entry<String, Tag> entry = it != null && it.hasNext() ? it.next() : null;
            String key = names.code(
                    entry == null ? END : entry.getKey(),
                    Logistic.hash(path, Logistic.hash(before, before2)),
                    Logistic.hash(path, before),
                    before);
            if (key.equals(END)) {
                break;
            }
            int hash = key.hashCode();
            int type = type(entry == null ? 0 : entry.getValue().typeId(), Logistic.hash(path, hash));
            if (!Tag.isPayloadType(type)) {
                throw new StrataFormatException("Damaged dense chunk: tag type " + type);
            }
            Field f = new Field(key, type);
            shape.add(f);
            field(f, entry == null ? null : entry.getValue(), out, path, depth, section);
            before2 = before;
            before = hash;
        }
        out.u8(Tag.TYPE_END);
        shapes[slot] = shape.toArray(Field[]::new);
    }

    private static boolean hasShape(CompoundTag in, Field[] shape) {
        if (in.size() != shape.length) {
            return false;
        }
        int i = 0;
        for (Map.Entry<String, Tag> entry : in.entries().entrySet()) {
            Field f = shape[i++];
            if (f.type != entry.getValue().typeId() || !f.name.equals(entry.getKey())) {
                return false;
            }
        }
        return true;
    }

    private void field(
            Field f, @Nullable Tag in, NbtOut out, int path, int depth, @Nullable SectionInfo section)
            throws StrataFormatException {
        out.u8(f.type);
        out.string(f.name);
        int next = child(path, f.name);
        if (depth == 1) {
            long start = cm.decisions;
            cm.base[0] = Logistic.hash(next, 205);
            Blob blob = blobFields.get(f.name);
            if (cm.flag(blob != null, SET_BLOB, 1)) {
                blob(blob, out);
            } else if (DEFERRED.contains(f.name)) {
                out.hole(HOLE_DEFERRED | deferred.size());
                deferred.add(new Deferred(f.name, f.type, in));
            } else {
                inSections = f.type == Tag.TYPE_LIST && f.name.equals("sections");
                value(f.type, in, out, next, depth + 1, origin(f.name));
                inSections = false;
            }
            spent.merge(f.name, cm.decisions - start, Long::sum);
            return;
        }
        if (section != null && sectionField(f, in, out, next, section)) {
            return;
        }
        if (path == HEIGHTMAPS
                && f.type == Tag.TYPE_LONG_ARRAY
                && modelled(parts != null && parts.isHeightmap(in), next)) {
            out.hole(HOLE_HEIGHTMAP | heightmaps.size());
            heightmaps.add(f.name);
            return;
        }
        value(f.type, in, out, next, depth + 1, origin(f.name));
    }

    private boolean modelled(boolean value, int path) {
        cm.base[0] = Logistic.hash(path, 206);
        return cm.flag(value, SET_MODELLED, 1);
    }

    private boolean sectionField(Field f, @Nullable Tag in, NbtOut out, int path, SectionInfo section)
            throws StrataFormatException {
        int index = sections.size() - 1;
        switch (f.name) {
            case "Y" -> {
                if (f.type == Tag.TYPE_BYTE) {
                    section.y = (byte) number(in == null ? 0 : ((ByteTag) in).value(), path, 0);
                    out.u8(section.y);
                    return true;
                }
            }
            case "block_states" -> {
                if (f.type == Tag.TYPE_COMPOUND && modelled(parts != null && parts.hasBlocks(index), path)) {
                    section.blocks = true;
                    out.hole(HOLE_BLOCKS | index);
                    return true;
                }
            }
            case "biomes" -> {
                if (f.type == Tag.TYPE_COMPOUND && modelled(parts != null && parts.hasBiomes(index), path)) {
                    section.biomes = true;
                    out.hole(HOLE_BIOMES | index);
                    return true;
                }
            }
            case "BlockLight" -> {
                if (f.type == Tag.TYPE_BYTE_ARRAY && modelled(parts != null && parts.hasLight(index, false), path)) {
                    section.blockLight = true;
                    out.hole(HOLE_BLOCK_LIGHT | index);
                    return true;
                }
            }
            case "SkyLight" -> {
                if (f.type == Tag.TYPE_BYTE_ARRAY && modelled(parts != null && parts.hasLight(index, true), path)) {
                    section.skyLight = true;
                    out.hole(HOLE_SKY_LIGHT | index);
                    return true;
                }
            }
            default -> {}
        }
        return false;
    }

    private void value(int type, @Nullable Tag in, NbtOut out, int path, int depth, int origin)
            throws StrataFormatException {
        switch (type) {
            case Tag.TYPE_BYTE -> out.number(number(in == null ? 0 : ((ByteTag) in).value(), path, 0), 1);
            case Tag.TYPE_SHORT -> out.number(number(in == null ? 0 : ((ShortTag) in).value(), path, 0), 2);
            case Tag.TYPE_INT -> out.number(number(in == null ? 0 : ((IntTag) in).value(), path, origin), 4);
            case Tag.TYPE_LONG -> out.number(number(in == null ? 0 : ((LongTag) in).value(), path, 0), 8);
            case Tag.TYPE_FLOAT -> out.number(number(in == null ? 0 : ((FloatTag) in).rawBits(), path, 0), 4);
            case Tag.TYPE_DOUBLE -> out.number(number(in == null ? 0 : ((DoubleTag) in).rawBits(), path, 0), 8);
            case Tag.TYPE_STRING -> {
                int slot = slot(path);
                int previous = (int) last[slot];
                String s = names.code(
                        in == null ? "" : ((StringTag) in).value(),
                        Logistic.hash(path, previous),
                        path,
                        Logistic.hash((int) sibling, 207));
                last[slot] = s.hashCode();
                out.string(s);
            }
            case Tag.TYPE_LIST -> list((ListTag) in, out, path, depth);
            case Tag.TYPE_COMPOUND -> compound((CompoundTag) in, out, path, depth);
            case Tag.TYPE_BYTE_ARRAY -> byteArray((ByteArrayTag) in, out, path);
            case Tag.TYPE_INT_ARRAY -> {
                int[] v = in == null ? null : ((IntArrayTag) in).value();
                int n = size(v == null ? 0 : v.length, path, 4);
                out.number(n, 4);
                for (int i = 0; i < n; i++) {
                    out.number(number(v == null ? 0 : v[i], path, 0), 4);
                }
            }
            case Tag.TYPE_LONG_ARRAY -> {
                long[] v = in == null ? null : ((LongArrayTag) in).value();
                int n = size(v == null ? 0 : v.length, path, 8);
                out.number(n, 4);
                for (int i = 0; i < n; i++) {
                    out.number(number(v == null ? 0 : v[i], path, 0), 8);
                }
            }
            default -> throw new StrataFormatException("Damaged dense chunk: tag type " + type);
        }
    }

    /** Coordinates are coded relative to the chunk. */
    private int origin(String name) {
        return switch (name) {
            case "x" -> originX;
            case "z" -> originZ;
            case "xPos" -> originX >> 4;
            case "zPos" -> originZ >> 4;
            default -> 0;
        };
    }

    private int size(int size, int path, int elementBytes) throws StrataFormatException {
        int slot = slot(path);
        cm.base[0] = Logistic.hash(path, 208);
        cm.base[1] = Logistic.hash(path, (int) sibling);
        cm.base[2] = Logistic.hash(slot, seen[slot]);
        long n = cm.number(size, SET_LIST_SIZE, 3);
        if (n < 0 || n * elementBytes > limit) {
            throw new StrataFormatException("Damaged dense chunk: " + n + " elements");
        }
        return (int) n;
    }

    private void list(@Nullable ListTag in, NbtOut out, int path, int depth) throws StrataFormatException {
        checkDepth(depth);
        int type = type(in == null ? 0 : in.elementType(), path);
        if (type != Tag.TYPE_END && !Tag.isPayloadType(type)) {
            throw new StrataFormatException("Damaged dense chunk: list of tag type " + type);
        }
        out.u8(type);
        int n = size(in == null ? 0 : in.size(), path, 1);
        out.number(n, 4);
        if (type == Tag.TYPE_END && n > 0) {
            throw new StrataFormatException("Damaged dense chunk: a list of nothing with " + n + " elements");
        }
        int next = child(path, "[]");
        if (path == POST_PROCESSING && type == Tag.TYPE_SHORT) {
            offsets(in, out, n);
            return;
        }
        for (int i = 0; i < n; i++) {
            value(type, in == null ? null : in.get(i), out, next, depth + 1, 0);
        }
    }

    /** Positions within a section, packed as x, y, z from the low nibble up; neighbours in the list are near. */
    private void offsets(@Nullable ListTag in, NbtOut out, int n) throws StrataFormatException {
        int previous = 0;
        int previous2 = 0;
        for (int i = 0; i < n; i++) {
            int v = in == null ? 0 : ((ShortTag) in.get(i)).value();
            cm.base[0] = 209;
            if (!cm.flag((v & 0xF000) == 0, SET_OFFSET_FORM, 1)) {
                out.number(number(v, POST_PROCESSING, 0), 2);
                continue;
            }
            int step = (previous >> 8) - (previous2 >> 8) & 15 | ((previous & 15) - (previous2 & 15) & 15) << 4
                    | ((previous >> 4 & 15) - (previous2 >> 4 & 15) & 15) << 8;
            int z = offsetPart(v >> 8 & 15, previous >> 8 & 15, 1, step, i == 0 ? 1 : 0, previous & 15);
            int dz = z - (previous >> 8 & 15) & 15;
            int x = offsetPart(v & 15, previous & 15, 2, step, dz, previous2 & 15);
            int dx = x - (previous & 15) & 15;
            int y = offsetPart(v >> 4 & 15, previous >> 4 & 15, 3, step, dz << 4 | dx, previous2 >> 4 & 15);
            v = z << 8 | y << 4 | x;
            out.number(v, 2);
            previous2 = previous;
            previous = v;
        }
    }

    /** Codes one nibble as its difference to the previous one. */
    private int offsetPart(int value, int previous, int part, int step, int before, int other) {
        cm.base[0] = Logistic.hash(part, before << 8);
        cm.base[1] = Logistic.hash(part + 10, before << 16 | step);
        cm.base[2] = Logistic.hash(part + 20, before << 8 | previous);
        cm.base[3] = Logistic.hash(part + 30, before << 12 | previous << 4 | other);
        return cm.tree(value - previous & 15, 4, SET_OFFSET + part - 1, 4) + previous & 15;
    }

    private void byteArray(@Nullable ByteArrayTag in, NbtOut out, int path) throws StrataFormatException {
        byte[] v = in == null ? null : in.value();
        int n = size(v == null ? 0 : v.length, path, 1);
        out.number(n, 4);
        int before = 0;
        for (int i = 0; i < n; i++) {
            cm.base[0] = Logistic.hash(path, 210);
            cm.base[1] = Logistic.hash(path, before & 0xFF | 0x100);
            cm.base[2] = Logistic.hash(path, before & 0xFFFF | 0x20000);
            int b = cm.tree(v == null ? 0 : v[i] & 0xFF, 8, SET_BYTES, 3);
            out.u8(b);
            before = before << 8 | b;
        }
    }

    /** Codes a number as "the same as the last one at this place", as the difference to it, or as it is. */
    private long number(long value, int path, int origin) {
        value -= origin;
        int slot = slot(path);
        long before = last[slot];
        long before2 = last2[slot];
        int history = seen[slot];
        int near = Logistic.hash((int) before, (int) (before >>> 32));
        int trend = (int) Math.max(-64, Math.min(64, before - before2));
        long result;
        cm.base[0] = Logistic.hash(path, 211 + history);
        cm.base[1] = Logistic.hash(path, Logistic.hash(trend, 212));
        cm.base[2] = Logistic.hash(path, Logistic.hash((int) sibling, 213));
        cm.base[3] = Logistic.hash(path, near);
        if (history != 0 && cm.flag(value == before, SET_SAME, 4)) {
            result = before;
        } else {
            boolean delta = false;
            if (history != 0) {
                long d = Math.abs(value - before);
                delta = cm.flag((value & -16) != 0 && d < Math.abs(value) && d >= 0, SET_NEAR, 4);
            }
            if (delta) {
                result = before + cm.signed(value - before, SET_DELTA, 4);
            } else {
                result = cm.signed(value, SET_NUMBER, 4);
            }
        }
        last2[slot] = history == 0 ? result : before;
        last[slot] = result;
        seen[slot] = (byte) Math.min(2, history + 1);
        sibling = result;
        return result + origin;
    }

    private void blob(@Nullable Blob blob, NbtOut out) throws StrataFormatException {
        if (blob != null) {
            blobs.add(blob.frame);
            out.bytes(blob.payload, 0, blob.payload.length);
            return;
        }
        if (nextBlob >= blobs.size()) {
            throw new StrataFormatException("Damaged dense chunk: a zstd frame is missing");
        }
        byte[] frame = blobs.get(nextBlob++);
        long length = Zstd.getFrameContentSize(frame, 0, frame.length);
        if (length < 0 || length > limit) {
            throw new StrataFormatException("Damaged dense chunk: zstd frame of " + length + " bytes");
        }
        try {
            byte[] payload = Zstd.decompress(frame, (int) length);
            out.bytes(payload, 0, payload.length);
        } catch (ZstdException e) {
            throw new StrataFormatException("Damaged dense chunk: " + e.getMessage(), e);
        }
    }

    /** The serialised value of a tag, without a type or name. */
    static byte[] payload(Tag tag) throws StrataFormatException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try {
            NbtIo.writeNamedRoot(new DataOutputStream(bytes), "", new CompoundTag().put("", tag));
        } catch (StrataFormatException e) {
            throw e;
        } catch (IOException e) {
            throw new StrataFormatException("Cannot serialise a tag", e);
        }
        // compound type, empty name; tag type, empty name; the value; end
        return Arrays.copyOfRange(bytes.toByteArray(), 6, bytes.size() - 1);
    }

    private static void checkDepth(int depth) throws StrataFormatException {
        if (depth > NbtIo.MAX_DEPTH) {
            throw new StrataFormatException("Damaged dense chunk: nested deeper than " + NbtIo.MAX_DEPTH + " levels");
        }
    }
}
