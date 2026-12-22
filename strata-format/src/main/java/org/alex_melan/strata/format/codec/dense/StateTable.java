package org.alex_melan.strata.format.codec.dense;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReferenceArray;
import org.alex_melan.strata.format.StrataFormatException;
import org.alex_melan.strata.format.nbt.CompoundTag;
import org.alex_melan.strata.format.nbt.StringTag;
import org.alex_melan.strata.format.nbt.Tag;
import org.jspecify.annotations.Nullable;

/**
 * The block states the dense model knows, numbered from 1 (0 means "no block": outside the chunk), with the properties
 * from which light and height maps are predicted. A state is written with all its properties, whatever the notation in
 * the chunk; {@link #entry} gives the notation back.
 *
 * <p>The table is part of the frozen model. States it lacks (a newer Minecraft, a mod) are numbered per chunk above
 * {@link #size}; about them only the most common properties are assumed.
 */
final class StateTable {

    /** Palette entries as {@code {Name, Properties?}}, up to Minecraft 26.1. */
    static final int FORM_CLASSIC = 0;
    /** A default state as a plain string, any other as {@code {id, properties}}: Minecraft 26.3. */
    static final int FORM_SHORT = 1;
    /** Always {@code {id, properties?}} with all properties: what 26.3 writes for a palette it upgraded. */
    static final int FORM_LONG = 2;

    static final int FORMS = 3;

    static final int DEFAULT = 1;
    static final int AIR = 2;
    static final int BLOCKS_MOTION = 4;
    static final int FLUID = 8;
    static final int LEAVES = 16;
    /** Set if {@link #BLOCKS_MOTION} was the opposite in 26.1. */
    static final int MOTION_CHANGED = 32;

    private final String[] names;
    private final byte[] flags;
    /** Bits 0-3 how much light the block takes away, 4-7 how much it emits, 8-13 the faces that stop light. */
    private final char[] light;
    private final Map<String, Integer> byName = new HashMap<>();
    private final Map<String, Integer> defaults = new HashMap<>();
    private final AtomicReferenceArray<byte[]> entries;

    /** Parses lines of {@code name, flags, dampening, emission, faces}, separated by tabs. */
    StateTable(byte[] text) throws StrataFormatException {
        String[] lines = new String(text, StandardCharsets.UTF_8).split("\n");
        names = new String[lines.length + 1];
        flags = new byte[lines.length + 1];
        light = new char[lines.length + 1];
        entries = new AtomicReferenceArray<>(names.length * FORMS);
        names[0] = "";
        try {
            for (int i = 1; i < names.length; i++) {
                String[] f = lines[i - 1].split("\t");
                names[i] = f[0];
                flags[i] = Byte.parseByte(f[1]);
                light[i] = (char) (Integer.parseInt(f[2]) | Integer.parseInt(f[3]) << 4 | Integer.parseInt(f[4]) << 8);
                byName.put(f[0], i);
                if ((flags[i] & DEFAULT) != 0) {
                    defaults.put(blockOf(f[0]), i);
                }
            }
        } catch (RuntimeException e) {
            throw new StrataFormatException("Damaged block state table in the dense model", e);
        }
    }

    /** The number of the last known state. */
    int size() {
        return names.length - 1;
    }

    String name(int state) {
        return names[state];
    }

    /** The number of a state given with all its properties in the table's order; 0 if it is unknown. */
    int indexOf(String name) {
        return byName.getOrDefault(name, 0);
    }

    int flags(int state) {
        return state < names.length ? flags[state] : BLOCKS_MOTION;
    }

    int light(int state) {
        return state < names.length ? light[state] : 15;
    }

    static String blockOf(String state) {
        int bracket = state.indexOf('[');
        return bracket < 0 ? state : state.substring(0, bracket);
    }

