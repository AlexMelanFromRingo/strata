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
import org.alex_melan.strata.format.codec.ZstdDictionary;
import org.alex_melan.strata.format.dict.DictionaryTrainer;
import picocli.CommandLine.Command;
import picocli.CommandLine.ITypeConverter;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParameterException;
import picocli.CommandLine.TypeConversionException;

/**
 * {@code strata train-dict <world> --type region}: trains a zstd dictionary on a sample of the world's own chunks of
 * one storage type and stores it in {@code <world>/strata/dicts/}, optionally as the world's default for that type
 * (what {@code convert} and the plugin encode new chunks with). Chunks are read as a server with Strata reads them
 * ({@link MergedRegion}): from the {@code .mca}, the {@code .strata}, or both. The dictionary embeds pieces of the
 * sampled data (sign text, names), so it stays in this world's folder.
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

    /** The region files that can be sampled, and the slots of their merged view that hold a chunk. */
    private record Source(RegionFiles region, int[] present) {}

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
            int first = position;
            for (byte[] raw : ctx.startingOver(() -> readSelected(ctx, source, first, selection))) {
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
        // A dictionary that saw only a part of the world may fit the rest badly: every new chunk would pay for that.
        boolean asDefault = setDefault && !ctx.reporter().hasErrors();
        ctx.dictionaries().install(type, dictionary, asDefault);

        String id = String.format(Locale.ROOT, "%08x", dictionary.id());
        ctx.out().println("Trained dictionary " + id + " (" + Text.count(dictionary.bytes().length) + " bytes) for "
                + type.dirName() + " data from " + Text.count(samples.size()) + " chunks (" + Text.size(bytes) + ").");
        ctx.out().println("Stored as strata/dicts/" + type.dirName() + "-" + id + ".zdict");
        if (setDefault && !asDefault) {
            ctx.reporter().error("the dictionary was not made the default, because some regions could not be read (see"
                    + " above); repair or move them away and run the command again");
            return;
        }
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
                try (MergedRegion view = open(ctx, region)) {
                    sources.add(new Source(region, view.chunkIndexes()));
                } catch (RegionFailure f) {
                    ctx.reporter().errors(f.lines());
                } catch (IOException | RuntimeException e) {
                    ctx.reporter().error(ctx.label(anyFile(region)) + ": " + Text.message(e));
                }
            }
        }
        return sources;
    }

    /** The region as a server reads it: its {@code .strata} records over its {@code .mca}. */
    private static MergedRegion open(WorldContext ctx, RegionFiles region) throws IOException {
        return MergedRegion.open(ctx, region.mca(), region.strata(), region.x(), region.z());
    }

    private static Path anyFile(RegionFiles region) {
        return region.strata() != null ? region.strata() : region.mca();
    }

    /** The chunks of the region that are in the sample; those that cannot be read are counted and skipped. */
    private List<byte[]> readSelected(WorldContext ctx, Source source, int firstPosition, Selection selection)
            throws IOException {
        List<byte[]> raws = new ArrayList<>();
        try (MergedRegion view = open(ctx, source.region())) {
            for (int k = 0; k < source.present().length; k++) {
                if (!selection.includes(firstPosition + k)) {
                    continue;
                }
                try {
                    MergedRegion.Chunk chunk = view.read(source.present()[k]);
                    if (chunk != null) {
                        raws.add(chunk.raw());
                    }
                } catch (MergedRegion.ChunkProblem p) {
                    skip(ctx, p.line());
                }
            }
        } catch (RegionFailure f) {
            f.lines().forEach(line -> skip(ctx, line));
        }
        return raws;
    }

    private void skip(WorldContext ctx, String message) {
        if (skipped++ < MAX_WARNINGS) {
            ctx.reporter().warning(message);
        }
    }
}
