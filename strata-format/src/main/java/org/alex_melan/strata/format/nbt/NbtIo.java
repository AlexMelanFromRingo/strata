package org.alex_melan.strata.format.nbt;

import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;
import static java.nio.file.StandardOpenOption.CREATE_NEW;
import static java.nio.file.StandardOpenOption.READ;
import static java.nio.file.StandardOpenOption.WRITE;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInput;
import java.io.DataInputStream;
import java.io.DataOutput;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.UTFDataFormatException;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Arrays;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import java.util.zip.ZipException;
import org.alex_melan.strata.format.FolderSync;
import org.alex_melan.strata.format.StrataFormatException;
import org.alex_melan.strata.format.nbt.ArrayTags.ByteArrayTag;
import org.alex_melan.strata.format.nbt.ArrayTags.IntArrayTag;
import org.alex_melan.strata.format.nbt.ArrayTags.LongArrayTag;
import org.alex_melan.strata.format.nbt.NumericTags.ByteTag;
import org.alex_melan.strata.format.nbt.NumericTags.DoubleTag;
import org.alex_melan.strata.format.nbt.NumericTags.FloatTag;
import org.alex_melan.strata.format.nbt.NumericTags.IntTag;
import org.alex_melan.strata.format.nbt.NumericTags.LongTag;
import org.alex_melan.strata.format.nbt.NumericTags.ShortTag;
import org.jspecify.annotations.Nullable;

/**
 * Reads and writes uncompressed big-endian NBT: a named root compound, exactly what Minecraft stores in chunks and (gzip
 * compressed) in {@code level.dat}.
 *
 * <p>Reading is hardened against damaged or hostile input and only ever fails with {@link StrataFormatException} (or a
 * plain {@link IOException} from the underlying stream): nesting is limited to {@link #MAX_DEPTH} levels, lengths must
 * not be negative, tag types must be known, truncated input is an error, and a size budget bounds the memory a document
 * can make the reader allocate. Arrays are read in growing blocks, so a length field is never trusted for an allocation.
 *
 * <p>Writing is deterministic (compound entries in insertion order) and reproduces what Minecraft writes: a document that
 * was read and written back without changes is byte-for-byte identical, including NaN payloads of floats and doubles and
 * the element type of empty lists. Strings use Java's modified UTF-8 ({@link DataOutput#writeUTF}).
 */
public final class NbtIo {

    /** The deepest nesting accepted when reading and writing; the root compound is level 1 (as {@code NbtAccounter}). */
    public static final int MAX_DEPTH = 512;

    /** The default size budget of a read, in estimated heap bytes (see {@link #readNamedRoot(DataInput, long)}). */
    public static final long DEFAULT_MAX_BYTES = 2L * 1024 * 1024 * 1024;

    /** Longest string, key or name on the wire: its modified UTF-8 form must fit a 16-bit length. */
    private static final int MAX_UTF_BYTES = 0xFFFF;

    private static final String TMP_SUFFIX = ".strata.tmp";
    private static final int IO_BUFFER = 64 * 1024;

    /** Array elements converted per bulk read or write; also the first allocation for an announced array length. */
    private static final int BLOCK = 8192;

    // Rough heap cost of each in-memory object, charged against the budget (deliberately a little pessimistic).
    private static final long SCALAR_COST = 24;
    private static final long STRING_COST = 56;
    private static final long ARRAY_COST = 40;
    private static final long COMPOUND_COST = 80;
    private static final long ENTRY_COST = 96;
    private static final long LIST_COST = 64;
    private static final long LIST_SLOT_COST = 8;

    private NbtIo() {}

    // ---- reading -------------------------------------------------------------------------------------------------

    /**
     * Reads a named root compound with the {@linkplain #DEFAULT_MAX_BYTES default size budget}. The root name is read
     * and discarded (Minecraft always uses the empty name). Consumes exactly the bytes of the document and leaves
     * anything after it unread.
     *
     * @throws StrataFormatException if the data is truncated, malformed, nested too deeply or too big
     * @throws IOException on an I/O failure of {@code in}
     */
    public static CompoundTag readNamedRoot(DataInput in) throws IOException {
        return readNamedRoot(in, DEFAULT_MAX_BYTES);
    }

