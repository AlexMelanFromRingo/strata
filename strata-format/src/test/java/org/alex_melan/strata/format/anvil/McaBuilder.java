package org.alex_melan.strata.format.anvil;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.GZIPOutputStream;
import net.jpountz.lz4.LZ4BlockOutputStream;

/**
 * Hand-builds {@code .mca} files for tests, independently of {@link AnvilRegionWriter}, so that the reader is tested
 * against bytes laid out the way vanilla lays them out, including broken ones.
 */
final class McaBuilder {

    static final int SECTOR = 4096;

    private final int[] offsets = new int[1024];
    private final int[] timestamps = new int[1024];
    private final ByteArrayOutputStream body = new ByteArrayOutputStream();
    private int nextSector = 2;

    /** A chunk whose stream (already compressed with {@code version}'s algorithm) is stored in the sectors. */
    McaBuilder chunk(int localX, int localZ, int version, byte[] stream, int timestamp) {
        ByteBuffer b = ByteBuffer.allocate(5 + stream.length);
        b.putInt(stream.length + 1).put((byte) version).put(stream);
        return rawSectors(localX, localZ, b.array(), timestamp);
    }

    /** Arbitrary bytes at the start of freshly allocated sectors (padded to whole sectors). */
    McaBuilder rawSectors(int localX, int localZ, byte[] bytes, int timestamp) {
        int sectors = Math.max(1, (bytes.length + SECTOR - 1) / SECTOR);
        int index = localZ * 32 + localX;
        offsets[index] = nextSector << 8 | sectors;
        timestamps[index] = timestamp;
        body.writeBytes(bytes);
        body.writeBytes(new byte[sectors * SECTOR - bytes.length]);
        nextSector += sectors;
        return this;
    }

    /** Sets a header entry to anything, whether or not there is data behind it. */
    McaBuilder headerEntry(int localX, int localZ, int sector, int sectorCount, int timestamp) {
        int index = localZ * 32 + localX;
        offsets[index] = sector << 8 | sectorCount;
        timestamps[index] = timestamp;
        return this;
    }

    byte[] bytes() {
        ByteBuffer header = ByteBuffer.allocate(2 * SECTOR);
        for (int o : offsets) {
            header.putInt(o);
        }
        for (int t : timestamps) {
            header.putInt(t);
        }
        byte[] data = body.toByteArray();
        byte[] all = new byte[header.capacity() + data.length];
        System.arraycopy(header.array(), 0, all, 0, header.capacity());
        System.arraycopy(data, 0, all, header.capacity(), data.length);
        return all;
    }

    Path writeTo(Path mca) throws IOException {
        Files.write(mca, bytes());
        return mca;
    }

    static byte[] zlib(byte[] raw) throws IOException {
        return compress(raw, DeflaterOutputStream::new);
    }

    static byte[] gzip(byte[] raw) throws IOException {
        return compress(raw, GZIPOutputStream::new);
    }

    static byte[] lz4(byte[] raw) throws IOException {
        return compress(raw, LZ4BlockOutputStream::new);
    }

    private interface Wrapper {
        OutputStream wrap(OutputStream out) throws IOException;
    }

    private static byte[] compress(byte[] raw, Wrapper wrapper) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (OutputStream o = wrapper.wrap(out)) {
            o.write(raw);
        }
        return out.toByteArray();
    }
}
