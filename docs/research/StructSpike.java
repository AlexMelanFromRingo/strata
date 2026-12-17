import com.github.luben.zstd.Zstd;
import net.jpountz.lz4.LZ4BlockInputStream;
import net.minecraft.nbt.*;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;

/** Spike: structure-aware split of chunk NBT into streams vs plain zstd. Throwaway. */
public class StructSpike {
    static int lvl = 19;

    public static void main(String[] a) throws Exception {
        Path dir = Path.of(a[0]);
        List<Path> files;
        try (var s = Files.list(dir)) { files = s.filter(p -> p.toString().endsWith(".mca")).sorted().toList(); }
        long tSolid = 0, tSplitSolid = 0, tSplitLocalSolid = 0, tRaw = 0;
        long[] streamTot = new long[6];
        String[] sn = {"blocks(global ids u16)", "blocks(local idx u8)", "palettes", "biomes", "rest NBT", "pal-table"};
        for (Path f : files) {
            byte[] all = Files.readAllBytes(f);
            ByteBuffer b = ByteBuffer.wrap(all);
            ByteArrayOutputStream solid = new ByteArrayOutputStream();
            // streams
            var blocksG = new ByteArrayOutputStream(); var blocksL = new ByteArrayOutputStream();
            var palsBuf = new ByteArrayOutputStream();
            var bio = new ByteArrayOutputStream(); var rest = new ByteArrayOutputStream();
            Map<String, Integer> gpal = new LinkedHashMap<>();
            var palTable = new ByteArrayOutputStream();
            for (int i = 0; i < 1024; i++) {
                int off = b.getInt(i * 4);
                if (off == 0) continue;
                int sec = off >>> 8;
                int len = b.getInt(sec * 4096);
                byte ver = b.get(sec * 4096 + 4);
                InputStream in = new ByteArrayInputStream(all, sec * 4096 + 5, len - 1);
                in = switch (ver) { case 2 -> new InflaterInputStream(in); case 3 -> in; case 4 -> new LZ4BlockInputStream(in); case 1 -> new GZIPInputStream(in); default -> throw new IOException(); };
                byte[] raw = in.readAllBytes();
                tRaw += raw.length;
                solid.write(raw);
                CompoundTag t = NbtIo.read(new DataInputStream(new ByteArrayInputStream(raw)), NbtAccounter.unlimitedHeap());
                // drop derivable
                t.remove("xPos"); t.remove("zPos"); t.remove("DataVersion");
                ListTag secs = t.getListOrEmpty("sections");
                for (Tag st : secs) {
                    CompoundTag sc = (CompoundTag) st;
                    CompoundTag bs = sc.getCompoundOrEmpty("block_states");
                    ListTag pl = bs.getListOrEmpty("palette");
                    int[] map = new int[pl.size()];
                    writeVar(palsBuf, pl.size());
                    for (int k = 0; k < pl.size(); k++) {
                        String key = pl.get(k).toString();
                        Integer id = gpal.get(key);
                        if (id == null) { id = gpal.size(); gpal.put(key, id); palTable.write(ser(pl.get(k))); }
                        map[k] = id; writeVar(palsBuf, id);
                    }
                    long[] data = bs.getLongArray("data").orElse(null);
                    if (data != null && pl.size() > 1) {
                        int[] idx = unpack(data, 4096, pl.size());
                        for (int v : idx) { int g = map[v]; blocksG.write(g >>> 8); blocksG.write(g); }
                        for (int v : idx) blocksL.write(v);
                    }
                    sc.remove("block_states");
                    CompoundTag bi = sc.getCompoundOrEmpty("biomes");
                    ListTag bp = bi.getListOrEmpty("palette");
                    writeVar(bio, bp.size());
                    for (Tag x : bp) {
                        String key = x.toString();
                        Integer id = gpal.get(key);
                        if (id == null) { id = gpal.size(); gpal.put(key, id); palTable.write(ser(x)); }
                        writeVar(bio, id);
                    }
                    long[] bd = bi.getLongArray("data").orElse(null);
                    if (bd != null && bp.size() > 1) for (int v : unpack(bd, 64, bp.size())) bio.write(v);
                    sc.remove("biomes");
                }
                rest.write(ser(t));
            }
            byte[][] streams = {blocksG.toByteArray(), blocksL.toByteArray(), palsBuf.toByteArray(), bio.toByteArray(), rest.toByteArray(), palTable.toByteArray()};
            long sz = 0, szL = 0;
            for (int k = 0; k < streams.length; k++) {
                int c = streams[k].length == 0 ? 0 : Zstd.compress(streams[k], lvl).length;
                streamTot[k] += c;
                if (k != 1) sz += c;
                if (k != 0) szL += c;
            }
            tSplitSolid += sz; tSplitLocalSolid += szL;
            tSolid += Zstd.compress(solid.toByteArray(), lvl).length;
        }
        System.out.printf("raw NBT                       %,12d%n", tRaw);
        System.out.printf("solid zstd-%d (Linear-like)   %,12d%n", lvl, tSolid);
        System.out.printf("split streams, global u16    %,12d  (%.2fx better than solid)%n", tSplitSolid, (double) tSolid / tSplitSolid);
        System.out.printf("split streams, local u8      %,12d  (%.2fx better than solid)%n", tSplitLocalSolid, (double) tSolid / tSplitLocalSolid);
        for (int k = 0; k < sn.length; k++) System.out.printf("   %-24s %,12d%n", sn[k], streamTot[k]);
    }

    static OutputStream getOut(DataOutputStream d) throws Exception { var f = FilterOutputStream.class.getDeclaredField("out"); f.setAccessible(true); return (OutputStream) f.get(d); }
    static byte[] ser(Tag t) throws IOException { var bo = new ByteArrayOutputStream(); NbtIo.writeAnyTag(t, new DataOutputStream(bo)); return bo.toByteArray(); }
    static void writeVar(OutputStream o, int v) throws IOException { while ((v & ~0x7F) != 0) { o.write((v & 0x7F) | 0x80); v >>>= 7; } o.write(v); }
    static int[] unpack(long[] data, int n, int palSize) {
        int bits = -1;
        for (int bb = 1; bb <= 32; bb++) { int per = 64 / bb; if ((n + per - 1) / per == data.length && (1 << bb) >= palSize) { bits = bb; break; } }
        if (bits < 0) throw new IllegalStateException("bits? len=" + data.length + " pal=" + palSize);
        int per = 64 / bits; long mask = (1L << bits) - 1; int[] r = new int[n];
        for (int i = 0; i < n; i++) r[i] = (int) ((data[i / per] >>> ((i % per) * bits)) & mask);
        return r;
    }
}
