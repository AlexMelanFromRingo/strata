package org.alex_melan.strata.format.nbt;

/**
 * A node of a Named Binary Tag tree: a game-independent model of Minecraft's NBT with exactly the 12 payload types of
 * the format. Nothing here depends on Minecraft or Paper classes.
 *
 * <p>The scalar, string and array tags are immutable values (the array tags copy on the way in and out). The two
 * containers, {@link CompoundTag} and {@link ListTag}, are mutable and compare by identity: use
 * {@link NbtEquality#semanticEquals} to compare trees. A tree must be acyclic.
 *
 * <p>There is no {@code End} tag: type id 0 only terminates a compound on the wire and is the element type of an
 * empty list that does not name one (which is what Minecraft writes).
 */
public sealed interface Tag
        permits NumericTags.ByteTag,
                NumericTags.ShortTag,
                NumericTags.IntTag,
                NumericTags.LongTag,
                NumericTags.FloatTag,
                NumericTags.DoubleTag,
                ArrayTags.ByteArrayTag,
                StringTag,
                ListTag,
                CompoundTag,
                ArrayTags.IntArrayTag,
                ArrayTags.LongArrayTag {

    /** Wire type ids, as in Minecraft. */
    int TYPE_END = 0;

    int TYPE_BYTE = 1;
    int TYPE_SHORT = 2;
    int TYPE_INT = 3;
    int TYPE_LONG = 4;
    int TYPE_FLOAT = 5;
    int TYPE_DOUBLE = 6;
    int TYPE_BYTE_ARRAY = 7;
    int TYPE_STRING = 8;
    int TYPE_LIST = 9;
    int TYPE_COMPOUND = 10;
    int TYPE_INT_ARRAY = 11;
    int TYPE_LONG_ARRAY = 12;

    /** The wire type id of this tag, 1 to 12. */
    int typeId();

    /** Whether {@code typeId} is one of the 12 payload types (1 to 12), i.e. not End and not unknown. */
    static boolean isPayloadType(int typeId) {
        return typeId >= TYPE_BYTE && typeId <= TYPE_LONG_ARRAY;
    }

    /** A readable name for messages. */
    static String typeName(int typeId) {
        return switch (typeId) {
            case TYPE_END -> "End";
            case TYPE_BYTE -> "Byte";
            case TYPE_SHORT -> "Short";
            case TYPE_INT -> "Int";
            case TYPE_LONG -> "Long";
            case TYPE_FLOAT -> "Float";
            case TYPE_DOUBLE -> "Double";
            case TYPE_BYTE_ARRAY -> "ByteArray";
            case TYPE_STRING -> "String";
            case TYPE_LIST -> "List";
            case TYPE_COMPOUND -> "Compound";
            case TYPE_INT_ARRAY -> "IntArray";
            case TYPE_LONG_ARRAY -> "LongArray";
            default -> "unknown(" + typeId + ")";
        };
    }
}