    /**
     * Like {@link #readNamedRoot(DataInput)} with an explicit size budget: the document is rejected as soon as the
     * estimated heap size of the tree built so far (an object-overhead model, not an exact measure) exceeds
     * {@code maxBytes}.
     *
     * @throws IllegalArgumentException if {@code maxBytes} is negative
     */
    public static CompoundTag readNamedRoot(DataInput in, long maxBytes) throws IOException {
        Objects.requireNonNull(in, "in");
        if (maxBytes < 0) {
            throw new IllegalArgumentException("maxBytes must not be negative: " + maxBytes);
        }
        try {
            int type = in.readUnsignedByte();
            if (type != Tag.TYPE_COMPOUND) {
                throw new StrataFormatException("NBT root must be a compound, found " + Tag.typeName(type));
            }
            in.readUTF(); // the root name carries no information
            return new Reader(in, maxBytes).readCompound(1);
        } catch (EOFException e) {
            throw new StrataFormatException("NBT data is truncated", e);
        } catch (UTFDataFormatException e) {
            throw new StrataFormatException("NBT contains a malformed modified UTF-8 string", e);
        }
    }

    /**
     * Reads a gzip-compressed NBT file with the {@linkplain #DEFAULT_MAX_BYTES default size budget}, see
     * {@link #readGzip(Path, long)}.
     *
     * @throws StrataFormatException if the file is not valid gzip, is damaged, or does not hold exactly one document
     * @throws IOException on an I/O failure, e.g. {@link java.nio.file.NoSuchFileException} if there is no such file
     */
    public static CompoundTag readGzip(Path file) throws IOException {
        return readGzip(file, DEFAULT_MAX_BYTES);
    }

    /**
     * Reads a gzip-compressed NBT file such as {@code level.dat}. The file must start with a gzip stream that holds one
     * root compound and nothing after it: data after the root is unknown to this class and would be dropped silently by
     * a later rewrite, so it is an error. Bytes after the gzip stream itself (its checksum is verified) are ignored, as
     * Minecraft ignores them.
     *
     * @param maxBytes the size budget, as in {@link #readNamedRoot(DataInput, long)}: a few bytes of gzip can stand for
     *     gigabytes
     * @throws StrataFormatException if the file is not valid gzip, is damaged, exceeds the budget, or does not hold
     *     exactly one document
     * @throws IOException on an I/O failure, e.g. {@link java.nio.file.NoSuchFileException} if there is no such file
     */
    public static CompoundTag readGzip(Path file, long maxBytes) throws IOException {
        try (InputStream raw = Files.newInputStream(file, READ)) {
            DataInputStream in =
                    new DataInputStream(new BufferedInputStream(new GZIPInputStream(raw, IO_BUFFER), IO_BUFFER));
            CompoundTag root = readNamedRoot(in, maxBytes);
            if (in.read() != -1) { // also makes the gzip trailer (length and CRC) be verified
                throw new StrataFormatException("unexpected trailing data after the NBT root");
            }
            return root;
        } catch (StrataFormatException e) {
            throw new StrataFormatException(file + " cannot be read: " + e.getMessage(), e);
        } catch (EOFException | ZipException e) {
            throw new StrataFormatException(file + " is not a valid gzip file: " + e.getMessage(), e);
        }
    }

    /** One read: the input, the remaining size budget and a scratch buffer for bulk array reads. */
    private static final class Reader {
        private final DataInput in;
        private final long maxBytes;
        private long remaining;
        private byte[] scratch;

        Reader(DataInput in, long maxBytes) {
            this.in = in;
            this.maxBytes = maxBytes;
            this.remaining = maxBytes;
        }

        private void charge(long bytes) throws StrataFormatException {
            remaining -= bytes;
            if (remaining < 0) {
                throw new StrataFormatException("NBT exceeds the size budget of " + maxBytes + " bytes");
            }
        }

        private static void checkDepth(int depth) throws StrataFormatException {
            if (depth > MAX_DEPTH) {
                throw new StrataFormatException("NBT is nested deeper than " + MAX_DEPTH + " levels (max depth)");
            }
        }

        private int readLength(String what) throws IOException {
            int length = in.readInt();
            if (length < 0) {
                throw new StrataFormatException("NBT " + what + " has a negative length: " + length);
            }
            return length;
        }

        CompoundTag readCompound(int depth) throws IOException {
            checkDepth(depth);
            charge(COMPOUND_COST);
            CompoundTag compound = new CompoundTag();
            while (true) {
                int type = in.readUnsignedByte();
                if (type == Tag.TYPE_END) {
                    return compound;
                }
                if (!Tag.isPayloadType(type)) {
                    throw new StrataFormatException("Unknown NBT tag type " + type);
                }
                String key = in.readUTF();
                charge(ENTRY_COST + key.length());
                compound.put(key, readPayload(type, depth + 1)); // a repeated key replaces: the last one wins
            }
        }

