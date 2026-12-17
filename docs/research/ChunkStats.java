import com.github.luben.zstd.Zstd;
import com.github.luben.zstd.ZstdDictTrainer;
import net.jpountz.lz4.LZ4BlockInputStream;
import net.minecraft.nbt.*;
import org.tukaani.xz.LZMA2Options;
import org.tukaani.xz.XZOutputStream;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;

/** Recon: where do the bytes go in a 26.1 region folder. */
public class ChunkStats {
    static Map<String, long[]> parts = new TreeMap<>(); // name -> {rawBytes, deflBytes, count}
    static Map<String, Integer> status = new TreeMap<>();
    static List<byte[]> raws = new ArrayList<>();
    static long fileBytes, streamBytes, sectorBytes, chunks;

    public static void main(String[] a) throws Exception {
        Path dir = Path.of(a[0]);
        List<Path> files;
        try (var s = Files.list(dir)) { files = s.filter(p -> p.toString().endsWith(".mca")).sorted().toList(); }
        List<byte[]> regionSolid = new ArrayList<>();
        for (Path f : files) {
            byte[] all = Files.readAllBytes(f);
            fileBytes += all.length;
            ByteBuffer b = ByteBuffer.wrap(all);
            ByteArrayOutputStream solid = new ByteArrayOutputStream();
            for (int i = 0; i < 1024; i++) {
                int off = b.getInt(i * 4);
                if (off == 0) continue;
                int sec = off >>> 8, n = off & 0xFF;
                sectorBytes += n * 4096L;
                int len = b.getInt(sec * 4096);
                byte ver = b.get(sec * 4096 + 4);
                streamBytes += len - 1;
                InputStream in = new ByteArrayInputStream(all, sec * 4096 + 5, len - 1);
                in = switch (ver) {
                    case 1 -> new GZIPInputStream(in);
                    case 2 -> new InflaterInputStream(in);
                    case 3 -> in;
                    case 4 -> new LZ4BlockInputStream(in);
                    default -> throw new IOException("ver " + ver);
                };
                byte[] raw = in.readAllBytes();
                raws.add(raw);
                solid.write(raw);
                chunks++;
                CompoundTag t = NbtIo.read(new DataInputStream(new ByteArrayInputStream(raw)), NbtAccounter.unlimitedHeap());
                status.merge(t.getStringOr("Status", "?"), 1, Integer::sum);
                account(t);
            }
            regionSolid.add(solid.toByteArray());
        }
        long raw = raws.stream().mapToLong(x -> x.length).sum();
        System.out.printf("regions=%d chunks=%d%n", files.size(), chunks);
        System.out.printf("file bytes      %,14d  (%.1f KB/chunk)%n", fileBytes, fileBytes / 1024.0 / chunks);
        System.out.printf("sector bytes    %,14d%n", sectorBytes);
        System.out.printf("stream bytes    %,14d  (%.1f KB/chunk)  -> sector padding waste %.1f%%%n", streamBytes, streamBytes / 1024.0 / chunks, 100.0 * (sectorBytes - streamBytes) / sectorBytes);
        System.out.printf("raw NBT bytes   %,14d  (%.1f KB/chunk)%n", raw, raw / 1024.0 / chunks);
        System.out.println("status: " + status);

        System.out.println("\n-- per-chunk codecs (sum of payloads, no sector padding) --");
        bench("deflate-6", r -> deflate(r, 6));
        bench("deflate-9", r -> deflate(r, 9));
        bench("zstd-3", r -> Zstd.compress(r, 3));
        bench("zstd-19", r -> Zstd.compress(r, 19));
        bench("xz-6", r -> xz(r, 6));
        // dictionary: train on every 10th chunk, test on all
        ZstdDictTrainer tr = new ZstdDictTrainer(64 << 20, 112 * 1024);
        for (int i = 0; i < raws.size(); i += 10) tr.addSample(raws.get(i));
        byte[] dict = tr.trainSamples();
        System.out.printf("  (dict %d bytes)%n", dict.length);
        bench("zstd-19+dict", r -> Zstd.compressUsingDict(r, dict, 19));
        bench("zstd-3+dict", r -> Zstd.compressUsingDict(r, dict, 3));

        System.out.println("\n-- solid per-region (Linear-style) --");
        long z = 0, x = 0;
        for (byte[] r : regionSolid) { z += Zstd.compress(r, 19).length; x += xz(r, 9).length; }
        System.out.printf("  %-14s %,12d  ratio vs raw %.2fx  vs current files %.2fx%n", "zstd-19 solid", z, (double) raw / z, (double) fileBytes / z);
        System.out.printf("  %-14s %,12d  ratio vs raw %.2fx  vs current files %.2fx%n", "xz-9 solid", x, (double) raw / x, (double) fileBytes / x);

        System.out.println("\n-- breakdown by NBT part (raw serialized bytes / deflate-6 alone) --");
        long tot = parts.values().stream().mapToLong(v -> v[1]).sum();
        parts.entrySet().stream().sorted((p, q) -> Long.compare(q.getValue()[1], p.getValue()[1])).forEach(e ->
            System.out.printf("  %-28s raw %,12d  defl %,11d  (%4.1f%% of defl)  n=%d%n", e.getKey(), e.getValue()[0], e.getValue()[1], 100.0 * e.getValue()[1] / tot, e.getValue()[2]));
    }

