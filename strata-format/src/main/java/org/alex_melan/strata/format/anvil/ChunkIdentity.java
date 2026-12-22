package org.alex_melan.strata.format.anvil;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import org.alex_melan.strata.format.StorageType;
import org.alex_melan.strata.format.StrataFormatException;
import org.jspecify.annotations.Nullable;

/**
 * The position that a chunk names in its own data, and when it was last saved: what is left to go by when the header of
 * a region file is damaged (ruling R24). Chunk data has {@code xPos}, {@code zPos} and {@code LastUpdate} at the root,
 * and before data version 2842 inside {@code Level}; entity data has {@code Position} and no time; POI data
 * has neither.
 *
 * <p>The data is scanned without building an NBT tree: this runs for every chunk that is read from an {@code .mca}.
 *
 * @param lastUpdate the game time of the last save; 0 if the data does not say
 */
public record ChunkIdentity(int x, int z, long lastUpdate) {

    /** Chunk data of a lower data version keeps its fields inside a {@code Level} compound (as Paper reads it). */
    private static final int LEVEL_TAG_REMOVAL_VERSION = 2842;

    /**
     * @return null if the data names no position where data of its kind has it
     * @throws StrataFormatException if {@code nbt} does not start with a complete root compound
     */
    public static @Nullable ChunkIdentity of(StorageType type, byte[] nbt) throws StrataFormatException {
        Scan root = new Scan();
        new Scanner(nbt).root(root);
        return switch (type) {
            case CHUNK -> root.dataVersion < LEVEL_TAG_REMOVAL_VERSION
                    ? root.level == null ? null : root.level.chunk()
                    : root.chunk();
            case ENTITIES -> {
                int[] position = root.position;
                yield position == null ? null : new ChunkIdentity(position[0], position[1], 0);
            }
            case POI -> null;
        };
    }

    /** The entries of one compound that matter here; as in Minecraft, the last one with a name counts. */
    private static final class Scan {
        private int dataVersion = -1;
        private @Nullable Integer x;
        private @Nullable Integer z;
        private long lastUpdate;
        private int @Nullable [] position;
        private @Nullable Scan level;

        private @Nullable ChunkIdentity chunk() {
            Integer chunkX = x;
            Integer chunkZ = z;
            return chunkX == null || chunkZ == null ? null : new ChunkIdentity(chunkX, chunkZ, lastUpdate);
        }
    }

    private static final class Scanner {

        private static final int MAX_DEPTH = 512;
        private static final int BYTE = 1;
        private static final int SHORT = 2;
        private static final int INT = 3;
        private static final int LONG = 4;
        private static final int FLOAT = 5;
        private static final int DOUBLE = 6;
        private static final int BYTE_ARRAY = 7;
        private static final int STRING = 8;
        private static final int LIST = 9;
        private static final int COMPOUND = 10;
        private static final int INT_ARRAY = 11;
        private static final int LONG_ARRAY = 12;

        private static final byte[] DATA_VERSION = ascii("DataVersion");
        private static final byte[] X_POS = ascii("xPos");
        private static final byte[] Z_POS = ascii("zPos");
        private static final byte[] LAST_UPDATE = ascii("LastUpdate");
        private static final byte[] POSITION = ascii("Position");
        private static final byte[] LEVEL = ascii("Level");

        private final ByteBuffer nbt;

        Scanner(byte[] nbt) {
            this.nbt = ByteBuffer.wrap(nbt);
        }

        private static byte[] ascii(String name) {
            return name.getBytes(StandardCharsets.US_ASCII);
        }

        void root(Scan result) throws StrataFormatException {
            require(1);
            if (nbt.get() != COMPOUND) {
                throw new StrataFormatException("its data is not NBT (no root compound)");
            }
            skipString();
            compound(result, 1);
        }