        /** Reads the payload of {@code type} (1 to 12); {@code depth} is the level a container payload would have. */
        private Tag readPayload(int type, int depth) throws IOException {
            switch (type) {
                case Tag.TYPE_BYTE -> {
                    charge(SCALAR_COST);
                    return new ByteTag(in.readByte());
                }
                case Tag.TYPE_SHORT -> {
                    charge(SCALAR_COST);
                    return new ShortTag(in.readShort());
                }
                case Tag.TYPE_INT -> {
                    charge(SCALAR_COST);
                    return new IntTag(in.readInt());
                }
                case Tag.TYPE_LONG -> {
                    charge(SCALAR_COST);
                    return new LongTag(in.readLong());
                }
                case Tag.TYPE_FLOAT -> {
                    charge(SCALAR_COST);
                    return new FloatTag(Float.intBitsToFloat(in.readInt()));
                }
                case Tag.TYPE_DOUBLE -> {
                    charge(SCALAR_COST);
                    return new DoubleTag(Double.longBitsToDouble(in.readLong()));
                }
                case Tag.TYPE_BYTE_ARRAY -> {
                    return new ByteArrayTag(readByteArray());
                }
                case Tag.TYPE_STRING -> {
                    String value = in.readUTF();
                    charge(STRING_COST + value.length());
                    return new StringTag(value);
                }
                case Tag.TYPE_LIST -> {
                    return readList(depth);
                }
                case Tag.TYPE_COMPOUND -> {
                    return readCompound(depth);
                }
                case Tag.TYPE_INT_ARRAY -> {
                    return new IntArrayTag(readIntArray());
                }
                case Tag.TYPE_LONG_ARRAY -> {
                    return new LongArrayTag(readLongArray());
                }
                default -> throw new StrataFormatException("Unknown NBT tag type " + type);
            }
        }

        private ListTag readList(int depth) throws IOException {
            checkDepth(depth);
            int elementType = in.readUnsignedByte();
            int length = readLength("list");
            if (elementType == Tag.TYPE_END) {
                if (length > 0) {
                    throw new StrataFormatException("NBT list of " + length + " End tags");
                }
            } else if (!Tag.isPayloadType(elementType)) {
                throw new StrataFormatException("Unknown NBT list element type " + elementType);
            }
            charge(LIST_COST + LIST_SLOT_COST * length);
            ListTag list = new ListTag(elementType);
            for (int i = 0; i < length; i++) {
                list.add(readPayload(elementType, depth + 1));
            }
            return list;
        }

        private byte[] readByteArray() throws IOException {
            int length = readLength("byte array");
            charge(ARRAY_COST + length);
            byte[] array = new byte[Math.min(length, BLOCK)];
            int filled = 0;
            while (filled < length) {
                if (filled == array.length) {
                    array = Arrays.copyOf(array, (int) Math.min(length, 2L * array.length));
                }
                int count = array.length - filled; // only what the grown array can hold, and the input must have it
                in.readFully(array, filled, count);
                filled += count;
            }
            return array;
        }

        private int[] readIntArray() throws IOException {
            int length = readLength("int array");
            charge(ARRAY_COST + 4L * length);
            int[] array = new int[Math.min(length, BLOCK)];
            int filled = 0;
            while (filled < length) {
                if (filled == array.length) {
                    array = Arrays.copyOf(array, (int) Math.min(length, 2L * array.length));
                }
                int count = Math.min(array.length - filled, BLOCK);
                in.readFully(scratch(count * 4), 0, count * 4);
                ByteBuffer.wrap(scratch, 0, count * 4).asIntBuffer().get(array, filled, count);
                filled += count;
            }
            return array;
        }

        private long[] readLongArray() throws IOException {
            int length = readLength("long array");
            charge(ARRAY_COST + 8L * length);
            long[] array = new long[Math.min(length, BLOCK)];
            int filled = 0;
            while (filled < length) {
                if (filled == array.length) {
                    array = Arrays.copyOf(array, (int) Math.min(length, 2L * array.length));
                }
                int count = Math.min(array.length - filled, BLOCK);
                in.readFully(scratch(count * 8), 0, count * 8);
                ByteBuffer.wrap(scratch, 0, count * 8).asLongBuffer().get(array, filled, count);
                filled += count;
            }
            return array;
        }

