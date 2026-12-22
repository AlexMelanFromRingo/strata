package org.alex_melan.strata.format.anvil;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;
import org.alex_melan.strata.format.StorageType;
import org.alex_melan.strata.format.StrataFormatException;
import org.jspecify.annotations.Nullable;

/**
 * Where the chunks of a region file are when its header cannot be trusted (ruling R24): every sector is tried as the
 * start of a chunk, and every {@code .mcc} file of the region, and what decodes belongs to the slot whose position the
 * data names. This is what Paper does with a damaged header of chunk data, except that nothing is written: neither the
 * file nor its header changes.
 *
 * <p>A file may hold several versions of one chunk, because sectors that were freed keep their old data. The one with
 * the greatest {@code LastUpdate} counts; between equals the one the header points to, then one inside the file, then
 * the last one. Entity data does not say when it was saved: there the header's one counts, and if it points to none of
 * several different versions, the chunk is an error, because nothing tells the newest.
 *
 * <p>A slot that the header lists stays present whatever happens: if no data of its chunk is found, it is {@link
 * #lost}, never absent. Data that names no position, or one outside the region (a file that was renamed), stays where
 * the header has it, unless other slots claim the same sectors.
 */
final class SectorScan {

    /** The place of a chunk; {@code length} is the length field of its stream (counting the version byte). */
    record Place(int sector, int length, int version, boolean external) {

        private int sectors() {
            return (int) (((long) length + Integer.BYTES + AnvilFormat.SECTOR_BYTES - 1) / AnvilFormat.SECTOR_BYTES);
        }
    }

    /** One version of a chunk; {@code raw} only for entity data, which has to be compared. */
    private record Version(Place place, long lastUpdate, boolean fromHeader, byte @Nullable [] raw) {}

    private static final int SLOTS = AnvilFormat.SIDE * AnvilFormat.SIDE;
    private static final int NAMED = 20;

    /** The compressions tried for an {@code .mcc} file whose stub is not known, the usual one first. */
    private static final int[] EXTERNAL_VERSIONS = {
        AnvilFormat.VERSION_ZLIB, AnvilFormat.VERSION_GZIP, AnvilFormat.VERSION_LZ4, AnvilFormat.VERSION_NONE
    };

    private final AnvilRegionReader reader;
    private final StorageType type;
    private final RegionCoords region;
    private final Version[] versions = new Version[SLOTS];
    private final @Nullable Place[] places = new Place[SLOTS];
    private final @Nullable String[] lost = new String[SLOTS];
    private final boolean[] ambiguous = new boolean[SLOTS];
    private String warning = "";

    private SectorScan(AnvilRegionReader reader, StorageType type, RegionCoords region) {
        this.reader = reader;
        this.type = type;
        this.region = region;
    }

    /**
     * Reads the whole file and the {@code .mcc} files of its region.
     *
     * @param why what showed that the header is damaged
     * @throws IOException on an I/O failure; damaged data only means that there is no chunk
     */
    static SectorScan of(AnvilRegionReader reader, StorageType type, RegionCoords region, FileChannel channel,
            String why) throws IOException {
        SectorScan scan = new SectorScan(reader, type, region);
        scan.scanSectors(channel);
        scan.scanExternalFiles(channel);
        scan.decide(channel, why);
        return scan;
    }

    boolean has(int index) {
        return places[index] != null || lost[index] != null;
    }

    /** Where the chunk is; null if it is lost or does not exist. */
    @Nullable Place place(int index) {
        return places[index];
    }

    /** Why a chunk that the header lists cannot be read; null if it can, or does not exist. */
    @Nullable String lost(int index) {
        return lost[index];
    }

    String warning() {
        return warning;
    }

    private void scanSectors(FileChannel channel) throws IOException {
        long size = channel.size();
        long sectors = Math.min(AnvilFormat.SECTOR_NUMBERS, (size + AnvilFormat.SECTOR_BYTES - 1)
                / AnvilFormat.SECTOR_BYTES);
        ByteBuffer head = ByteBuffer.allocate(AnvilFormat.CHUNK_HEADER_BYTES);
        for (int sector = 2; sector < sectors; sector++) {
            long start = (long) sector * AnvilFormat.SECTOR_BYTES;
            head.clear();
            if (!AnvilFormat.readFully(channel, head, start)) {
                return; // the file ends inside the head
            }
            Place place = new Place(sector, head.getInt(0), head.get(4) & 0xFF, false);
            boolean compressed = place.version() >= AnvilFormat.VERSION_GZIP
                    && place.version() <= AnvilFormat.VERSION_LZ4;
            if (!compressed || place.length() < 1 || place.length() - 1 > reader.maxChunkBytes()
                    || start + Integer.BYTES + place.length() > size) {
                continue; // not the start of a chunk; the stub of an external chunk says nothing that its file does not
            }
            byte[] stream = new byte[place.length() - 1];
            if (!AnvilFormat.readFully(channel, ByteBuffer.wrap(stream), start + AnvilFormat.CHUNK_HEADER_BYTES)) {
                continue;
            }
            Decoded decoded = decode(place.version(), stream);
            if (decoded == null) {
                continue;
            }
            int slot = slotOf(decoded.identity());
            if (slot >= 0) {
                offer(slot, version(place, decoded, reader.headerSector(slot) == sector));
            }
            sector += place.sectors() - 1;
        }
    }

