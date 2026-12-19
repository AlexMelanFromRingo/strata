package org.alex_melan.strata.plugin;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;
import org.alex_melan.strata.format.StorageType;
import org.alex_melan.strata.format.StrataFormatException;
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
        List<Path> files;
        Path root = world.root();
        Path own = root.resolve("strata");
        try (Stream<Path> walk = Files.walk(root)) {
            files = walk.filter(p -> !p.startsWith(own))
                    .filter(p -> p.getFileName().toString().endsWith(".strata"))
                    .filter(Files::isRegularFile)
                    .sorted()
                    .toList();
        }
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

    private static final class Counts {
        long ok;
        long bad;
    }

    private static Counts throughServer(RegionBridge bridge, String label, List<String> problems) {
        Counts counts = new Counts();
        for (int index : bridge.strataIndexes()) {
            try {
                if (bridge.read(index % 32, index / 32) != null) {
                    counts.ok++;
                }
            } catch (IOException e) {
                counts.bad++;
                problems.add(label + " chunk (" + index % 32 + ", " + index / 32 + "): " + Quarantine.message(e));
            }
        }
        return counts;
    }

    private static Counts readOnly(WorldBackend world, Path file, RegionCoords region, String label,
            List<String> problems) throws IOException {
        Counts counts = new Counts();
        try (RegionContainer container = RegionContainer.openReadOnly(file, region.x(), region.z())) {
            for (int index : container.presentIndexes().toArray()) {
                int x = index % 32;
                int z = index / 32;
                ChunkEntry entry = container.entry(x, z).orElseThrow();
                try {
                    ChunkCodec.decode(container.read(x, z), world.dictionaries());
                    counts.ok++;
                } catch (StrataFormatException e) {
                    counts.bad++;
                    String where = label + " chunk (" + x + ", " + z + ")";
                    problems.add(where + ": " + Quarantine.message(e));
                    world.quarantine().readFailed(file, index, entry, where, e, false);
                }
            }
        }
        return counts;
    }
}