        private byte[] scratch(int size) {
            if (scratch == null || scratch.length < size) {
                scratch = new byte[Math.max(size, 1024)];
            }
            return scratch;
        }
    }

    // ---- writing -------------------------------------------------------------------------------------------------

    /**
     * Writes {@code root} as a named root compound. Throws before writing the offending part, but earlier parts of the
     * document may already have been written, so callers write to a buffer or a temporary file.
     *
     * @throws StrataFormatException if a string, key or the name is longer than 65535 bytes in modified UTF-8, or the
     *     tree is nested deeper than {@link #MAX_DEPTH}
     * @throws IOException on an I/O failure of {@code out}
     */
    public static void writeNamedRoot(DataOutput out, String name, CompoundTag root) throws IOException {
        Objects.requireNonNull(out, "out");
        Objects.requireNonNull(root, "root");
        out.writeByte(Tag.TYPE_COMPOUND);
        writeString(out, name);
        writeCompound(out, root, 1);
    }

    private static void writeString(DataOutput out, String value) throws IOException {
        long bytes = modifiedUtf8Length(value);
        if (bytes > MAX_UTF_BYTES) {
            throw new StrataFormatException("NBT string of " + bytes + " bytes in modified UTF-8 exceeds the limit of "
                    + MAX_UTF_BYTES + " bytes");
        }
        out.writeUTF(value);
    }

