package org.alex_melan.strata.format.anvil;

import static java.nio.file.StandardOpenOption.READ;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;

/** Constants of the Anvil region file layout and the I/O helpers its reader and writer share. */
final class AnvilFormat {

    /** Chunks per region side. */
    static final int SIDE = 32;

    static final int SECTOR_BYTES = 4096;

    /** The header: 1024 sector entries ({@code sector << 8 | sectorCount}), then 1024 timestamps. */
    static final int HEADER_BYTES = 2 * SECTOR_BYTES;

    /** A chunk stream starts with its length (u32, counting the version byte) and the compression version (u8). */
    static final int CHUNK_HEADER_BYTES = 5;

    static final int VERSION_GZIP = 1;
    static final int VERSION_ZLIB = 2;
    static final int VERSION_NONE = 3;
    static final int VERSION_LZ4 = 4;
    static final int VERSION_CUSTOM = 127;

    /** Set on the version byte when the stream is in a {@code c.<x>.<z>.mcc} file instead of the sectors. */
    static final int EXTERNAL_FLAG = 128;

    /** A chunk that needs this many sectors or more goes to an external file (vanilla's rule). */
    static final int EXTERNAL_SECTOR_THRESHOLD = 256;

    /** The sector number has 24 bits in a header entry. */
    static final int MAX_SECTOR = 0xFFFFFF;

    private AnvilFormat() {}

    /** Index of a chunk in the header tables. */
    static int index(int localX, int localZ) {
        if (localX < 0 || localX >= SIDE || localZ < 0 || localZ >= SIDE) {
            throw new IllegalArgumentException(
                    "local chunk coordinates must be in 0..31, got (" + localX + ", " + localZ + ")");
        }
        return localZ * SIDE + localX;
    }

    /** Reads until {@code dst} is full; returns false (with {@code dst} partly filled) if the file ends first. */
    static boolean readFully(FileChannel ch, ByteBuffer dst, long position) throws IOException {
        long pos = position;
        while (dst.hasRemaining()) {
            int n = ch.read(dst, pos);
            if (n < 0) {
                return false;
            }
            pos += n;
        }
        return true;
    }

    static void writeFully(FileChannel ch, ByteBuffer src, long position) throws IOException {
        long pos = position;
        while (src.hasRemaining()) {
            pos += ch.write(src, pos);
        }
    }

    /** Makes a rename or new file in the directory of {@code file} durable; best effort (not possible everywhere). */
    static void syncDirectory(Path file) {
        Path dir = file.toAbsolutePath().getParent();
        if (dir == null) {
            return;
        }
        try (FileChannel d = FileChannel.open(dir, READ)) {
            d.force(true);
        } catch (IOException | UnsupportedOperationException e) {
            // Not supported on this platform; the file data itself is already forced.
        }
    }
}
