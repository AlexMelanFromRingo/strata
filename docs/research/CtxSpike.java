import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import net.jpountz.lz4.LZ4BlockInputStream;
import net.minecraft.nbt.*;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;

/**
 * Spike: ideal code length of block indices under an adaptive 3D-neighbour context model
 * (what an arithmetic coder would actually emit, +- a few bytes). Throwaway.
 * Model: P(s | below, north, west) backed off to P(s | below) backed off to uniform over the section palette.
 * Adaptive statistics reset per region (so a region can be decoded alone).
 */
public class CtxSpike {
    public static void main(String[] a) throws Exception {
        Path dir = Path.of(a[0]);
        double alpha3 = Double.parseDouble(a.length > 1 ? a[1] : "0.4"), alpha1 = 0.4;
        List<Path> files;
        try (var s = Files.list(dir)) { files = s.filter(p -> p.toString().endsWith(".mca")).sorted().toList(); }
        double bitsTotal = 0, bitsUnif = 0; long voxels = 0;
        for (Path f : files) {
            byte[] all = Files.readAllBytes(f);
            ByteBuffer b = ByteBuffer.wrap(all);
            Map<String, Integer> gpal = new HashMap<>();
            Long2IntOpenHashMap c3 = new Long2IntOpenHashMap(), n3 = new Long2IntOpenHashMap(), c1 = new Long2IntOpenHashMap(), n1 = new Long2IntOpenHashMap();
            for (int i = 0; i < 1024; i++) {
                int off = b.getInt(i * 4);
                if (off == 0) continue;
                int sec = off >>> 8;
                int len = b.getInt(sec * 4096);
                byte ver = b.get(sec * 4096 + 4);
                InputStream in = new ByteArrayInputStream(all, sec * 4096 + 5, len - 1);
                in = switch (ver) { case 2 -> new InflaterInputStream(in); case 3 -> in; case 4 -> new LZ4BlockInputStream(in); case 1 -> new GZIPInputStream(in); default -> throw new IOException(); };
                CompoundTag t = NbtIo.read(new DataInputStream(in), NbtAccounter.unlimitedHeap());
                List<CompoundTag> secs = new ArrayList<>();
                for (Tag st : t.getListOrEmpty("sections")) secs.add((CompoundTag) st);
                secs.sort(Comparator.comparingInt(s -> s.getByteOr("Y", (byte) 0)));
                int[] prev = null; // global ids of the section below
                for (CompoundTag sc : secs) {
                    CompoundTag bs = sc.getCompoundOrEmpty("block_states");
                    ListTag pl = bs.getListOrEmpty("palette");
                    if (pl.isEmpty()) { prev = null; continue; }
                    int[] map = new int[pl.size()];
                    for (int k = 0; k < pl.size(); k++) map[k] = gpal.computeIfAbsent(pl.get(k).toString(), kk -> gpal.size());
                    int[] g = new int[4096];
                    long[] data = bs.getLongArray("data").orElse(null);
                    if (data == null || pl.size() == 1) { Arrays.fill(g, map[0]); prev = g; continue; }
                    int[] idx = StructSpike.unpack(data, 4096, pl.size());
                    for (int k = 0; k < 4096; k++) g[k] = map[idx[k]];
                    double pBase = 1.0 / pl.size();
                    for (int k = 0; k < 4096; k++) {
                        int x = k & 15, z = (k >> 4) & 15, y = k >> 8;
                        int below = y > 0 ? g[k - 256] : (prev != null ? prev[k + 3840] : 0xFFFF);
                        int north = z > 0 ? g[k - 16] : 0xFFFF;
                        int west = x > 0 ? g[k - 1] : 0xFFFF;
                        int s = g[k];
                        long k1 = below, k3 = ((long) below << 32) | ((long) north << 16) | west;
                        double p1 = (c1.get((k1 << 16) | s) + alpha1 * pBase) / (n1.get(k1) + alpha1);
                        long kk3 = k3 * 0x9E3779B97F4A7C15L ^ s; // hash ctx3+sym into 64 bits
                        double p3 = (c3.get(kk3) + alpha3 * p1) / (n3.get(k3) + alpha3);
                        bitsTotal += -Math.log(p3) / Math.log(2);
                        bitsUnif += Math.log(pl.size()) / Math.log(2);
                        c1.addTo((k1 << 16) | s, 1); n1.addTo(k1, 1);
                        c3.addTo(kk3, 1); n3.addTo(k3, 1);
                        voxels++;
                    }
                    prev = g;
                }
            }
        }
        System.out.printf("non-uniform voxels %,d%n", voxels);
        System.out.printf("bit-packed min (log2 palette) %,12.0f bytes%n", bitsUnif / 8);
        System.out.printf("ctx-model (alpha3=%.2f)       %,12.0f bytes%n", alpha3, bitsTotal / 8);
    }
}