    /** The length {@link DataOutput#writeUTF} would produce: NUL and 0x80-0x7FF take 2 bytes, the rest of the BMP 3. */
    private static long modifiedUtf8Length(String value) {
        long length = 0;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            length += (c >= 0x0001 && c <= 0x007F) ? 1 : (c <= 0x07FF ? 2 : 3);
        }
        return length;
    }

    private static void writeCompound(DataOutput out, CompoundTag compound, int depth) throws IOException {
        checkWriteDepth(depth);
        for (Map.Entry<String, Tag> entry : compound.entries().entrySet()) {
            Tag tag = entry.getValue();
            out.writeByte(tag.typeId());
            writeString(out, entry.getKey());
            writePayload(out, tag, depth + 1);
        }
        out.writeByte(Tag.TYPE_END);
    }

    private static void writePayload(DataOutput out, Tag tag, int depth) throws IOException {
        switch (tag) {
            case ByteTag t -> out.writeByte(t.value());
            case ShortTag t -> out.writeShort(t.value());
            case IntTag t -> out.writeInt(t.value());
            case LongTag t -> out.writeLong(t.value());
            case FloatTag t -> out.writeInt(t.rawBits()); // not writeFloat: that would canonicalise NaNs
            case DoubleTag t -> out.writeLong(t.rawBits());
            case StringTag t -> writeString(out, t.value());
            case ByteArrayTag t -> {
                out.writeInt(t.length());
                out.write(t.raw());
            }
            case IntArrayTag t -> writeIntArray(out, t.raw());
            case LongArrayTag t -> writeLongArray(out, t.raw());
            case ListTag t -> writeList(out, t, depth);
            case CompoundTag t -> writeCompound(out, t, depth);
        }
    }

    private static void writeList(DataOutput out, ListTag list, int depth) throws IOException {
        checkWriteDepth(depth);
        out.writeByte(list.elementType());
        out.writeInt(list.size());
        for (Tag element : list.elements()) {
            writePayload(out, element, depth + 1);
        }
    }

    private static void writeIntArray(DataOutput out, int[] array) throws IOException {
        out.writeInt(array.length);
        byte[] block = new byte[Math.min(array.length, BLOCK) * 4];
        for (int offset = 0; offset < array.length; offset += BLOCK) {
            int count = Math.min(BLOCK, array.length - offset);
            ByteBuffer.wrap(block, 0, count * 4).asIntBuffer().put(array, offset, count);
            out.write(block, 0, count * 4);
        }
    }

    private static void writeLongArray(DataOutput out, long[] array) throws IOException {
        out.writeInt(array.length);
        byte[] block = new byte[Math.min(array.length, BLOCK) * 8];
        for (int offset = 0; offset < array.length; offset += BLOCK) {
            int count = Math.min(BLOCK, array.length - offset);
            ByteBuffer.wrap(block, 0, count * 8).asLongBuffer().put(array, offset, count);
            out.write(block, 0, count * 8);
        }
    }

    private static void checkWriteDepth(int depth) throws StrataFormatException {
        if (depth > MAX_DEPTH) {
            throw new StrataFormatException("NBT tree is nested deeper than " + MAX_DEPTH + " levels (max depth)");
        }
    }

    /**
     * Writes {@code root} (with the empty root name, as Minecraft does) gzip-compressed to {@code file}: into a new
     * temporary file of this call's own ({@code <file>.<random>.strata.tmp}, created exclusively), forced to disk, then
     * moved over {@code file} with {@code ATOMIC_MOVE} and {@code REPLACE_EXISTING}. A reader sees the old file or the
     * new one, never a mix; on any failure up to the move the temporary file is deleted and {@code file} is left as it
     * was. If forcing the folder fails afterwards, {@code file} is the new one but a power loss may bring the old one
     * back; that is thrown, too. Writers that share no lock (the plugin's classes loaded twice after {@code /reload})
     * never write into each other's temporary file: the last move wins, whole. A crash may leave a {@code *.strata.tmp}
     * behind; it is never read.
     *
     * <p>When {@code file} exists on a POSIX file system, the new file gets its permissions (Paper creates
     * {@code level.dat} as {@code rw-------}), and its owner and group where the process may set them. A process
     * that is not allowed to change the owner (any user but root, when the file belongs to someone else) leaves the
     * new file owned by itself: that is the one difference to the file it replaces.
     *
     * @throws StrataFormatException if {@code root} cannot be written, see {@link #writeNamedRoot}
     * @throws IOException on an I/O failure
     */
    public static void writeGzipAtomic(Path file, CompoundTag root) throws IOException {
        Objects.requireNonNull(root, "root");
        Path tmp = file.resolveSibling(file.getFileName() + "."
                + Long.toUnsignedString(java.util.concurrent.ThreadLocalRandom.current().nextLong(), 36) + TMP_SUFFIX);
        PosixFileAttributes replaced = posixAttributes(file);
        try {
            Set<OpenOption> options = Set.of(CREATE_NEW, WRITE);
            FileAttribute<?>[] attributes = replaced == null ? new FileAttribute<?>[0]
                    : new FileAttribute<?>[] {PosixFilePermissions.asFileAttribute(replaced.permissions())};
            try (FileChannel channel = FileChannel.open(tmp, options, attributes);
                    GZIPOutputStream gzip = new GZIPOutputStream(Channels.newOutputStream(channel), IO_BUFFER)) {
                DataOutputStream out = new DataOutputStream(new BufferedOutputStream(gzip, IO_BUFFER));
                writeNamedRoot(out, "", root);
                out.flush();
                gzip.finish();
                channel.force(true);
            }
            if (replaced != null) {
                copyOwnership(replaced, tmp);
            }
            Files.move(tmp, file, ATOMIC_MOVE, REPLACE_EXISTING);
        } catch (Throwable t) {
            try {
                Files.deleteIfExists(tmp);
            } catch (IOException suppressed) {
                t.addSuppressed(suppressed);
            }
            throw t;
        }
        FolderSync.forceEntryOf(file);
    }

    /** The POSIX attributes of {@code file}; null if it does not exist or the file system is not POSIX. */
    private static @Nullable PosixFileAttributes posixAttributes(Path file) throws IOException {
        try {
            return Files.readAttributes(file, PosixFileAttributes.class);
        } catch (NoSuchFileException | UnsupportedOperationException e) {
            return null;
        }
    }

    /**
     * Gives {@code tmp} the permissions of the file it replaces (exactly: the umask may have narrowed them at
     * creation, and a stale {@code tmp} keeps its own), then its owner and group if they differ, as far as the process
     * may change them.
     */
    private static void copyOwnership(PosixFileAttributes replaced, Path tmp) throws IOException {
        Files.setPosixFilePermissions(tmp, replaced.permissions());
        PosixFileAttributeView view = Files.getFileAttributeView(tmp, PosixFileAttributeView.class);
        PosixFileAttributes created = view.readAttributes();
        try {
            if (!created.owner().equals(replaced.owner())) {
                view.setOwner(replaced.owner());
            }
            if (!created.group().equals(replaced.group())) {
                view.setGroup(replaced.group());
            }
        } catch (IOException e) {
            // Not permitted (only root may give a file away): the new file stays the process's own.
        }
    }
}
