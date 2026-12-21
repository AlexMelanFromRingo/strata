package org.alex_melan.strata.plugin;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.alex_melan.strata.format.codec.ChunkEnvelope;
import org.alex_melan.strata.format.codec.CodecId;
import org.alex_melan.strata.format.codec.EncodedChunk;
import org.alex_melan.strata.format.codec.ZstdDictionary;
import org.alex_melan.strata.format.container.ChunkEntry;
import org.alex_melan.strata.format.container.RegionContainer;
import org.alex_melan.strata.format.dict.DictionaryTrainer;

/** Shared helpers for the plugin tests: quiet captured logging, sample payloads, file surgery. */
final class TestSupport {

    private TestSupport() {}

    /** A logger that keeps its records in memory and prints nothing (test output stays clean). */
    static final class CapturedLog {
        private final Logger logger;
        private final List<LogRecord> records = new CopyOnWriteArrayList<>();

        CapturedLog() {
            logger = Logger.getAnonymousLogger();
            logger.setUseParentHandlers(false);
            logger.setLevel(Level.ALL);
            logger.addHandler(new Handler() {
                @Override
                public void publish(LogRecord record) {
                    records.add(record);
                }

                @Override
                public void flush() {}

                @Override
                public void close() {}
            });
        }

        Logger logger() {
            return logger;
        }

        List<String> messages(Level level) {
            List<String> out = new ArrayList<>();
            for (LogRecord r : records) {
                if (r.getLevel().equals(level)) {
                    out.add(r.getMessage());
                }
            }
            return out;
        }
    }

    /** Records every shutdown request instead of stopping anything. */
    static final class FakeShutdown implements ServerShutdown {
        final List<String> reasons = new CopyOnWriteArrayList<>();

        @Override
        public void shutdown(String reason) {
            reasons.add(reason);
        }
    }

    /** Records every halt request instead of halting the JVM. */
    static final class FakeHalt implements ServerHalt {
        final List<String> reasons = new CopyOnWriteArrayList<>();

        @Override
        public void halt(String reason) {
            reasons.add(reason);
        }
    }

    static StrataConfig config(Mode mode) {
        return config(mode, CorruptChunkPolicy.QUARANTINE, 0.25, 262_144);
    }

    static StrataConfig config(Mode mode, CorruptChunkPolicy onCorrupt, double garbageRatio, long minGarbageBytes) {
        return new StrataConfig(mode, 3, true, 256, garbageRatio, minGarbageBytes, List.of("*"),
                Compatibility.FINGERPRINT, onCorrupt);
    }

    /** A fixed clock (epoch seconds) for reproducible timestamps and quarantine file names. */
    static final long NOW = 1_800_000_000L;

    /** Deterministic, compressible bytes that look a little like NBT text; distinct per seed. */
    static byte[] payload(int seed, int length) {
        Random random = new Random(seed);
        String[] words = {"minecraft:stone", "minecraft:air", "Palette", "BlockStates", "Heightmaps", "xPos", "zPos",
            "Status", "minecraft:full", "biomes", "minecraft:plains", "DataVersion", "block_entities", "Sections"};
        StringBuilder text = new StringBuilder(length + 32);
        text.append("seed=").append(seed).append(';');
        while (text.length() < length) {
            text.append(words[random.nextInt(words.length)]).append(random.nextInt(64)).append(',');
        }
        return text.substring(0, length).getBytes(StandardCharsets.US_ASCII);
    }

    /** Incompressible bytes (for chunks that must spill into an .mcc file). */
    static byte[] noise(int seed, int length) {
        byte[] bytes = new byte[length];
        new Random(seed).nextBytes(bytes);
        return bytes;
    }

    /** An envelope as Strata's own encoder (the adapter's RegionFileVersion) would produce it. */
    static ByteBuffer envelope(EncodedChunk chunk) {
        return ByteBuffer.wrap(ChunkEnvelope.wrap(chunk));
    }

    static ByteBuffer rawEnvelope(byte[] raw) {
        return envelope(new EncodedChunk(CodecId.RAW, 0, raw.length, raw.clone()));
    }

    /** A record that is intact in the container but names a dictionary that does not exist anywhere. */
    static EncodedChunk missingDictionaryChunk(int dictId) {
        byte[] body = "not really zstd, never decoded".getBytes(StandardCharsets.US_ASCII);
        return new EncodedChunk(CodecId.ZSTD, dictId, 1234, body);
    }

    /** A record that is intact in the container but whose zstd body cannot be decoded (codec error). */
    static EncodedChunk undecodableZstdChunk() {
        byte[] body = "this is not a zstd frame at all".getBytes(StandardCharsets.US_ASCII);
        return new EncodedChunk(CodecId.ZSTD, 0, 77, body);
    }

    static ZstdDictionary trainDictionary(int seedBase) throws IOException {
        List<byte[]> samples = new ArrayList<>();
        for (int i = 0; i < 300; i++) {
            samples.add(payload(seedBase + i, 1500 + (i % 7) * 100));
        }
        return DictionaryTrainer.train(samples, 16 * 1024);
    }

    /** The entry of a slot, read from the file through a read-only container (the file must be closed or quiet). */
    static ChunkEntry entryOnDisk(Path strata, int rx, int rz, int lx, int lz) throws IOException {
        try (RegionContainer c = RegionContainer.openReadOnly(strata, rx, rz)) {
            return c.entry(lx, lz).orElseThrow();
        }
    }

    /** The raw record bytes (32-byte header + body) of an entry, as they are on disk. */
    static byte[] recordBytes(Path strata, ChunkEntry entry) throws IOException {
        byte[] file = Files.readAllBytes(strata);
        int from = Math.toIntExact(entry.offset());
        int to = Math.min(file.length, from + 32 + entry.bodyLength());
        byte[] out = new byte[to - from];
        System.arraycopy(file, from, out, 0, out.length);
        return out;
    }

    /** Flips one byte of the body of the record behind {@code entry}, so that its body checksum fails. */
    static void corruptBody(Path strata, ChunkEntry entry) throws IOException {
        byte[] file = Files.readAllBytes(strata);
        int at = Math.toIntExact(entry.offset()) + 32 + entry.bodyLength() / 2;
        file[at] ^= 0x5A;
        Files.write(strata, file);
    }

    static byte[] readAll(java.io.InputStream in) throws IOException {
        try (in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            in.transferTo(out);
            return out.toByteArray();
        }
    }
}
