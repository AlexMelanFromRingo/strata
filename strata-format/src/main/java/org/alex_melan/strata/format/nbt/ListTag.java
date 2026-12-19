package org.alex_melan.strata.format.nbt;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * An ordered list of tags that all have the same type. <b>Mutable</b>; compares by identity (see
 * {@link NbtEquality#semanticEquals}).
 *
 * <p>The list carries its element type id, so an empty list keeps the type it was read with (Minecraft writes End,
 * 0, for an empty list; other ids are preserved as read). A list created without a type adopts the type of the first
 * element added; once the type is set, elements of another type are refused.
 */
public final class ListTag implements Tag {

    private final List<Tag> elements = new ArrayList<>();
    private int elementType;

    /** An empty list of unspecified (End) element type; it takes the type of the first element added. */
    public ListTag() {
        this(TYPE_END);
    }

    /**
     * An empty list with a declared element type.
     *
     * @param elementType 0 (End) or one of the 12 payload type ids
     * @throws IllegalArgumentException for any other id
     */
    public ListTag(int elementType) {
        if (elementType != TYPE_END && !Tag.isPayloadType(elementType)) {
            throw new IllegalArgumentException("Invalid NBT list element type " + elementType);
        }
        this.elementType = elementType;
    }

    @Override
    public int typeId() {
        return TYPE_LIST;
    }

    /** The element type id: 0 for a list that has no declared type, otherwise 1 to 12. */
    public int elementType() {
        return elementType;
    }

    public int size() {
        return elements.size();
    }

    public boolean isEmpty() {
        return elements.isEmpty();
    }

    public Tag get(int index) {
        return elements.get(index);
    }

    /** A read-only view of the elements, in order. */
    public List<Tag> elements() {
        return Collections.unmodifiableList(elements);
    }

    /**
     * Appends an element.
     *
     * @return this list, for chaining
     * @throws IllegalArgumentException if the list already has an element type and {@code tag} is of another type
     */
    public ListTag add(Tag tag) {
        Objects.requireNonNull(tag, "tag");
        if (elementType == TYPE_END) {
            elementType = tag.typeId();
        } else if (tag.typeId() != elementType) {
            throw new IllegalArgumentException("Cannot add a " + Tag.typeName(tag.typeId()) + " tag to a list of "
                    + Tag.typeName(elementType) + " tags");
        }
        elements.add(tag);
        return this;
    }

    @Override
    public String toString() {
        return "ListTag[" + Tag.typeName(elementType) + " x" + elements.size() + "]";
    }
}