        /** Reads a compound up to its end; {@code result} null: nothing in it matters. */
        private void compound(@Nullable Scan result, int depth) throws StrataFormatException {
            if (depth > MAX_DEPTH) {
                throw new StrataFormatException("its data is nested deeper than " + MAX_DEPTH + " levels");
            }
            while (true) {
                require(1);
                int type = nbt.get();
                if (type == 0) {
                    return;
                }
                require(2);
                int nameLength = nbt.getShort() & 0xFFFF;
                require(nameLength);
                int name = nbt.position();
                nbt.position(name + nameLength);
                if (result == null || !take(result, type, name, nameLength, depth)) {
                    skip(type, depth);
                }
            }
        }

        /** Reads the payload if it is an entry that matters; false: nothing was read. */
        private boolean take(Scan result, int type, int name, int length, int depth) throws StrataFormatException {
            if (type == INT && is(DATA_VERSION, name, length)) {
                result.dataVersion = readInt();
            } else if (type == INT && is(X_POS, name, length)) {
                result.x = readInt();
            } else if (type == INT && is(Z_POS, name, length)) {
                result.z = readInt();
            } else if (type == LONG && is(LAST_UPDATE, name, length)) {
                require(Long.BYTES);
                result.lastUpdate = nbt.getLong();
            } else if (type == INT_ARRAY && is(POSITION, name, length)) {
                int count = readInt();
                if (count == 2) {
                    result.position = new int[] {readInt(), readInt()};
                } else {
                    skipElements(count, Integer.BYTES);
                }
            } else if (type == COMPOUND && depth == 1 && is(LEVEL, name, length)) {
                Scan level = new Scan();
                compound(level, depth + 1);
                result.level = level;
            } else {
                return false;
            }
            return true;
        }

        private boolean is(byte[] expected, int name, int length) {
            return length == expected.length
                    && Arrays.equals(expected, 0, length, nbt.array(), name, name + length);
        }

        private void skip(int type, int depth) throws StrataFormatException {
            switch (type) {
                case BYTE, SHORT, INT, LONG, FLOAT, DOUBLE -> skipElements(1, size(type));
                case BYTE_ARRAY -> skipElements(readInt(), 1);
                case INT_ARRAY -> skipElements(readInt(), Integer.BYTES);
                case LONG_ARRAY -> skipElements(readInt(), Long.BYTES);
                case STRING -> skipString();
                case LIST -> list(depth + 1);
                case COMPOUND -> compound(null, depth + 1);
                default -> throw new StrataFormatException("its data is not NBT (tag type " + type + ")");
            }
        }

        private void list(int depth) throws StrataFormatException {
            if (depth > MAX_DEPTH) {
                throw new StrataFormatException("its data is nested deeper than " + MAX_DEPTH + " levels");
            }
            require(1);
            int type = nbt.get();
            int count = readInt();
            if (type >= BYTE && type <= DOUBLE) {
                skipElements(Math.max(0, count), size(type));
                return;
            }
            if (count > 0 && type == 0) {
                throw new StrataFormatException("its data is not NBT (a list of nothing with elements)");
            }
            for (int i = 0; i < count; i++) {
                skip(type, depth);
            }
        }

        private static int size(int type) {
            return switch (type) {
                case BYTE -> 1;
                case SHORT -> Short.BYTES;
                case INT, FLOAT -> Integer.BYTES;
                default -> Long.BYTES;
            };
        }

        private int readInt() throws StrataFormatException {
            require(Integer.BYTES);
            return nbt.getInt();
        }

        private void skipString() throws StrataFormatException {
            require(2);
            skipElements(nbt.getShort() & 0xFFFF, 1);
        }

        private void skipElements(int count, int size) throws StrataFormatException {
            if (count < 0) {
                throw new StrataFormatException("its data is not NBT (negative length " + count + ")");
            }
            long bytes = (long) count * size;
            require(bytes);
            nbt.position(nbt.position() + (int) bytes);
        }

        private void require(long bytes) throws StrataFormatException {
            if (nbt.remaining() < bytes) {
                throw new StrataFormatException("its data is not NBT (it ends inside a tag)");
            }
        }
    }
}