    private void scanExternalFiles(FileChannel channel) throws IOException {
        List<Path> files;
        try {
            files = AnvilRegionReader.externalFiles(reader.file());
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
        for (Path file : files) {
            RegionCoords chunk =
                    RegionFileNames.parseExternalChunkName(String.valueOf(file.getFileName())).orElseThrow();
            int slot = AnvilFormat.index(Math.floorMod(chunk.x(), AnvilFormat.SIDE),
                    Math.floorMod(chunk.z(), AnvilFormat.SIDE));
            byte[] stream;
            try {
                if (Files.size(file) > reader.maxChunkBytes()) {
                    continue;
                }
                stream = Files.readAllBytes(file);
            } catch (NoSuchFileException gone) {
                continue;
            }
            Integer known = reader.externalVersion(channel, slot);
            for (int version : EXTERNAL_VERSIONS) {
                if (known != null && known != version) {
                    continue;
                }
                Decoded decoded = decode(version, stream);
                if (decoded == null) {
                    continue;
                }
                if (slotOf(decoded.identity()) == slot) {
                    offer(slot, version(new Place(0, 1, version, true), decoded, known != null));
                }
                break;
            }
        }
    }

    private record Decoded(byte[] raw, @Nullable ChunkIdentity identity) {}

    /** Null if the bytes, which are in memory already, are not a chunk with this compression. */
    private @Nullable Decoded decode(int version, byte[] stream) {
        try {
            byte[] raw = ChunkStreams.decompress(version, stream, reader.maxChunkBytes());
            return new Decoded(raw, ChunkIdentity.of(type, raw));
        } catch (IOException e) {
            return null;
        }
    }

    private Version version(Place place, Decoded decoded, boolean fromHeader) {
        ChunkIdentity identity = Objects.requireNonNull(decoded.identity());
        return new Version(place, identity.lastUpdate(), fromHeader,
                type == StorageType.ENTITIES ? decoded.raw() : null);
    }

    /** The slot of the chunk that the data names; -1 if it names none, or one of another region. */
    private int slotOf(@Nullable ChunkIdentity identity) {
        if (identity == null || !RegionFileNames.regionOfChunk(identity.x(), identity.z()).equals(region)) {
            return -1;
        }
        return AnvilFormat.index(Math.floorMod(identity.x(), AnvilFormat.SIDE),
                Math.floorMod(identity.z(), AnvilFormat.SIDE));
    }

    private void offer(int slot, Version version) {
        Version best = versions[slot];
        if (best == null) {
            versions[slot] = version;
        } else if (type == StorageType.ENTITIES) {
            if (version.fromHeader()) {
                versions[slot] = version;
                ambiguous[slot] = false;
            } else if (!best.fromHeader() && !Arrays.equals(best.raw(), version.raw())) {
                ambiguous[slot] = true;
            }
        } else if (version.lastUpdate() > best.lastUpdate()
                || version.lastUpdate() == best.lastUpdate()
                        && (version.fromHeader() || !best.fromHeader() && !version.place().external())) {
            versions[slot] = version;
        }
    }

    private void decide(FileChannel channel, String why) throws IOException {
        List<Integer> moved = new ArrayList<>();
        List<Integer> unlisted = new ArrayList<>();
        List<Integer> missing = new ArrayList<>();
        for (int slot = 0; slot < SLOTS; slot++) {
            boolean listed = reader.listed(slot);
            Version version = versions[slot];
            versions[slot] = null;
            if (ambiguous[slot]) {
                lost[slot] = "the header leads to none of the several versions of the entities in chunk "
                        + AnvilRegionReader.slotName(slot) + " that " + reader.file() + " holds, and nothing tells"
                        + " which one is the newest";
                missing.add(slot);
            } else if (version != null) {
                places[slot] = version.place();
                if (!listed) {
                    unlisted.add(slot);
                } else if (!version.fromHeader()) {
                    moved.add(slot);
                }
            } else if (listed) {
                try {
                    places[slot] = reader.placeByHeader(channel, slot);
                } catch (StrataFormatException e) {
                    lost[slot] = e.getMessage() + "; the header of the region file is damaged, and no data of this"
                            + " chunk was found in the whole file";
                    missing.add(slot);
                }
            }
        }
        warning = "The header of " + reader.file() + " is damaged (" + why + "); the chunks were located by reading the"
                + " whole file, which is not changed." + named(moved, " Read from another place than the header says"
                + " (the newest intact version in the file): ")
                + named(unlisted, " Found, but not listed in the header: ")
                + named(missing, " Not found, so they cannot be read: ");
    }

    private static String named(List<Integer> slots, String what) {
        if (slots.isEmpty()) {
            return "";
        }
        return what + slots.size() + " chunk(s), " + slots.stream().limit(NAMED).map(AnvilRegionReader::slotName)
                .collect(Collectors.joining(", ")) + (slots.size() > NAMED ? ", ..." : "") + ".";
    }
}