    interface C { byte[] c(byte[] r) throws Exception; }
    static void bench(String name, C c) throws Exception {
        long s = 0, s4k = 0; long t0 = System.nanoTime();
        for (byte[] r : raws) { int n = c.c(r).length; s += n; s4k += ((n + 5 + 4095) / 4096) * 4096L; }
        long raw = raws.stream().mapToLong(x -> x.length).sum();
        System.out.printf("  %-14s %,12d  ratio %.2fx  | in 4K sectors %,12d (vs files %.2fx)  %.0f ms%n", name, s, (double) raw / s, s4k, (double) fileBytes / s4k, (System.nanoTime() - t0) / 1e6);
    }

    static byte[] deflate(byte[] r, int lvl) throws IOException {
        var bo = new ByteArrayOutputStream();
        Deflater d = new Deflater(lvl);
        try (var o = new DeflaterOutputStream(bo, d)) { o.write(r); }
        d.end();
        return bo.toByteArray();
    }
    static byte[] xz(byte[] r, int lvl) throws IOException {
        var bo = new ByteArrayOutputStream();
        try (var o = new XZOutputStream(bo, new LZMA2Options(lvl))) { o.write(r); }
        return bo.toByteArray();
    }
    static byte[] ser(Tag t) throws IOException {
        var bo = new ByteArrayOutputStream();
        NbtIo.writeAnyTag(t, new DataOutputStream(bo));
        return bo.toByteArray();
    }
    static void add(String k, Tag t) throws IOException {
        byte[] s = ser(t);
        long[] v = parts.computeIfAbsent(k, kk -> new long[3]);
        v[0] += s.length; v[1] += deflate(s, 6).length; v[2]++;
    }
    static void account(CompoundTag t) throws IOException {
        for (String k : t.keySet()) {
            Tag v = t.get(k);
            if (k.equals("sections") && v instanceof ListTag lt) {
                for (Tag st : lt) {
                    CompoundTag sc = (CompoundTag) st;
                    for (String sk : sc.keySet()) {
                        Tag sv = sc.get(sk);
                        if (sk.equals("block_states") && sv instanceof CompoundTag bs) {
                            if (bs.get("palette") != null) add("sections.block_states.palette", bs.get("palette"));
                            if (bs.get("data") != null) add("sections.block_states.data", bs.get("data"));
                        } else if (sk.equals("biomes") && sv instanceof CompoundTag bi) {
                            if (bi.get("palette") != null) add("sections.biomes.palette", bi.get("palette"));
                            if (bi.get("data") != null) add("sections.biomes.data", bi.get("data"));
                        } else add("sections." + sk, sv);
                    }
                }
            } else add(k, v);
        }
    }
}
