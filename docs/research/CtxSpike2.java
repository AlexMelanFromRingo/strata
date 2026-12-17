import com.github.luben.zstd.Zstd;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import net.jpountz.lz4.LZ4BlockInputStream;
import net.minecraft.nbt.*;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;

/**
 * Spike 2: can a context model keep its edge with per-CHUNK random access?
 * Train static counts on even regions, test on odd regions. Stable ids = one global map of blockstate keys.
 * Modes on the test set:
 *   zstdChunk   : zstd-19 of the chunk's local-u8 block indices, per chunk (random access)
 *   zstdRegion  : same, solid per region
 *   cmRegion    : adaptive ctx model reset per region, no prior
 *   cmChunkPrior: adaptive ctx model reset per CHUNK, blended with trained static prior (random access)
 */
public class CtxSpike2 {
    static Map<String, Integer> gid = new HashMap<>();
    static Long2IntOpenHashMap s3 = new Long2IntOpenHashMap(), sn3 = new Long2IntOpenHashMap(), s1 = new Long2IntOpenHashMap(), sn1 = new Long2IntOpenHashMap();

    record Sec(int[] g, int pal, byte[] localU8) {}

    public static void main(String[] a) throws Exception {
        Path dir = Path.of(a[0]);
        List<Path> files;
        try (var s = Files.list(dir)) { files = s.filter(p -> p.toString().endsWith(".mca")).sorted().toList(); }
        // train
        for (int r = 0; r < files.size(); r += 2) for (List<Sec> ch : readChunks(files.get(r))) model(ch, s3, sn3, s1, sn1, null, 0, true);
        double cmRegion = 0, cmChunk = 0; long zChunk = 0, zRegion = 0;
        for (int r = 1; r < files.size(); r += 2) {
            List<List<Sec>> chunks = readChunks(files.get(r));
            Long2IntOpenHashMap a3 = new Long2IntOpenHashMap(), an3 = new Long2IntOpenHashMap(), a1 = new Long2IntOpenHashMap(), an1 = new Long2IntOpenHashMap();
            ByteArrayOutputStream reg = new ByteArrayOutputStream();
            for (List<Sec> ch : chunks) {
                cmRegion += model(ch, a3, an3, a1, an1, null, 0, true);
                cmChunk += model(ch, new Long2IntOpenHashMap(), new Long2IntOpenHashMap(), new Long2IntOpenHashMap(), new Long2IntOpenHashMap(), s3, 1, true);
                ByteArrayOutputStream c = new ByteArrayOutputStream();
                for (Sec s : ch) if (s.localU8 != null) c.write(s.localU8);
                byte[] cb = c.toByteArray();
                if (cb.length > 0) zChunk += Zstd.compress(cb, 19).length;
                reg.write(cb);
            }
            zRegion += Zstd.compress(reg.toByteArray(), 19).length;
        }
        System.out.printf("test set (odd regions), block indices only:%n");
        System.out.printf("  zstd-19 per chunk      %,12d%n", zChunk);
        System.out.printf("  zstd-19 solid region   %,12d%n", zRegion);
        System.out.printf("  CM per region, no prior%,12.0f%n", cmRegion / 8);
        System.out.printf("  CM per CHUNK + prior   %,12.0f%n", cmChunk / 8);
    }

    static double model(List<Sec> ch, Long2IntOpenHashMap c3, Long2IntOpenHashMap n3, Long2IntOpenHashMap c1, Long2IntOpenHashMap n1,
                        Long2IntOpenHashMap prior, int usePrior, boolean update) {
        double bits = 0; int[] prev = null;
        for (Sec s : ch) {
            if (s == null) { prev = null; continue; }
            if (s.localU8 == null) { prev = s.g; continue; }
            int[] g = s.g; double pBase = 1.0 / s.pal;
            for (int k = 0; k < 4096; k++) {
                int x = k & 15, z = (k >> 4) & 15, y = k >> 8;
                int below = y > 0 ? g[k - 256] : (prev != null ? prev[k + 3840] : 0xFFFF);
                int north = z > 0 ? g[k - 16] : 0xFFFF, west = x > 0 ? g[k - 1] : 0xFFFF;
                int sym = g[k];
                long k1 = below, k3 = ((long) below << 32) | ((long) north << 16) | west, kk3 = k3 * 0x9E3779B97F4A7C15L ^ sym, kk1 = (k1 << 16) | sym;
                double base = pBase;
                if (usePrior == 1) { // static prior chain
                    double ps1 = (s1.get(kk1) + 0.4 * pBase) / (sn1.get(k1) + 0.4);
                    base = (s3.get(kk3) + 0.4 * ps1) / (sn3.get(k3) + 0.4);
                }
                double p1 = (c1.get(kk1) + 0.4 * base) / (n1.get(k1) + 0.4);
                double beta = usePrior == 1 ? 2.0 : 0.4;
                double p3 = (c3.get(kk3) + beta * p1) / (n3.get(k3) + beta);
                bits += -Math.log(p3) / Math.log(2);
                if (update) { c1.addTo(kk1, 1); n1.addTo(k1, 1); c3.addTo(kk3, 1); n3.addTo(k3, 1); }
            }
            prev = g;
        }
        return bits;
    }

    static List<List<Sec>> readChunks(Path f) throws IOException {
        byte[] all = Files.readAllBytes(f);
        ByteBuffer b = ByteBuffer.wrap(all);
        List<List<Sec>> out = new ArrayList<>();
        for (int i = 0; i < 1024; i++) {
            int off = b.getInt(i * 4);
            if (off == 0) continue;
            int sec = off >>> 8, len = b.getInt(sec * 4096);
            byte ver = b.get(sec * 4096 + 4);
            InputStream in = new ByteArrayInputStream(all, sec * 4096 + 5, len - 1);
            in = switch (ver) { case 2 -> new InflaterInputStream(in); case 3 -> in; case 4 -> new LZ4BlockInputStream(in); case 1 -> new GZIPInputStream(in); default -> throw new IOException(); };
            CompoundTag t = NbtIo.read(new DataInputStream(in), NbtAccounter.unlimitedHeap());
            List<CompoundTag> secs = new ArrayList<>();
            for (Tag st : t.getListOrEmpty("sections")) secs.add((CompoundTag) st);
            secs.sort(Comparator.comparingInt(s -> s.getByteOr("Y", (byte) 0)));
            List<Sec> col = new ArrayList<>();
            for (CompoundTag sc : secs) {
                CompoundTag bs = sc.getCompoundOrEmpty("block_states");
                ListTag pl = bs.getListOrEmpty("palette");
                if (pl.isEmpty()) { col.add(null); continue; }
                int[] map = new int[pl.size()];
                for (int k = 0; k < pl.size(); k++) map[k] = gid.computeIfAbsent(pl.get(k).toString(), kk -> gid.size());
                int[] g = new int[4096];
                long[] data = bs.getLongArray("data").orElse(null);
                if (data == null || pl.size() == 1) { Arrays.fill(g, map[0]); col.add(new Sec(g, 1, null)); continue; }
                int[] idx = StructSpike.unpack(data, 4096, pl.size());
                byte[] u8 = new byte[4096];
                for (int k = 0; k < 4096; k++) { g[k] = map[idx[k]]; u8[k] = (byte) idx[k]; }
                col.add(new Sec(g, pl.size(), u8));
            }
            out.add(col);
        }
        return out;
    }
}
