package org.alex_melan.strata.cli;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.alex_melan.strata.cli.WorldScanner.StorageDir;
import org.alex_melan.strata.format.FolderSync;
import org.alex_melan.strata.format.StorageType;
import org.alex_melan.strata.format.StrataFormatException;
import org.alex_melan.strata.format.anvil.ChunkIdentity;
import org.alex_melan.strata.format.codec.ChunkCodec;
import org.alex_melan.strata.format.codec.EncodedChunk;
import org.alex_melan.strata.format.container.ChunkEntry;
import org.alex_melan.strata.format.container.RecordImage;
import org.alex_melan.strata.format.container.RegionContainer;

/**
 * A chunk record in {@code <world>/strata/quarantine/}, proven to be readable and to belong where it says.
 *
 * <p>The plugin puts the stored data of a chunk that it could not read there before the server replaces it:
 * {@code <type>-r.<x>.<z>-<slot>-<epoch seconds>[-n].rec} is the raw record, and the {@code .txt} of the same name says
 * among other things which region file it was in ({@code file: <path>}) and when it had been written.
 *
 * @param file the {@code .rec} file
 * @param strata the region file that the record belongs to; not necessarily there
 * @param index {@code localZ * 32 + localX}
 * @param timestamp when the chunk was written, epoch seconds; 0 if nothing says so any more
 */