    /** The state a palette entry names, in any notation; 0 if the table does not have it. */
    int lookup(Tag entry) {
        if (entry instanceof StringTag s) {
            return defaults.getOrDefault(s.value(), 0);
        }
        if (!(entry instanceof CompoundTag c)) {
            return 0;
        }
        if (c.size() == 1 && c.get("") instanceof StringTag s) {
            return defaults.getOrDefault(s.value(), 0);
        }
        boolean classic = c.containsKey("Name");
        String block = c.getString(classic ? "Name" : "id").orElse(null);
        Tag properties = c.get(classic ? "Properties" : "properties");
        if (block == null || c.size() != (properties == null ? 1 : 2)) {
            return 0;
        }
        int state = defaults.getOrDefault(block, 0);
        if (state == 0 || properties == null) {
            return state;
        }
        if (!(properties instanceof CompoundTag p)) {
            return 0;
        }
        StringBuilder full = new StringBuilder(block);
        char separator = '[';
        for (String key : propertyKeys(names[state])) {
            if (!(p.get(key) instanceof StringTag value)) {
                return 0;
            }
            full.append(separator).append(key).append('=').append(value.value());
            separator = ',';
        }
        return separator == '[' ? 0 : byName.getOrDefault(full.append(']').toString(), 0);
    }

    private static List<String> propertyKeys(String state) {
        List<String> keys = new ArrayList<>();
        int at = state.indexOf('[') + 1;
        while (at > 0) {
            keys.add(state.substring(at, state.indexOf('=', at)));
            at = state.indexOf(',', at) + 1;
        }
        return keys;
    }

    /** Whether the notation {@code form} writes this state as a plain string. */
    boolean plain(int state, int form) {
        return form == FORM_SHORT && (flags[state] & DEFAULT) != 0;
    }

    /** The bytes of a palette entry (the payload, without a type or name). The caller must not modify them. */
    byte[] entry(int state, int form) throws StrataFormatException {
        int slot = state * FORMS + form;
        byte[] bytes = entries.get(slot);
        if (bytes == null) {
            bytes = serialise(state, form);
            entries.set(slot, bytes);
        }
        return bytes;
    }

    private byte[] serialise(int state, int form) throws StrataFormatException {
        NbtOut out = new NbtOut(1 << 16);
        String name = names[state];
        if (plain(state, form)) {
            out.string(blockOf(name));
        } else {
            out.u8(Tag.TYPE_STRING);
            out.string(form == FORM_CLASSIC ? "Name" : "id");
            out.string(blockOf(name));
            int at = name.indexOf('[') + 1;
            if (at > 0) {
                out.u8(Tag.TYPE_COMPOUND);
                out.string(form == FORM_CLASSIC ? "Properties" : "properties");
                while (at > 0) {
                    int equals = name.indexOf('=', at);
                    int comma = name.indexOf(',', at);
                    out.u8(Tag.TYPE_STRING);
                    out.string(name.substring(at, equals));
                    out.string(name.substring(equals + 1, comma < 0 ? name.length() - 1 : comma));
                    at = comma + 1;
                }
                out.u8(Tag.TYPE_END);
            }
            out.u8(Tag.TYPE_END);
        }
        return Arrays.copyOf(out.buffer(), out.size());
    }

    /** How the notation {@code form} spells the state, for the encoder's check that nothing unusual is lost. */
    boolean spells(Tag entry, int state, int form) {
        if (entry instanceof CompoundTag c && c.size() == 1 && c.get("") instanceof StringTag s) {
            entry = s;
        }
        if (plain(state, form) || entry instanceof StringTag) {
            return plain(state, form) && entry instanceof StringTag;
        }
        CompoundTag c = (CompoundTag) entry;
        boolean classic = c.containsKey("Name");
        @Nullable Tag properties = c.get(classic ? "Properties" : "properties");
        if (classic != (form == FORM_CLASSIC)) {
            return false;
        }
        int written = properties instanceof CompoundTag p ? p.size() : 0;
        return written == propertyKeys(names[state]).size();
    }
}
