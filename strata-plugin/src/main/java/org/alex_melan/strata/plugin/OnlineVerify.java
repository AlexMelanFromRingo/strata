package org.alex_melan.strata.plugin;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;
import org.alex_melan.strata.format.StorageType;
import org.alex_melan.strata.format.anvil.RegionCoords;
import org.alex_melan.strata.format.anvil.RegionFileNames;
import org.alex_melan.strata.format.codec.ChunkCodec;
import org.alex_melan.strata.format.container.ChunkEntry;
import org.alex_melan.strata.format.container.RegionContainer;

/**
 * {@code /strata verify <world>}: decodes every chunk record of every {@code .strata} file of a world (all dimensions
 * and storage types) and reports the ones that cannot be read, while the server runs. Run off the main thread.
 *
 * <p>A region the server has open is read through its {@link RegionBridge} (via {@link WorldBackend}); any other region
 * through {@link RegionContainer#openReadOnly}, which never changes the file. No second writable container is ever
 * opened. Failures are remembered for quarantine like the server's own, but never stop the server.
 */
final class OnlineVerify {

    /**
     * @param regions region files checked
     * @param chunks chunk records that decoded
     * @param corrupt chunk records that did not
     * @param problems one line per unreadable chunk or region file
     */
    record Report(int regions, long chunks, long corrupt, List<String> problems) {}

    private OnlineVerify() {}

    static Report verify(WorldBackend world) throws IOException {
        Path root = world.root();
        List<Path> files = regionFiles(root);
        int regions = 0;
        long chunks = 0;
        long corrupt = 0;
        List<String> problems = new ArrayList<>();
        for (Path file : files) {
            Optional<RegionCoords> coords = RegionFileNames.parse(file.getFileName().toString(), "strata");
            Path parent = file.getParent();
            Optional<StorageType> type = parent == null ? Optional.empty()
                    : StorageType.fromDirName(parent.getFileName().toString());
            if (coords.isEmpty() || type.isEmpty()) {
                continue; // not a region file of a storage folder
            }
            String label = root.relativize(file).toString();
            regions++;
            Counts counts;
            RegionBridge bridge = world.acquireIfOpen(file);
            try {
                counts = bridge != null ? throughServer(bridge, label, problems)
                        : readOnly(world, file, coords.get(), label, problems);
            } catch (IOException | RuntimeException e) {
                problems.add(label + ": " + Quarantine.message(e));
                corrupt++;
                continue;
            } finally {
                if (bridge != null) {
                    world.release(bridge);
                }
            }
            chunks += counts.ok;
            corrupt += counts.bad;
        }
        return new Report(regions, chunks, corrupt, List.copyOf(problems));
    }

    /**
     * The {@code .strata} files of the storage folders the server reads: of the world folder and {@code DIM-1},
     * {@code DIM1} (the old layout) and of every dimension, those behind symbolic links included.
     */
    private static List<Path> regionFiles(Path root) throws IOException {
        DimensionFolders.requireNoBrokenLink(root);
        List<Path> dimensions = new ArrayList<>(List.of(root, root.resolve("DIM-1"), root.resolve("DIM1")));
        dimensions.addAll(DimensionFolders.find(root.resolve("dimensions")));
        List<Path> files = new ArrayList<>();
        for (Path dimension : dimensions) {
            for (StorageType type : StorageType.values()) {
                Path folder = dimension.resolve(type.dirName());
                if (Files.isDirectory(folder)) {
                    try (Stream<Path> children = Files.list(folder)) {
                        children.filter(p -> p.getFileName().toString().endsWith(".strata") && Files.isRegularFile(p))
                                .forEach(files::add);
                    }
                }
            }
        }
        files.sort(null);
        return files;
    }

    static final class Counts {
        long ok;
        long bad;
    }

    /** Reads one chunk of a region. */
    @FunctionalInterface
    interface ChunkCheck {
        void read(int index) throws IOException;
    }

    /** Checks every slot of {@code indexes}: damage, or a disk that fails, at one chunk does not spare the others. */
    static Counts check(int[] indexes, String label, List<String> problems, ChunkCheck chunk) {
        Counts counts = new Counts();
        for (int index : indexes) {
            try {
                chunk.read(index);
                counts.ok++;
            } catch (IOException e) {
                counts.bad++;
                problems.add(chunkName(label, index) + ": " + Quarantine.message(e));
            }
        }
        return counts;
    }

    private static String chunkName(String label, int index) {
        return label + " chunk (" + index % 32 + ", " + index / 32 + ")";
    }

    private static Counts throughServer(RegionBridge bridge, String label, List<String> problems) {
        return check(bridge.strataIndexes(), label, problems, index -> bridge.read(index % 32, index / 32));
    }

    private static Counts readOnly(WorldBackend world, Path file, RegionCoords region, String label,
            List<String> problems) throws IOException {
        Path known = ContainerRegistry.folder(file.getParent()).resolve(file.getFileName()); // as the server knows it
        try (RegionContainer container = RegionContainer.openReadOnly(file, region.x(), region.z())) {
            return check(container.presentIndexes().toArray(), label, problems, index -> {
                ChunkEntry entry = container.entry(index % 32, index / 32).orElseThrow();
                try {
                    ChunkCodec.decode(container.read(index % 32, index / 32), world.dictionaries());
                } catch (IOException e) {
                    world.quarantine().readFailed(known, index, entry, chunkName(label, index), e, false);
                    throw e;
                }
            });
        }
    }
}
