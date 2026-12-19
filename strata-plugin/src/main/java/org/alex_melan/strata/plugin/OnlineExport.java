package org.alex_melan.strata.plugin;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import org.alex_melan.strata.format.StorageType;
import org.alex_melan.strata.format.anvil.AnvilRegionWriter;
import org.alex_melan.strata.format.anvil.RegionFileNames;
import org.jspecify.annotations.Nullable;

/**
 * {@code /strata export <world> <type> <x> <z>}: writes one region, as the server currently sees it, to a vanilla
 * {@code .mca} under {@code <world>/strata/export/<storage folder relative to the world>/} while the server runs.
 *
 * <p>The region is read through the same {@link RegionBridge} the server uses ({@link WorldBackend#acquire}; if the
 * server does not have the region open, the registry opens the one shared instance), never through a second writable
 * container. Chunks are what the server would load: the Strata record, else (lazy mode) the {@code .mca} chunk;
 * deleted chunks are left out. Any chunk that cannot be read fails the whole export and the writer is aborted, so no
 * partial file appears; an existing export is never replaced.
 */
final class OnlineExport {

    /**
     * @param mca the file written, or null if the region holds no chunk (nothing is written then)
     * @param chunks the number of chunks written
     */
    record Result(@Nullable Path mca, int chunks) {}

    private OnlineExport() {}

    /** One export at a time: two exports of one region would share the writer's temporary file. */
    private static final Object LOCK = new Object();

    static Result export(WorldBackend world, Path storageDir, StorageType type, int regionX, int regionZ)
            throws IOException {
        synchronized (LOCK) {
            return exportNow(world, storageDir, type, regionX, regionZ);
        }
    }

    private static Result exportNow(WorldBackend world, Path storageDir, StorageType type, int regionX, int regionZ)
            throws IOException {
        Path dir = storageDir.toAbsolutePath().normalize();
        Path relative = dir.startsWith(world.root()) ? world.root().relativize(dir) : Path.of(type.dirName());
        Path exportDir = world.root().resolve("strata").resolve("export").resolve(relative);
        Path target = exportDir.resolve(RegionFileNames.name(regionX, regionZ, "mca"));
        if (Files.exists(target)) {
            throw new IOException(target + " already exists; move it away to export the region again");
        }
        // Sync: if the server opens this region while we hold it, it gets this instance and its setting.
        RegionBridge bridge = world.acquire(type, dir, regionX, regionZ, true);
        try {
            int[] slots = slotsWithData(bridge);
            if (slots.length == 0) {
                return new Result(null, 0);
            }
            Files.createDirectories(exportDir);
            AnvilRegionWriter writer = AnvilRegionWriter.create(target);
            int written = 0;
            try {
                for (int index : slots) {
                    RegionBridge.StoredChunk chunk = bridge.read(index % 32, index / 32);
                    if (chunk != null) {
                        writer.write(index % 32, index / 32, chunk.nbt(), chunk.timestamp());
                        written++;
                    }
                }
                if (written == 0) {
                    writer.abort();
                    return new Result(null, 0);
                }
                writer.close();
            } catch (Throwable t) {
                writer.abort(); // close() would commit the chunks written so far
                throw t;
            }
            return new Result(target, written);
        } finally {
            world.release(bridge);
        }
    }

    /** Every slot the server would find a chunk in (reading each is what tells a tombstone from data). */
    private static int[] slotsWithData(RegionBridge bridge) {
        int count = 0;
        int[] slots = new int[32 * 32];
        for (int index = 0; index < slots.length; index++) {
            if (bridge.has(index % 32, index / 32)) {
                slots[count++] = index;
            }
        }
        return Arrays.copyOf(slots, count);
    }
}
