package org.alex_melan.strata.format.codec.dense;

import org.alex_melan.strata.format.StrataFormatException;

/** Codes a permutation: the order of a palette relative to the order in which the cells first use its entries. */
final class PaletteOrder {

    private PaletteOrder() {}

    /** Codes which of the {@code left} remaining entries comes next; -1 for an entry that is not among them. */
    static int next(Contexts cm, int position, int left, int set, int context) throws StrataFormatException {
        cm.base[0] = Logistic.hash(left, context);
        cm.base[1] = Logistic.hash(context, 330);
        long coded = cm.number(position + 1, set, 2);
        if (coded < 0 || coded > left) {
            throw new StrataFormatException("Damaged dense chunk: no such palette position");
        }
        return (int) coded - 1;
    }
}
