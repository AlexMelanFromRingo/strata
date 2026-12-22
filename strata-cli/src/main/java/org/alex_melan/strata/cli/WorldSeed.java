package org.alex_melan.strata.cli;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.OptionalLong;
import org.alex_melan.strata.format.nbt.CompoundTag;
import org.alex_melan.strata.format.nbt.NbtIo;
import org.alex_melan.strata.format.nbt.NumericTags.LongTag;
import org.alex_melan.strata.format.nbt.Tag;

/**
 * Finds the seed that a dimension was generated with, for the dense codec. Paper 26.x keeps it in a file of each
 * dimension, vanilla in the same file at the top of the world, and versions before 26.1 in {@code level.dat}.
 */
final class WorldSeed {

    private static final Path SETTINGS = Path.of("data", "minecraft", "world_gen_settings.dat");
    private static final long MAX_BYTES = 16 << 20;

    private WorldSeed() {}

    /**
     * The seed of the dimension that {@code storageDir} (its {@code region} folder) belongs to; empty if no file names
     * one or can be read. A chunk is stored correctly whatever the seed, so none of this is an error.
     */
    static OptionalLong of(Path worldRoot, Path storageDir) {
        Path dimension = storageDir.toAbsolutePath().normalize().getParent();
        for (Path folder : dimension == null ? List.of(worldRoot) : List.of(dimension, worldRoot)) {
            OptionalLong seed = read(folder.resolve(SETTINGS), "data", "seed");
            if (seed.isPresent()) {
                return seed;
            }
        }
        return read(worldRoot.resolve("level.dat"), "Data", "WorldGenSettings", "seed");
    }

    private static OptionalLong read(Path file, String... path) {
        if (!Files.isRegularFile(file)) {
            return OptionalLong.empty();
        }
        try {
            Tag tag = NbtIo.readGzip(file, MAX_BYTES);
            for (String key : path) {
                tag = tag instanceof CompoundTag compound ? compound.get(key) : null;
            }
            return tag instanceof LongTag seed ? OptionalLong.of(seed.value()) : OptionalLong.empty();
        } catch (IOException e) {
            return OptionalLong.empty();
        }
    }
}
