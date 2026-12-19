package org.alex_melan.strata.cli;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import org.alex_melan.strata.cli.WorldScanner.RegionFiles;
import org.alex_melan.strata.cli.WorldScanner.StorageDir;
import org.alex_melan.strata.format.StorageType;
import org.alex_melan.strata.format.StrataFormatException;
import org.alex_melan.strata.format.anvil.AnvilRegionReader;
import org.alex_melan.strata.format.codec.ChunkCodec;
import org.alex_melan.strata.format.codec.ZstdDictionary;
import org.alex_melan.strata.format.container.ContainerOptions;
import org.alex_melan.strata.format.container.RegionContainer;
import org.alex_melan.strata.format.dict.DictionaryTrainer;
import picocli.CommandLine.Command;
import picocli.CommandLine.ITypeConverter;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParameterException;
import picocli.CommandLine.TypeConversionException;

/**
 * {@code strata train-dict <world> --type region}: trains a zstd dictionary on a sample of the world's own chunks of
 * one storage type and stores it in {@code <world>/strata/dicts/}, optionally as the world's default for that type
 * (what {@code convert} and the plugin encode new chunks with). Chunks are read from the {@code .mca} files, or from
 * the {@code .strata} file of a region that has no {@code .mca}. The dictionary embeds pieces of the sampled data
 * (sign text, names), so it stays in this world's folder.
 */
@Command(name = "train-dict", mixinStandardHelpOptions = true, sortOptions = false,
        description = "Trains a zstd dictionary on the world's chunks and stores it in the world.")
final class TrainDictCommand extends WorldCommand {

    /** Zstd advises about 100 times the dictionary size; more only costs memory (the samples are held twice). */
    private static final long MAX_SAMPLE_BYTES = 256L * 1024 * 1024;
    private static final int MAX_WARNINGS = 10;
    private static final long SEED = 0x5712A7AL;

    static final class StorageTypeConverter implements ITypeConverter<StorageType> {
        @Override
        public StorageType convert(String value) {
            return StorageType.fromDirName(value)
                    .orElseThrow(() -> new TypeConversionException("expected region, entities or poi"));
        }
    }

    @Option(names = "--type", required = true, paramLabel = "region|entities|poi",
            converter = StorageTypeConverter.class, description = "Which kind of data to train on.")
    StorageType type;

    @Option(names = "--size", paramLabel = "<bytes>",
            description = "Largest dictionary to produce (default: ${DEFAULT-VALUE}).")
    int size = DictionaryTrainer.DEFAULT_DICT_SIZE;

    @Option(names = "--sample", paramLabel = "<chunks>",
            description = "How many chunks to train on, spread over the whole world (default: ${DEFAULT-VALUE}).")
    int sample = 20_000;

    @Option(names = "--set-default",
            description = "Make the dictionary the world's default for this type, used for new chunks.")
    boolean setDefault;

    /** The chunks of one region file that can be sampled: the file, and the slot indexes that hold a chunk. */
    private record Source(RegionFiles region, Path file, boolean anvil, int[] present) {}

    /** Reads the raw chunk bytes of one region file. */
    private interface ChunkReader extends AutoCloseable {
        /** Slot indexes ({@code localZ * 32 + localX}) of the chunks in the file. */
        int[] present();

        byte[] read(int index) throws IOException;

        @Override
        void close() throws IOException;
    }

    /** Which of the chunks, counted over all region files in order, are in the sample. */
    private static final class Selection {
        private final BitSet marked = new BitSet();
        private final boolean all;
        private final boolean inverted;

        /** {@code count} distinct positions out of {@code total}, always the same ones for the same numbers. */
        Selection(int total, int count) {
            all = total <= count;
            inverted = !all && count > total / 2;
            if (!all) {
                int marks = inverted ? total - count : count; // if most are wanted, mark those to leave out
                Random random = new Random(SEED);
                int done = 0;
                while (done < marks) {
                    int position = random.nextInt(total);
                    if (!marked.get(position)) {
                        marked.set(position);
                        done++;
                    }
                }
            }
        }

        boolean includes(int position) {
            return all || marked.get(position) != inverted;
        }
    }

    private int skipped;

    @Override
    void checkArguments() {
        if (size < 1) {
            throw new ParameterException(spec.commandLine(), "--size must be positive, not " + size);
        }
        if (sample < 1) {
            throw new ParameterException(spec.commandLine(), "--sample must be positive, not " + sample);
        }
    }

