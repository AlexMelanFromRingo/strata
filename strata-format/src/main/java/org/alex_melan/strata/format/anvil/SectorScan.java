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
 * Where the chunks of a region file are when its header proved to be damaged (ruling R24): every sector is tried as the
 * start of a chunk, and every {@code .mcc} file of the region, and what decodes belongs to the slot whose position the
 * data names. Paper does the same with chunk data; here nothing is written: neither the file nor its header changes.
 *
 * <p>Sectors that were freed keep their old data, so a file may hold several versions of one chunk, and older ones of
 * chunks that were deleted since. What an intact entry of the header says therefore counts more than what is found:
 *
 * <ul>
 *   <li><b>A listed slot whose place holds data that names it</b> keeps it, even if another copy claims to be newer.
 *   <li><b>A listed slot whose place is proven wrong</b> (the data names another chunk of the region, or the sectors
 *       belong to another slot whose data names that one) takes the version that was found: the one with the greatest
 *       {@code LastUpdate}; between equals one inside the file, then the last one. Entity data does not say when it was
 *       saved: several different versions are an error, because nothing tells the newest. If nothing is found, the slot
 *       is {@link #lost}, never absent. One exception: entity data that names another chunk, in sectors that no other
 *       slot claims, is used if the file holds nothing else for the slot; that is what a server does.
 *   <li><b>Any other listed slot that cannot be read</b> (the data does not decode, its {@code .mcc} file is missing or
 *       damaged, the compression is unknown, or several slots claim data that names none of them) is an error, as with
 *       an intact header: the header may well be right about the place, and any other copy older. That one was found is
 *       part of the message.
 *   <li>Data that names no position, or one outside the region (a file that was renamed), says nothing against the
 *       header.
 *   <li><b>A slot that is not listed</b>, but for which data is found, may have lost its entry, or the chunk was
 *       deleted: a server then empties the entry, writes the time next to it and leaves the data. Terrain is present in
 *       both cases: a chunk that comes back is better than one that is lost. Entities are present only if the header
 *       has no time for the slot, so that it never had an entry; else the {@link #warning} names it.
 * </ul>
 */
final class SectorScan {

    /** The place of a chunk; {@code length} is the length field of its stream (counting the version byte). */
    record Place(int sector, int length, int version, boolean external) {

        private int sectors() {
            return (int) (((long) length + Integer.BYTES + AnvilFormat.SECTOR_BYTES - 1) / AnvilFormat.SECTOR_BYTES);
        }
    }

    /** One version of a chunk; {@code raw} only for entity data, which has to be compared. */
    private record Version(Place place, long lastUpdate, byte @Nullable [] raw) {}

    private static final int SLOTS = AnvilFormat.SIDE * AnvilFormat.SIDE;
    private static final int NAMED = 20;

    /** The compressions tried for an {@code .mcc} file whose stub is not known, the usual one first. */
    private static final int[] EXTERNAL_VERSIONS = {
        AnvilFormat.VERSION_ZLIB, AnvilFormat.VERSION_GZIP, AnvilFormat.VERSION_LZ4, AnvilFormat.VERSION_NONE
    };

    private final AnvilRegionReader reader;
    private final StorageType type;
    private final RegionCoords region;
    /** Where the header leads to data that names the slot. */
    private final @Nullable Place[] own = new Place[SLOTS];
    /** The best version of each slot that was found anywhere else. */
    private final @Nullable Version[] versions = new Version[SLOTS];
    private final @Nullable Place[] places = new Place[SLOTS];
    private final @Nullable String[] lost = new String[SLOTS];
    /** Entity data was found in several versions. */
    private final boolean[] ambiguous = new boolean[SLOTS];
    /** For the warning: what became of the slots that the header does not simply lead to. */
    private final List<Integer> moved = new ArrayList<>();
    private final List<Integer> foreign = new ArrayList<>();
    private final List<Integer> unlisted = new ArrayList<>();
    private final List<Integer> deleted = new ArrayList<>();
    private final List<Integer> missing = new ArrayList<>();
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
                offer(slot, place, decoded, reader.headerSector(slot) == sector);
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
                    offer(slot, new Place(0, 1, version, true), decoded, known != null);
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

    /** The slot of the chunk that the data names; -1 if it names none, or one of another region. */
    private int slotOf(@Nullable ChunkIdentity identity) {
        if (identity == null || !RegionFileNames.regionOfChunk(identity.x(), identity.z()).equals(region)) {
            return -1;
        }
        return AnvilFormat.index(Math.floorMod(identity.x(), AnvilFormat.SIDE),
                Math.floorMod(identity.z(), AnvilFormat.SIDE));
    }

    private void offer(int slot, Place place, Decoded decoded, boolean fromHeader) {
        if (fromHeader) {
            own[slot] = place;
            return;
        }
        Version version = new Version(place, Objects.requireNonNull(decoded.identity()).lastUpdate(),
                type == StorageType.ENTITIES ? decoded.raw() : null);
        Version best = versions[slot];
        if (best == null) {
            versions[slot] = version;
        } else if (type == StorageType.ENTITIES) {
            ambiguous[slot] |= !Arrays.equals(best.raw(), version.raw());
        } else if (version.lastUpdate() > best.lastUpdate()
                || version.lastUpdate() == best.lastUpdate() && !version.place().external()) {
            versions[slot] = version;
        }
    }

    private void decide(FileChannel channel, String why) throws IOException {
        for (int slot = 0; slot < SLOTS; slot++) {
            if (reader.listed(slot)) {
                decideListed(channel, slot);
            }
        }
        for (int slot = 0; slot < SLOTS; slot++) {
            if (!reader.listed(slot) && versions[slot] != null) {
                decideUnlisted(slot, versions[slot]);
            }
        }
        warning = "The header of " + reader.file() + " is damaged (" + why + "); the chunks were located by reading the"
                + " whole file, which is not changed." + named(moved, " Read from another place than the header says"
                + " (the newest version in the file): ")
                + named(foreign, " Used although the data names another chunk, as a server does: ")
                + named(unlisted, " Found, but not listed in the header: ")
                + named(deleted, " Taken for deleted, because the header has a time but no place for them, although the"
                        + " file still holds data: ")
                + named(missing, " Not found, or damaged, so they cannot be read: ");
        Arrays.fill(versions, null);
    }

    private void decideListed(FileChannel channel, int slot) throws IOException {
        if (own[slot] != null) {
            places[slot] = own[slot];
            return;
        }
        boolean shared = reader.sharedWith(slot).length > 0;
        boolean wrong = Arrays.stream(reader.sharedWith(slot)).anyMatch(other -> own[other] != null);
        Version found = versions[slot];
        String problem;
        try {
            AnvilRegionReader.HeaderPlace place = reader.placeByHeader(channel, slot);
            ChunkIdentity identity = place.identity();
            int named = slotOf(identity);
            if (named == slot || named < 0 && !shared) {
                places[slot] = place.place();
                return;
            }
            if (named >= 0 && type == StorageType.ENTITIES && !shared && found == null) {
                places[slot] = place.place();
                foreign.add(slot);
                return;
            }
            wrong |= named >= 0;
            problem = named < 0 || identity == null ? reader.overlapProblem(slot)
                    : "the data that the region header leads to belongs to chunk [" + identity.x() + ", " + identity.z()
                            + "], not to the one in chunk " + AnvilRegionReader.slotName(slot) + " of " + reader.file();
        } catch (StrataFormatException e) {
            problem = e.getMessage();
        }
        if (found == null) {
            lose(slot, problem + "; the header of the region file is damaged, and no data of this chunk was found in"
                    + " the whole file");
        } else if (!wrong) {
            lose(slot, problem + "; another copy of this chunk, probably an older one, is "
                    + (found.place().external() ? "in its .mcc file" : "at sector " + found.place().sector()));
        } else if (ambiguous[slot]) {
            lose(slot, "the header leads to none of the several versions of the entities in chunk "
                    + AnvilRegionReader.slotName(slot) + " that " + reader.file() + " holds, and nothing tells which"
                    + " one is the newest");
        } else {
            places[slot] = found.place();
            moved.add(slot);
        }
    }

    private void decideUnlisted(int slot, Version found) {
        if (type == StorageType.ENTITIES && reader.headerTime(slot) != 0) {
            deleted.add(slot);
        } else if (ambiguous[slot]) {
            lose(slot, "the file " + reader.file() + " holds several versions of the entities in chunk "
                    + AnvilRegionReader.slotName(slot) + ", which its header does not list, and nothing tells which one"
                    + " is the newest");
        } else if (foreign.stream().noneMatch(other -> found.place().equals(places[other]))) {
            places[slot] = found.place();
            unlisted.add(slot);
        } // else the slot that the header lists for this data has it: twice would double every entity
    }

    private void lose(int slot, String why) {
        lost[slot] = why;
        missing.add(slot);
    }

    private static String named(List<Integer> slots, String what) {
        if (slots.isEmpty()) {
            return "";
        }
        return what + slots.size() + " chunk(s), " + slots.stream().limit(NAMED).map(AnvilRegionReader::slotName)
                .collect(Collectors.joining(", ")) + (slots.size() > NAMED ? ", ..." : "") + ".";
    }
}
