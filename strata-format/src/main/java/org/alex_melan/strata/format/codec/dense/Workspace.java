package org.alex_melan.strata.format.codec.dense;

/** The predictors and buffers one thread needs to code a chunk, a megabyte or so; the model keeps them for reuse. */
final class Workspace {

    final Contexts cm;
    final CellPredictor cells;
    final BlockCoder blocks;
    final LightCoder light;

    Workspace(DenseModel model) {
        this(
                model,
                new Contexts(model.table, model.weights),
                new CellPredictor(model.cellTable, model.cellWeights));
    }

    Workspace(DenseModel model, Contexts cm, CellPredictor cells) {
        this.cm = cm;
        this.cells = cells;
        this.blocks = new BlockCoder(cm, cells, model);
        this.light = new LightCoder(cm, model.states);
    }

    /**
     * Fills the buffers that keep something from one chunk to the next with garbage. Whoever decodes a chunk in the
     * workspace that has just encoded it proves nothing unless this comes in between: a decoder that read something
     * before it wrote it would find the right value, once.
     */
    void scramble() {
        cm.scramble();
        cells.scramble();
        blocks.scramble();
        light.scramble();
    }
}