record QuarantinedRecord(
        Path file, StorageDir storage, Path strata, int x, int z, int index, int timestamp, EncodedChunk chunk) {

    static final int RECORD_HEADER_BYTES = 32;

    private static final Pattern NAME =
            Pattern.compile("(region|entities|poi)-r\\.(-?\\d{1,9})\\.(-?\\d{1,9})-(\\d{1,4})-\\d+(-\\d+)?\\.rec");
    private static final Pattern FILE_LINE = Pattern.compile("(?m)^file: (.+)$");
    private static final Pattern WRITTEN_AT = Pattern.compile("(?m)^codec: .*, written at: (\\S+)$");

    static Path folder(WorldContext ctx) {
        return ctx.root().resolve("strata").resolve("quarantine");
    }

    /** Every {@code .rec} file in the world's quarantine, by name. */
    static List<Path> list(WorldContext ctx) throws IOException {
        List<Path> records = new ArrayList<>();
        if (!Disk.isFolder(folder(ctx))) {
            return records;
        }
        try (DirectoryStream<Path> files = Files.newDirectoryStream(folder(ctx), "*.rec")) {
            files.forEach(records::add);
        } catch (DirectoryIteratorException e) {
            throw e.getCause();
        }
        records.sort(null);
        return records;
    }

    /**
     * Reads a record, decodes it and checks that name, description, record and chunk agree on where it belongs.
     *
     * @throws IOException if it cannot be read, decoded or placed; the message says why
     */
    static QuarantinedRecord read(WorldContext ctx, Path file) throws IOException {
        Matcher name = NAME.matcher(String.valueOf(file.getFileName()));
        if (!name.matches()) {
            throw new StrataFormatException("its name is not <type>-r.<x>.<z>-<chunk>-<time>.rec");
        }
        StorageType type = StorageType.fromDirName(name.group(1)).orElseThrow();
        int x = Integer.parseInt(name.group(2));
        int z = Integer.parseInt(name.group(3));
        int index = Integer.parseInt(name.group(4));

        Path description = description(file);
        if (!Disk.isFile(description)) {
            throw new StrataFormatException(description.getFileName() + ", which names the region file it was in, is"
                    + " missing");
        }
        String text = new String(Files.readAllBytes(description), StandardCharsets.UTF_8);
        Matcher origin = FILE_LINE.matcher(text);
        if (!origin.find()) {
            throw new StrataFormatException(description.getFileName() + " names no region file");
        }
        StorageDir storage = storageDir(ctx, origin.group(1).strip().replace('\\', '/'), type, x, z);

        RecordImage image = RecordImage.parse(Files.readAllBytes(file));
        if (image.verified() && image.index() != index || index >= 1024) {
            throw new StrataFormatException("its name says " + Text.chunk(index) + ", the record "
                    + Text.chunk(image.index()));
        }
        requirePosition(type, ChunkCodec.decode(image.chunk(), ctx.dictionaries()), x * 32 + (index & 31),
                z * 32 + (index >> 5));
        return new QuarantinedRecord(file, storage, storage.dir().resolve(RegionContainer.fileName(x, z)), x, z, index,
                image.verified() ? image.timestamp() : writtenAt(text), image.chunk());
    }

    /** Chunk and entity data names its position; POI data does not. */
    private static void requirePosition(StorageType type, byte[] raw, int chunkX, int chunkZ)
            throws StrataFormatException {
        ChunkIdentity identity = ChunkIdentity.of(type, raw);
        if (identity != null && (identity.x() != chunkX || identity.z() != chunkZ)) {
            throw new StrataFormatException("it holds chunk (" + identity.x() + ", " + identity.z() + ") of the world,"
                    + " not (" + chunkX + ", " + chunkZ + ") as its name says");
        }
    }

    /**
     * The storage folder of this world that the described region file was in. The world may have been moved or renamed
     * since, but a record never goes to another dimension: what counts is the path below the world folder.
     */
    private static StorageDir storageDir(WorldContext ctx, String origin, StorageType type, int x, int z)
            throws StrataFormatException {
        if (!origin.endsWith("/" + type.dirName() + "/" + RegionContainer.fileName(x, z))) {
            throw new StrataFormatException("its name does not fit the region file it was in: " + origin);
        }
        String folder = folderInWorld(ctx, origin);
        for (StorageDir storage : ctx.storageDirs()) {
            if (ctx.label(storage.dir()).equals(folder)) {
                return storage;
            }
        }
        throw new StrataFormatException("the world has no folder " + folder + ", where its region file was");
    }

    private static String folderInWorld(WorldContext ctx, String origin) {
        try {
            Path file = Path.of(origin).normalize();
            if (file.startsWith(ctx.root())) {
                return ctx.label(file.resolveSibling(""));
            }
        } catch (InvalidPathException e) {
            // written on another system
        }
        List<String> parts = Arrays.asList(origin.split("/"));
        int last = parts.size() - 1; // the file itself
        int dimensions = parts.subList(0, last).lastIndexOf("dimensions");
        if (dimensions >= 0) {
            return String.join("/", parts.subList(dimensions, last));
        }
        boolean legacyDimension = last >= 2 && parts.get(last - 2).toUpperCase(Locale.ROOT).startsWith("DIM");
        return String.join("/", parts.subList(legacyDimension ? last - 2 : last - 1, last));
    }

    private static int writtenAt(String text) {
        Matcher written = WRITTEN_AT.matcher(text);
        try {
            return written.find() ? (int) Instant.parse(written.group(1)).getEpochSecond() : 0;
        } catch (DateTimeException e) {
            return 0; // "unknown"
        }
    }

    private static Path description(Path rec) {
        return rec.resolveSibling(String.valueOf(rec.getFileName()).replaceFirst("\\.rec$", ".txt"));
    }

    /**
     * Copies what a slot of a region file holds now, readable or not, to the quarantine in the same form, forced to
     * disk, before a record is restored over it.
     *
     * @return the {@code .rec} file
     */
    static Path save(WorldContext ctx, QuarantinedRecord over, ChunkEntry current, Disk.FileSync sync)
            throws IOException {
        byte[] image = new byte[RECORD_HEADER_BYTES + current.bodyLength()];
        try (FileChannel channel = FileChannel.open(over.strata(), StandardOpenOption.READ)) {
            ByteBuffer buffer = ByteBuffer.wrap(image);
            while (buffer.hasRemaining()) {
                if (channel.read(buffer, current.offset() + buffer.position()) < 0) {
                    throw new IOException("the region file ends inside the record that would be replaced");
                }
            }
        }
        String text = """
                Strata quarantine: 'strata-cli restore-quarantine' kept what the chunk held before it restored %s.
                file: %s
                storage: %s
                chunk: local (%d, %d) in region r.%d.%d, index %d
                codec: %s, written at: %s
                """.formatted(over.file().getFileName(), over.strata().toAbsolutePath(),
                over.storage().type().dirName(), over.index() & 31, over.index() >> 5, over.x(), over.z(),
                over.index(), current.corrupted() ? "unknown (corrupted record)" : String.valueOf(current.codec()),
                time(current.timestamp()));
        Path folder = folder(ctx);
        String base = over.storage().type().dirName() + "-r." + over.x() + "." + over.z() + "-" + over.index() + "-"
                + Instant.now().getEpochSecond();
        Path rec = folder.resolve(base + ".rec");
        for (int n = 2; Files.exists(rec) || Files.exists(description(rec)); n++) {
            rec = folder.resolve(base + "-" + n + ".rec");
        }
        try {
            Files.write(rec, image, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            sync.force(rec);
            Files.writeString(description(rec), text, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            sync.force(description(rec));
            FolderSync.force(folder);
        } catch (Throwable t) {
            Disk.deleteQuietly(rec, t);
            Disk.deleteQuietly(description(rec), t);
            throw t;
        }
        return rec;
    }

    /** A timestamp for people and for {@link #writtenAt}. */
    static String time(int epochSeconds) {
        return epochSeconds == 0 ? "unknown" : Instant.ofEpochSecond(Integer.toUnsignedLong(epochSeconds)).toString();
    }
}
