package org.alex_melan.strata.format.testutil;

import com.github.luben.zstd.ZstdDictTrainer;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.alex_melan.strata.format.StorageType;
import org.alex_melan.strata.format.codec.ZstdDictionary;

/**
 * Zstd dictionaries trained on the fly from {@link SampleNbt} data, so tests never depend on dictionary files. Training
 * is deterministic for a given zstd version (fixed sample seeds) and the result is cached per storage type for the
 * lifetime of the JVM; {@link ZstdDictionary} is thread-safe, so sharing is fine.
 */
public final class TestDicts {

    /** Seeds 0..SAMPLE_COUNT-1 are the training set; use other seeds for held-out data. */
    public static final int SAMPLE_COUNT = 200;

    private static final int DICT_SIZE = 64 * 1024;
    private static final Map<StorageType, ZstdDictionary> CACHE = new ConcurrentHashMap<>();

    private TestDicts() {}

    /** A dictionary trained from {@code SampleNbt.forType(type, 0..199)}. */
    public static ZstdDictionary trained(StorageType type) {
        return CACHE.computeIfAbsent(type, TestDicts::train);
    }

    private static ZstdDictionary train(StorageType type) {
        byte[][] samples = new byte[SAMPLE_COUNT][];
        int total = 0;
        for (int seed = 0; seed < SAMPLE_COUNT; seed++) {
            samples[seed] = SampleNbt.forType(type, seed);
            total += samples[seed].length;
        }
        ZstdDictTrainer trainer = new ZstdDictTrainer(total, DICT_SIZE);
        for (byte[] sample : samples) {
            if (!trainer.addSample(sample)) {
                throw new IllegalStateException("training buffer too small for " + type);
            }
        }
        return new ZstdDictionary(trainer.trainSamples());
    }
}
