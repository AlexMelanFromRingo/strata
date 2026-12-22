package org.alex_melan.strata.format.codec.dense;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.alex_melan.strata.format.StrataFormatException;

/**
 * Codes strings: keys, ids, names. A string is a number in the model's vocabulary (frequent ones first), one that this
 * chunk already used, or spelled out.
 */
final class Names {

    private static final int FRESH = 0;
    private static final int SPELLED = 15;

    private static final int SET_LENGTH = 0;
    private static final int SET_INDEX = 1;
    private static final int SET_FRESH = 2; // and 3
    private static final int SET_SPELL_LENGTH = 4; // and 5
    private static final int SET_SPELL = 6;

    private final Contexts cm;
    private final String[] vocabulary;
    private final Map<String, Integer> index;
    private final List<String> fresh = new ArrayList<>();
    private final Map<String, Integer> freshIndex = new HashMap<>();
    private final int limit;

    /**
     * @param vocabulary at most 2^14 - 1 strings
     * @param limit the length in bytes a string can have at most (the size of the whole chunk)
     */
    Names(Contexts cm, String[] vocabulary, Map<String, Integer> index, int limit) {
        this.cm = cm;
        this.vocabulary = vocabulary;
        this.index = index;
        this.limit = limit;
    }

    /** Codes a string; {@code a} is the strongest context, {@code c} the weakest. */
    String code(String value, int a, int b, int c) throws StrataFormatException {
        int known = 0;
        int kind = 0;
        if (!cm.decoding()) {
            Integer i = index.get(value);
            if (i != null) {
                known = i + 1;
                kind = 32 - Integer.numberOfLeadingZeros(known);
            } else {
                kind = freshIndex.containsKey(value) ? FRESH : SPELLED;
            }
        }
        contexts(a, b, c);
        kind = cm.tree(kind, 4, SET_LENGTH, 3);
        if (kind == FRESH) {
            int back = cm.decoding() ? 0 : fresh.size() - 1 - freshIndex.get(value);
            back = (int) cm.number(back, SET_FRESH, 3);
            if (back < 0 || back >= fresh.size()) {
                throw new StrataFormatException("Damaged dense chunk: no such string");
            }
            return fresh.get(fresh.size() - 1 - back);
        }
        if (kind == SPELLED) {
            String s = spell(value, c);
            freshIndex.put(s, fresh.size());
            fresh.add(s);
            return s;
        }
        int node = 1;
        for (int i = kind - 2; i >= 0; i--) {
            node = node << 1 | cm.bit(known >>> i & 1, SET_INDEX, 3, node + 16);
        }
        if (node > vocabulary.length) {
            throw new StrataFormatException("Damaged dense chunk: no such name");
        }
        return vocabulary[node - 1];
    }

    private void contexts(int a, int b, int c) {
        cm.base[0] = Logistic.hash(a, 101);
        cm.base[1] = Logistic.hash(b, 102);
        cm.base[2] = Logistic.hash(c, 103);
    }

    private String spell(String value, int context) throws StrataFormatException {
        byte[] in = new byte[0];
        int length = 0;
        if (!cm.decoding()) {
            NbtOut out = new NbtOut(1 << 18);
            out.string(value);
            in = out.buffer();
            length = out.size() - 2;
        }
        cm.base[0] = Logistic.hash(context, 104);
        cm.base[1] = 105;
        length = (int) cm.number(length, SET_SPELL_LENGTH, 2);
        if (length < 0 || length > Math.min(limit, 0xFFFF)) {
            throw new StrataFormatException("Damaged dense chunk: string of " + length + " bytes");
        }
        byte[] text = new byte[length + 2];
        text[0] = (byte) (length >> 8);
        text[1] = (byte) length;
        int h1 = 0;
        int h2 = 0;
        int h3 = 0;
        for (int i = 0; i < length; i++) {
            cm.base[0] = 106;
            cm.base[1] = Logistic.hash(h1, 107);
            cm.base[2] = Logistic.hash(h2, 108);
            cm.base[3] = Logistic.hash(h3, 109);
            cm.base[4] = Logistic.hash(h1, context);
            int c = cm.tree(cm.decoding() ? 0 : in[i + 2] & 0xFF, 8, SET_SPELL, 5);
            text[i + 2] = (byte) c;
            h3 = h2 << 8 | c;
            h2 = h1 << 8 | c;
            h1 = c;
        }
        try {
            return new DataInputStream(new ByteArrayInputStream(text)).readUTF();
        } catch (IOException e) {
            throw new StrataFormatException("Damaged dense chunk: malformed string", e);
        }
    }
}