    @Override
    void run(WorldContext ctx) throws IOException {
        List<Source> sources = findSources(ctx);
        long total = 0;
        for (Source source : sources) {
            total += source.present().length;
        }
        if (total == 0) {
            ctx.reporter().error("this world has no " + type.dirName() + " chunks to train on");
            return;
        }
        Selection selection = new Selection(Math.toIntExact(total), sample);

        List<byte[]> samples = new ArrayList<>();
        long bytes = 0;
        int position = 0;
        boolean cutOff = false;
        for (Source source : sources) {
            if (bytes > MAX_SAMPLE_BYTES) {
                cutOff = true;
                break;
            }
            for (byte[] raw : readSelected(ctx, source, position, selection)) {
                samples.add(raw);
                bytes += raw.length;
            }
            position += source.present().length;
        }
        if (skipped > 0) {
            ctx.reporter().warning(skipped + " chunks could not be read and were left out (run verify for details)");
        }
        if (cutOff) {
            ctx.reporter().warning("the sample was cut off at " + Text.size(MAX_SAMPLE_BYTES)
                    + ": the regions after that were not sampled");
        }

        ZstdDictionary dictionary;
        try {
            dictionary = DictionaryTrainer.train(samples, size);
        } catch (StrataFormatException e) {
            ctx.reporter().error("cannot train a dictionary: " + Text.message(e) + " (" + samples.size()
                    + " chunks sampled)");
            return;
        }
        ctx.dictionaries().install(type, dictionary, setDefault);

        String id = String.format(Locale.ROOT, "%08x", dictionary.id());
        ctx.out().println("Trained dictionary " + id + " (" + Text.count(dictionary.bytes().length) + " bytes) for "
                + type.dirName() + " data from " + Text.count(samples.size()) + " chunks (" + Text.size(bytes) + ").");
        ctx.out().println("Stored as strata/dicts/" + type.dirName() + "-" + id + ".zdict");
        ctx.out().println(setDefault
                ? "It is now the default for " + type.dirName() + " data: convert and the plugin use it for new chunks."
                : "It is not the default yet: run again with --set-default to make it so.");
    }

    private List<Source> findSources(WorldContext ctx) {
        List<Source> sources = new ArrayList<>();
        for (StorageDir storage : ctx.storageDirs()) {
            if (storage.type() != type) {
                continue;
            }
            List<RegionFiles> regions;
            try {
                regions = WorldScanner.regions(storage);
            } catch (IOException e) {
                ctx.reporter().error(ctx.label(storage.dir()) + ": cannot list the folder: " + Text.message(e));
                continue;
            }
            for (RegionFiles region : regions) {
                // The .mca is preferred: it needs no dictionary to be read.
                boolean anvil = region.mca() != null;
                Path file = anvil ? region.mca() : region.strata();
                try (ChunkReader reader = open(ctx, region, file, anvil)) {
                    sources.add(new Source(region, file, anvil, reader.present()));
                } catch (IOException | RuntimeException e) {
                    ctx.reporter().error(ctx.label(file) + ": " + Text.message(e));
                }
            }
        }
        return sources;
    }

    private static ChunkReader open(WorldContext ctx, RegionFiles region, Path file, boolean anvil)
            throws IOException {
        if (anvil) {
            AnvilRegionReader reader = AnvilRegionReader.open(file);
            int[] present = reader.presentIndexes().toArray();
            return new ChunkReader() {
                @Override
                public byte[] read(int index) throws IOException {
                    return reader.readRaw(index & 31, index >> 5);
                }

                @Override
                public int[] present() {
                    return present;
                }

                @Override
                public void close() throws IOException {
                    reader.close();
                }
            };
        }
        RegionContainer container = RegionContainer.open(file, region.x(), region.z(), ContainerOptions.DEFAULT);
        int[] present = container.presentIndexes().toArray();
        return new ChunkReader() {
            @Override
            public byte[] read(int index) throws IOException {
                return ChunkCodec.decode(container.read(index & 31, index >> 5), ctx.dictionaries());
            }

            @Override
            public int[] present() {
                return present;
            }

            @Override
            public void close() throws IOException {
                container.close();
            }
        };
    }

    /** The chunks of the file that are in the sample; those that cannot be read are counted and skipped. */
    private List<byte[]> readSelected(WorldContext ctx, Source source, int firstPosition, Selection selection)
            throws IOException {
        List<byte[]> raws = new ArrayList<>();
        String label = ctx.label(source.file());
        try (ChunkReader reader = open(ctx, source.region(), source.file(), source.anvil())) {
            for (int k = 0; k < source.present().length; k++) {
                if (!selection.includes(firstPosition + k)) {
                    continue;
                }
                int index = source.present()[k];
                try {
                    byte[] raw = reader.read(index);
                    if (raw != null) {
                        raws.add(raw);
                    }
                } catch (StrataFormatException e) {
                    skip(ctx, label + " " + Text.chunk(index) + ": " + Text.message(e));
                }
            }
        } catch (StrataFormatException e) {
            skip(ctx, label + ": " + Text.message(e));
        }
        return raws;
    }

    private void skip(WorldContext ctx, String message) {
        if (skipped++ < MAX_WARNINGS) {
            ctx.reporter().warning(message);
        }
    }
}
