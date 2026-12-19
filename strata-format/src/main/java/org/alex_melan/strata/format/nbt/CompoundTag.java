package org.alex_melan.strata.format.nbt;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * A string-keyed map of tags. <b>Mutable</b>; compares by identity (see {@link NbtEquality#semanticEquals}).
 *
 * <p>Entries keep their insertion order, so a tree that was read is written back in the order it was read and the
 * output is deterministic. The order carries no meaning: {@link NbtEquality#semanticEquals} ignores it. Putting a key
 * that already exists replaces the value and keeps the key's original position, so when the input has duplicate keys
 * the last one wins, as in Minecraft.
 */
public final class CompoundTag implements Tag {

    private final Map<String, Tag> entries = new LinkedHashMap<>();

    @Override
    public int typeId() {
        return TYPE_COMPOUND;
    }

    /**
     * Sets {@code key} to {@code tag}, replacing a previous value.
     *
     * @return this compound, for chaining
     */
    public CompoundTag put(String key, Tag tag) {
        entries.put(Objects.requireNonNull(key, "key"), Objects.requireNonNull(tag, "tag"));
        return this;
    }

    /** The value for {@code key}, or null if there is none. */
    public @Nullable Tag get(String key) {
        return entries.get(key);
    }

    /** The value for {@code key} if it is present and a compound; empty if it is absent or of another type. */
    public Optional<CompoundTag> getCompound(String key) {
        return entries.get(key) instanceof CompoundTag compound ? Optional.of(compound) : Optional.empty();
    }

    /** The value for {@code key} if it is present and a string; empty if it is absent or of another type. */
    public Optional<String> getString(String key) {
        return entries.get(key) instanceof StringTag string ? Optional.of(string.value()) : Optional.empty();
    }

    public boolean containsKey(String key) {
        return entries.containsKey(key);
    }

    /** Removes {@code key}; returns the removed value, or null if there was none. */
    public @Nullable Tag remove(String key) {
        return entries.remove(key);
    }

    public int size() {
        return entries.size();
    }

    public boolean isEmpty() {
        return entries.isEmpty();
    }

    /** A read-only view of the keys, in insertion order. */
    public Set<String> keys() {
        return Collections.unmodifiableSet(entries.keySet());
    }

    /** A read-only view of the entries, in insertion order. */
    public Map<String, Tag> entries() {
        return Collections.unmodifiableMap(entries);
    }

    @Override
    public String toString() {
        return "CompoundTag" + entries.keySet();
    }
}
