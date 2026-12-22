package org.alex_melan.strata.format.dict;

import com.github.luben.zstd.ZstdDictTrainer;
import com.github.luben.zstd.ZstdException;
import java.util.List;
import org.alex_melan.strata.format.StrataFormatException;
import org.alex_melan.strata.format.codec.ZstdDictionary;

/**
 * Trains zstd dictionaries from sample payloads (uncompressed chunk NBT of one storage type). Keep samples of one type
 * apart: a dictionary for region data is useless for poi data.
 *
 * <p>A trained dictionary embeds raw pieces of its samples (sign and book text, player names and UUIDs), so one trained
 * on a real world must stay with that world; only dictionaries trained on generated worlds may be bundled.
 */
public final class DictionaryTrainer {

    /** The default dictionary size: 110 KiB. */
    public static final int DEFAULT_DICT_SIZE = 112_640;

    /** Fewer samples than this cannot yield a dictionary worth having (zstd advises thousands). */
    static final int MIN_SAMPLES = 10;

    private DictionaryTrainer() {}

    /** Like {@link #train(List, int)} with {@link #DEFAULT_DICT_SIZE}. */
    public static ZstdDictionary train(List<byte[]> samples) throws StrataFormatException {
        return train(samples, DEFAULT_DICT_SIZE);
    }

    /**
     * Trains a dictionary. The samples are not modified.
     *
     * @param samples the training set, at least {@value #MIN_SAMPLES} payloads; the more and the more varied the better
     * @param dictSizeBytes the largest dictionary to produce; the result may be smaller
     * @throws IllegalArgumentException if {@code dictSizeBytes} is not positive
     * @throws StrataFormatException if there are too few samples, zstd cannot train on them, or the result is not a
     *     usable dictionary (for example, it has no id)
     */
    public static ZstdDictionary train(List<byte[]> samples, int dictSizeBytes) throws StrataFormatException {
        if (dictSizeBytes <= 0) {
            throw new IllegalArgumentException("dictSizeBytes must be positive: " + dictSizeBytes);
        }
        if (samples.size() < MIN_SAMPLES) {
            throw new StrataFormatException("Dictionary training needs at least " + MIN_SAMPLES + " samples, got "
                    + samples.size());
        }
        long totalBytes = 0;
        for (byte[] sample : samples) {
            totalBytes += sample.length;
        }
        if (totalBytes > Integer.MAX_VALUE) {
            throw new StrataFormatException(
                    "Dictionary training samples total " + totalBytes + " bytes; at most " + Integer.MAX_VALUE
                            + " are supported, train on a subset");
        }

        byte[] trained;
        try {
            ZstdDictTrainer trainer = new ZstdDictTrainer((int) totalBytes, dictSizeBytes);
            for (byte[] sample : samples) {
                if (!trainer.addSample(sample)) {
                    throw new IllegalStateException("zstd trainer buffer is smaller than the samples it was sized for");
                }
            }
            trained = trainer.trainSamples();
        } catch (ZstdException e) {
            throw new StrataFormatException("Dictionary training failed on " + samples.size() + " samples ("
                    + totalBytes + " bytes, dictionary size " + dictSizeBytes + "): " + e.getMessage(), e);
        }
        return usable(trained);
    }

    static ZstdDictionary usable(byte[] trained) throws StrataFormatException {
        try {
            return ZstdDictionary.fromBytes(trained); // rejects a result without an id (id 0 means "no dictionary")
        } catch (StrataFormatException e) {
            throw new StrataFormatException("Dictionary training produced an unusable dictionary: " + e.getMessage(), e);
        }
    }
}
