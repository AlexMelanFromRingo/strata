package org.alex_melan.strata.format.nbt;

import java.util.Arrays;
import java.util.Map;
import org.alex_melan.strata.format.nbt.ArrayTags.ByteArrayTag;
import org.alex_melan.strata.format.nbt.ArrayTags.IntArrayTag;
import org.alex_melan.strata.format.nbt.ArrayTags.LongArrayTag;
import org.jspecify.annotations.Nullable;

/**
 * Semantic equality of NBT trees (spec 6.4): two trees are equal exactly when they serialise to the same content apart
 * from the order of compound keys.
 *
 * <ul>
 *   <li>The key order of a compound does not matter, at any depth.
 *   <li>Types matter: an Int is never equal to a Long of the same value.
 *   <li>Lists are ordered, and equal lists have the same element type (also when empty) and the same elements.
 *   <li>Arrays are compared element by element, i.e. bytewise.
 *   <li>Float and double are compared by their raw bits: NaNs with different payloads differ, and {@code 0.0}
 *       differs from {@code -0.0}.
 * </ul>
 */
public final class NbtEquality {

    private NbtEquality() {}

    /**
     * Whether the two trees are semantically equal. Two nulls are equal.
     *
     * @throws IllegalArgumentException if a tree is nested deeper than {@link NbtIo#MAX_DEPTH} (it could not be
     *     written or read either; this also protects against cyclic trees)
     */
    public static boolean semanticEquals(@Nullable Tag a, @Nullable Tag b) {
        return equal(a, b, 1);
    }

    private static boolean equal(@Nullable Tag a, @Nullable Tag b, int depth) {
        if (a == b) {
            return true;
        }
        if (a == null || b == null || a.typeId() != b.typeId()) {
            return false;
        }
        return switch (a) {
            case NumericTags.ByteTag x -> x.value() == ((NumericTags.ByteTag) b).value();
            case NumericTags.ShortTag x -> x.value() == ((NumericTags.ShortTag) b).value();
            case NumericTags.IntTag x -> x.value() == ((NumericTags.IntTag) b).value();
            case NumericTags.LongTag x -> x.value() == ((NumericTags.LongTag) b).value();
            case NumericTags.FloatTag x -> x.rawBits() == ((NumericTags.FloatTag) b).rawBits();
            case NumericTags.DoubleTag x -> x.rawBits() == ((NumericTags.DoubleTag) b).rawBits();
            case StringTag x -> x.value().equals(((StringTag) b).value());
            case ByteArrayTag x -> Arrays.equals(x.raw(), ((ByteArrayTag) b).raw());
            case IntArrayTag x -> Arrays.equals(x.raw(), ((IntArrayTag) b).raw());
            case LongArrayTag x -> Arrays.equals(x.raw(), ((LongArrayTag) b).raw());
            case ListTag x -> equalLists(x, (ListTag) b, checkDepth(depth));
            case CompoundTag x -> equalCompounds(x, (CompoundTag) b, checkDepth(depth));
        };
    }

    private static boolean equalLists(ListTag a, ListTag b, int depth) {
        if (a.elementType() != b.elementType() || a.size() != b.size()) {
            return false;
        }
        for (int i = 0; i < a.size(); i++) {
            if (!equal(a.get(i), b.get(i), depth + 1)) {
                return false;
            }
        }
        return true;
    }

    private static boolean equalCompounds(CompoundTag a, CompoundTag b, int depth) {
        if (a.size() != b.size()) {
            return false;
        }
        for (Map.Entry<String, Tag> entry : a.entries().entrySet()) {
            Tag other = b.get(entry.getKey());
            if (other == null || !equal(entry.getValue(), other, depth + 1)) {
                return false;
            }
        }
        return true;
    }

    private static int checkDepth(int depth) {
        if (depth > NbtIo.MAX_DEPTH) {
            throw new IllegalArgumentException("NBT tree nested deeper than " + NbtIo.MAX_DEPTH + " levels");
        }
        return depth;
    }
}
