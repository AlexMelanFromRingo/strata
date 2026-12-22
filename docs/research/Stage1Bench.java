import com.github.luben.zstd.Zstd;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Stream;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.InflaterInputStream;
import net.jpountz.lz4.LZ4BlockOutputStream;
import org.alex_melan.strata.format.StorageType;
import org.alex_melan.strata.format.anvil.AnvilRegionReader;
import org.alex_melan.strata.format.anvil.RegionFileNames;
import org.alex_melan.strata.format.codec.ChunkCodec;
import org.alex_melan.strata.format.codec.CodecId;
import org.alex_melan.strata.format.codec.EncodedChunk;
import org.alex_melan.strata.format.codec.ZstdDictionary;
import org.alex_melan.strata.format.container.RegionContainer;
import org.alex_melan.strata.format.nbt.CompoundTag;
import org.alex_melan.strata.format.nbt.ListTag;
import org.alex_melan.strata.format.nbt.NbtIo;
import org.alex_melan.strata.format.nbt.Tag;

/**
 * Stage-1 measurements (Task 14) on worlds stored by Paper ({@code .mca}). Single-file program; the CLI's shadow jar
 * has everything it needs (strata-format, zstd-jni, lz4-java):
 *
 * <pre>
 * java --enable-native-access=ALL-UNNAMED -Xmx8g -cp strata-cli/build/libs/strata-cli-0.1.0-SNAPSHOT.jar \
 *     docs/research/Stage1Bench.java &lt;command&gt; ...
 * </pre>
 *
 * Commands:
 * <ul>
 *   <li>{@code sizes <level> <dictDir|-> <world>...}: per storage type, the size of the worlds' chunks stored by
 *       Paper (the {@code .mca}/{@code .mcc} files as they are), and computed from the same raw NBT: Paper deflate
 *       (level 6, Paper's streams) in 4 KiB sectors, Paper lz4 in 4 KiB sectors, Linear-like (one zstd-19 frame per
 *       region file: its chunk table and all chunks), zstd at {@code level} per chunk without and with the
 *       dictionaries of {@code dictDir}, without any alignment (the payload only, no container).</li>
 *   <li>{@code dicts <level> <world>... -- <dictDir>...}: per storage type, the bytes of all chunks of the worlds
 *       encoded at {@code level} with each set of dictionaries (held-out comparisons).</li>
 *   <li>{@code levels <rounds> <regionN> <entitiesN> <poiN> <dictDir> <world>...}: a random sample of chunks of
 *       each type; per chunk, Paper deflate-6 and zstd levels 1..9 with the dictionary, encode and decode timed one
 *       at a time on one thread, the order of the codecs rotating from chunk to chunk. Prints per round and over all
 *       rounds p50/p99 of encode, decode and encode+verify (Strata's verify-writes decodes every write once), and the
 *       bytes.</li>
 *   <li>{@code breakdown <n> <level> <dictDir|-> <world>...}: where the bytes of region chunks go. For a random sample
 *       of {@code n} chunks with status {@code minecraft:full}, each part of the NBT (light, block indices, block
 *       palettes, biomes, heightmaps, block entities, structures, the rest) is removed in turn and the chunk encoded
 *       again at {@code level}; the size it saves is that part's share.</li>
 *   <li>{@code garbage <world>...}: per storage type, the bytes of the {@code .strata} files and how many of them are
 *       dead records (superseded versions and old checkpoints, which compaction drops).</li>
 * </ul>
 * A {@code dictDir} holds one {@code <type>-<id>.zdict} per storage type (the layout of {@code strata/dicts/} and of
 * the bundled resources). Region chunks larger than 1 MiB ({@code .mcc}) are read like the others.
 */
public class Stage1Bench {

    static final int SECTOR = 4096;
    static final int MCA_HEADER = 8192;

    public static void main(String[] args) throws Exception {
        switch (args[0]) {
            case "sizes" -> sizes(Integer.parseInt(args[1]), args[2].equals("-") ? null : Path.of(args[2]),
                    paths(Arrays.asList(args).subList(3, args.length)));
            case "dicts" -> {
                List<String> rest = Arrays.asList(args).subList(2, args.length);
                int sep = rest.indexOf("--");
                dicts(Integer.parseInt(args[1]), paths(rest.subList(0, sep)), paths(rest.subList(sep + 1, rest.size())));
            }
            case "levels" -> levels(Integer.parseInt(args[1]), new int[] {Integer.parseInt(args[2]),
                    Integer.parseInt(args[3]), Integer.parseInt(args[4])}, Path.of(args[5]),
                    paths(Arrays.asList(args).subList(6, args.length)));
            case "breakdown" -> breakdown(Integer.parseInt(args[1]), Integer.parseInt(args[2]),
                    args[3].equals("-") ? null : Path.of(args[3]), paths(Arrays.asList(args).subList(4, args.length)));
            case "garbage" -> garbage(paths(Arrays.asList(args).subList(1, args.length)));
            default -> throw new IllegalArgumentException("unknown command " + args[0]);
        }
    }

    static List<Path> paths(List<String> names) {
        return names.stream().map(Path::of).toList();
    }

    // ---- worlds ----------------------------------------------------------------------------------------------------

    /** Every {@code .mca} of the type below the worlds (any dimension), sorted. */
    static List<Path> regionFiles(List<Path> worlds, StorageType type) throws IOException {
        List<Path> files = new ArrayList<>();
        for (Path world : worlds) {
            try (Stream<Path> walk = Files.walk(world)) {
                walk.filter(p -> p.getFileName().toString().endsWith(".mca"))
                        .filter(p -> p.getParent().getFileName().toString().equals(type.dirName()))
                        .filter(p -> !world.relativize(p).startsWith("strata"))
                        .forEach(files::add);
            }
        }
        Collections.sort(files);
        return files;
    }

    static Map<StorageType, ZstdDictionary> loadDicts(Path dir) throws IOException {
        Map<StorageType, ZstdDictionary> dicts = new EnumMap<>(StorageType.class);
        for (StorageType type : StorageType.values()) {
            try (Stream<Path> list = Files.list(dir)) {
                List<Path> found = list.filter(p -> p.getFileName().toString().startsWith(type.dirName() + "-")
                        && p.getFileName().toString().endsWith(".zdict")).toList();
                if (found.size() != 1) {
                    throw new IOException(dir + ": expected one " + type.dirName() + " dictionary, found " + found);
                }
                dicts.put(type, ZstdDictionary.fromBytes(Files.readAllBytes(found.get(0))));
            }
        }
        return dicts;
    }

    // ---- codecs as Paper and Strata run them -----------------------------------------------------------------------

    /** Paper's write path for deflate: {@code BufferedOutputStream(DeflaterOutputStream(ChunkBuffer))}. */
    static byte[] paperDeflate(byte[] raw) {
        try {
            ByteArrayOutputStream buffer = new ByteArrayOutputStream(8096);
            try (OutputStream out = new BufferedOutputStream(new DeflaterOutputStream(buffer))) {
                writeLikeNbt(out, raw);
            }
            return buffer.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static byte[] paperInflate(byte[] stored) {
        try (InputStream in = new BufferedInputStream(new InflaterInputStream(new ByteArrayInputStream(stored)))) {
            return in.readAllBytes();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Paper's write path for {@code region-file-compression=lz4}. */
    static byte[] paperLz4(byte[] raw) {
        try {
            ByteArrayOutputStream buffer = new ByteArrayOutputStream(8096);
            try (OutputStream out = new BufferedOutputStream(new LZ4BlockOutputStream(buffer))) {
                writeLikeNbt(out, raw);
            }
            return buffer.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** NBT is written in small pieces through the 8 KiB buffer; feed the stream in buffer-sized writes. */
    static void writeLikeNbt(OutputStream out, byte[] raw) throws IOException {
        for (int off = 0; off < raw.length; off += 8192) {
            out.write(raw, off, Math.min(8192, raw.length - off));
        }
    }

    /** Bytes a chunk takes in an Anvil file: 4-byte length, 1-byte compression type, payload, rounded to sectors. */
    static long sectors(int payload) {
        return (5L + payload + SECTOR - 1) / SECTOR * SECTOR;
    }

    static EncodedChunk strata(byte[] raw, int level, ZstdDictionary dict) {
        return ChunkCodec.encode(raw, 0, raw.length, CodecId.ZSTD, level, dict);
    }

    static byte[] strataDecode(EncodedChunk chunk, ZstdDictionary dict) {
        try {
            return ChunkCodec.decode(chunk, id -> id == (dict == null ? 0 : dict.id()) ? Optional.ofNullable(dict)
                    : Optional.empty());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    // ---- sizes -----------------------------------------------------------------------------------------------------

    /** Totals of one storage type (or all of them). */
    static final class Sizes {
        long files, chunks, raw, mcaFiles, deflate, lz4, linear, zstd, zstdDict;

        synchronized void add(Sizes o) {
            files += o.files;
            chunks += o.chunks;
            raw += o.raw;
            mcaFiles += o.mcaFiles;
            deflate += o.deflate;
            lz4 += o.lz4;
            linear += o.linear;
            zstd += o.zstd;
            zstdDict += o.zstdDict;
        }
    }

    static Sizes measureRegion(Path mca, int level, ZstdDictionary dict) throws IOException {
        Sizes s = new Sizes();
        s.files = 1;
        s.mcaFiles = Files.size(mca);
        for (Path external : AnvilRegionReader.externalFiles(mca)) {
            s.mcaFiles += Files.size(external);
        }
        s.deflate = MCA_HEADER;
        s.lz4 = MCA_HEADER;
        ByteArrayOutputStream solid = new ByteArrayOutputStream();
        solid.write(new byte[8192]); // Linear's chunk table (sizes and timestamps) inside the compressed frame
        try (AnvilRegionReader reader = AnvilRegionReader.open(mca)) {
            for (int index : reader.presentIndexes().toArray()) {
                byte[] raw = reader.readRaw(index % 32, index / 32);
                if (raw == null) {
                    continue;
                }
                s.chunks++;
                s.raw += raw.length;
                s.deflate += sectors(paperDeflate(raw).length);
                s.lz4 += sectors(paperLz4(raw).length);
                s.zstd += strata(raw, level, null).body().length;
                if (dict != null) {
                    s.zstdDict += strata(raw, level, dict).body().length;
                }
                solid.write(raw);
            }
        }
        // Linear v1: 32-byte header, one zstd frame, 8-byte footer
        s.linear = s.chunks == 0 ? 0 : 40 + Zstd.compress(solid.toByteArray(), 19).length;
        return s;
    }

    static void sizes(int level, Path dictDir, List<Path> worlds) throws Exception {
        Map<StorageType, ZstdDictionary> dicts = dictDir == null ? null : loadDicts(dictDir);
        Map<StorageType, Sizes> byType = new EnumMap<>(StorageType.class);
        ExecutorService pool = Executors.newFixedThreadPool(Runtime.getRuntime().availableProcessors());
        try {
            for (StorageType type : StorageType.values()) {
                Sizes total = new Sizes();
                List<Future<?>> jobs = new ArrayList<>();
                for (Path mca : regionFiles(worlds, type)) {
                    ZstdDictionary dict = dicts == null ? null : dicts.get(type);
                    jobs.add(pool.submit(() -> {
                        total.add(measureRegion(mca, level, dict));
                        return null;
                    }));
                }
                for (Future<?> job : jobs) {
                    job.get();
                }
                byType.put(type, total);
            }
        } finally {
            pool.shutdown();
        }
        Sizes all = new Sizes();
        byType.values().forEach(all::add);
        System.out.println("worlds: " + worlds + "; zstd level " + level + "; dictionaries: "
                + (dictDir == null ? "none" : dictDir));
        System.out.println("type\tfiles\tchunks\traw_nbt\tmca_files\tdeflate6_sectors\tlz4_sectors\tlinear_zstd19"
                + "\tzstd" + level + "_payload\tzstd" + level + "_dict_payload");
        byType.forEach((t, s) -> printSizes(t.dirName(), s));
        printSizes("total", all);
        System.out.printf(Locale.ROOT, "ratios to deflate6_sectors (total): mca_files %.3f, lz4 %.3f, linear %.3f,"
                + " zstd %.3f, zstd+dict %.3f%n", r(all.deflate, all.mcaFiles), r(all.deflate, all.lz4),
                r(all.deflate, all.linear), r(all.deflate, all.zstd), r(all.deflate, all.zstdDict));
    }

    static void printSizes(String name, Sizes s) {
        System.out.println(String.join("\t", name, "" + s.files, "" + s.chunks, "" + s.raw, "" + s.mcaFiles,
                "" + s.deflate, "" + s.lz4, "" + s.linear, "" + s.zstd, "" + s.zstdDict));
    }

    static double r(long a, long b) {
        return b == 0 ? Double.NaN : (double) a / b;
    }

    // ---- dictionaries, held out ------------------------------------------------------------------------------------

    static void dicts(int level, List<Path> worlds, List<Path> dictDirs) throws Exception {
        System.out.println("worlds: " + worlds + "; zstd level " + level);
        System.out.println("dicts\ttype\tchunks\traw_nbt\tzstd_dict_payload\tdict_id\tdict_bytes");
        ExecutorService pool = Executors.newFixedThreadPool(Runtime.getRuntime().availableProcessors());
        try {
            for (Path dir : dictDirs) {
                Map<StorageType, ZstdDictionary> dicts = loadDicts(dir);
                for (StorageType type : StorageType.values()) {
                    ZstdDictionary dict = dicts.get(type);
                    long[] total = new long[3];
                    List<Future<?>> jobs = new ArrayList<>();
                    for (Path mca : regionFiles(worlds, type)) {
                        jobs.add(pool.submit(() -> {
                            long chunks = 0;
                            long raw = 0;
                            long enc = 0;
                            try (AnvilRegionReader reader = AnvilRegionReader.open(mca)) {
                                for (int index : reader.presentIndexes().toArray()) {
                                    byte[] data = reader.readRaw(index % 32, index / 32);
                                    if (data != null) {
                                        chunks++;
                                        raw += data.length;
                                        enc += strata(data, level, dict).body().length;
                                    }
                                }
                            }
                            synchronized (total) {
                                total[0] += chunks;
                                total[1] += raw;
                                total[2] += enc;
                            }
                            return null;
                        }));
                    }
                    for (Future<?> job : jobs) {
                        job.get();
                    }
                    System.out.printf(Locale.ROOT, "%s\t%s\t%d\t%d\t%d\t%08x\t%d%n", dir, type.dirName(), total[0],
                            total[1], total[2], dict.id(), dict.bytes().length);
                }
            }
        } finally {
            pool.shutdown();
        }
    }

    // ---- levels and timings ----------------------------------------------------------------------------------------

    record Sample(Path mca, int index) {}

    static List<byte[]> sample(List<Path> worlds, StorageType type, int n, long seed) throws IOException {
        List<Sample> all = new ArrayList<>();
        for (Path mca : regionFiles(worlds, type)) {
            try (AnvilRegionReader reader = AnvilRegionReader.open(mca)) {
                for (int index : reader.presentIndexes().toArray()) {
                    all.add(new Sample(mca, index));
                }
            }
        }
        Collections.shuffle(all, new Random(seed));
        List<Sample> picked = new ArrayList<>(all.subList(0, Math.min(n, all.size())));
        picked.sort((a, b) -> a.mca().equals(b.mca()) ? Integer.compare(a.index(), b.index())
                : a.mca().compareTo(b.mca()));
        List<byte[]> raws = new ArrayList<>();
        AnvilRegionReader reader = null;
        Path open = null;
        try {
            for (Sample s : picked) {
                if (!s.mca().equals(open)) {
                    if (reader != null) {
                        reader.close();
                    }
                    reader = AnvilRegionReader.open(s.mca());
                    open = s.mca();
                }
                byte[] raw = reader.readRaw(s.index() % 32, s.index() / 32);
                if (raw != null) {
                    raws.add(raw);
                }
            }
        } finally {
            if (reader != null) {
                reader.close();
            }
        }
        Collections.shuffle(raws, new Random(seed + 1));
        System.out.printf(Locale.ROOT, "# %s: %d chunks sampled of %d, %d bytes of NBT%n", type.dirName(),
                raws.size(), all.size(), raws.stream().mapToLong(b -> b.length).sum());
        return raws;
    }

    static final int LEVELS = 9;

    static void levels(int rounds, int[] perType, Path dictDir, List<Path> worlds) throws Exception {
        Map<StorageType, ZstdDictionary> dicts = loadDicts(dictDir);
        System.out.println("# worlds " + worlds + "; dictionaries " + dictDir + "; " + rounds + " rounds; one thread");
        for (StorageType type : StorageType.values()) {
            List<byte[]> raws = sample(worlds, type, perType[type.ordinal()], 0x5eed + type.ordinal());
            ZstdDictionary dict = dicts.get(type);
            int configs = LEVELS + 1; // 0 = Paper deflate-6, 1..9 = zstd level with the dictionary
            // warm-up: JIT, native state
            for (int i = 0; i < Math.min(500, raws.size()); i++) {
                for (int c = 0; c < configs; c++) {
                    run(c, raws.get(i), dict, null, null, 0);
                }
            }
            long[][][] enc = new long[rounds][configs][raws.size()];
            long[][][] dec = new long[rounds][configs][raws.size()];
            long[] bytes = new long[configs];
            long raw = raws.stream().mapToLong(b -> b.length).sum();
            for (int round = 0; round < rounds; round++) {
                for (int i = 0; i < raws.size(); i++) {
                    for (int k = 0; k < configs; k++) {
                        int c = (i + k + round) % configs; // rotate the order so drift hits every codec alike
                        long size = run(c, raws.get(i), dict, enc[round][c], dec[round][c], i);
                        if (round == 0) {
                            bytes[c] += size;
                        }
                    }
                }
            }
            System.out.println();
            System.out.printf(Locale.ROOT, "## %s: %d chunks, %d bytes of NBT, dictionary %08x%n", type.dirName(),
                    raws.size(), raw, dict.id());
            System.out.println("codec\tbytes\tratio_to_raw\tsize_vs_deflate6\tenc_p50_us\tenc_p99_us\tdec_p50_us"
                    + "\tdec_p99_us\tenc+verify_p50_us\tenc_p50_per_round_us");
            for (int c = 0; c < configs; c++) {
                long[] e = concat(enc, c);
                long[] d = concat(dec, c);
                long[] ev = new long[e.length];
                for (int i = 0; i < e.length; i++) {
                    ev[i] = e[i] + d[i];
                }
                StringBuilder perRound = new StringBuilder();
                for (int round = 0; round < rounds; round++) {
                    perRound.append(round == 0 ? "" : ",").append(String.format(Locale.ROOT, "%.1f",
                            pct(enc[round][c].clone(), 0.5) / 1e3));
                }
                System.out.printf(Locale.ROOT, "%s\t%d\t%.3f\t%.3f\t%.1f\t%.1f\t%.1f\t%.1f\t%s\t%s%n",
                        c == 0 ? "deflate-6" : "zstd-" + c + "+dict", bytes[c], (double) raw / bytes[c],
                        (double) bytes[c] / bytes[0], pct(e, 0.5) / 1e3, pct(e, 0.99) / 1e3, pct(d, 0.5) / 1e3,
                        pct(d, 0.99) / 1e3, c == 0 ? "-" : String.format(Locale.ROOT, "%.1f", pct(ev, 0.5) / 1e3),
                        perRound);
            }
        }
    }

    /** Encodes and decodes one chunk with codec {@code c}; returns the encoded size. Timings go to the arrays. */
    static long run(int c, byte[] raw, ZstdDictionary dict, long[] encNs, long[] decNs, int i) {
        long t0;
        long t1;
        long t2;
        long t3;
        long size;
        byte[] back;
        if (c == 0) {
            t0 = System.nanoTime();
            byte[] stored = paperDeflate(raw);
            t1 = System.nanoTime();
            t2 = System.nanoTime();
            back = paperInflate(stored);
            t3 = System.nanoTime();
            size = stored.length;
        } else {
            t0 = System.nanoTime();
            EncodedChunk chunk = strata(raw, c, dict);
            t1 = System.nanoTime();
            t2 = System.nanoTime();
            back = strataDecode(chunk, dict);
            t3 = System.nanoTime();
            size = chunk.body().length;
        }
        if (!Arrays.equals(back, raw)) {
            throw new IllegalStateException("codec " + c + " did not round-trip");
        }
        if (encNs != null) {
            encNs[i] = t1 - t0;
            decNs[i] = t3 - t2;
        }
        return size;
    }

    static long[] concat(long[][][] perRound, int c) {
        int n = perRound[0][c].length;
        long[] all = new long[perRound.length * n];
        for (int r = 0; r < perRound.length; r++) {
            System.arraycopy(perRound[r][c], 0, all, r * n, n);
        }
        return all;
    }

    static double pct(long[] values, double q) {
        long[] v = values.clone();
        Arrays.sort(v);
        double pos = q * (v.length - 1);
        int lo = (int) Math.floor(pos);
        int hi = Math.min(lo + 1, v.length - 1);
        return v[lo] + (v[hi] - v[lo]) * (pos - lo);
    }

    // ---- breakdown -------------------------------------------------------------------------------------------------

    /** A part of a chunk's NBT that {@link #strip} can remove. */
    enum Part { LIGHT, BLOCK_INDICES, BLOCK_PALETTES, BIOMES, HEIGHTMAPS, BLOCK_ENTITIES, STRUCTURES }

    static void strip(CompoundTag chunk, Part part) {
        switch (part) {
            case HEIGHTMAPS -> chunk.remove("Heightmaps");
            case BLOCK_ENTITIES -> chunk.remove("block_entities");
            case STRUCTURES -> chunk.remove("structures");
            default -> {
                if (!(chunk.get("sections") instanceof ListTag sections)) {
                    return;
                }
                for (Tag t : sections.elements()) {
                    if (!(t instanceof CompoundTag section)) {
                        continue;
                    }
                    switch (part) {
                        case LIGHT -> {
                            section.remove("SkyLight");
                            section.remove("BlockLight");
                        }
                        case BLOCK_INDICES -> section.getCompound("block_states").ifPresent(b -> b.remove("data"));
                        case BLOCK_PALETTES -> section.getCompound("block_states").ifPresent(b -> b.remove("palette"));
                        case BIOMES -> section.remove("biomes");
                        default -> throw new AssertionError(part);
                    }
                }
            }
        }
    }

    static byte[] serialize(CompoundTag root) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        NbtIo.writeNamedRoot(new java.io.DataOutputStream(bytes), "", root);
        return bytes.toByteArray();
    }

    static CompoundTag parse(byte[] raw) throws IOException {
        return NbtIo.readNamedRoot(new java.io.DataInputStream(new ByteArrayInputStream(raw)));
    }

    static void breakdown(int n, int level, Path dictDir, List<Path> worlds) throws Exception {
        ZstdDictionary dict = dictDir == null ? null : loadDicts(dictDir).get(StorageType.CHUNK);
        List<byte[]> raws = new ArrayList<>();
        for (byte[] raw : sample(worlds, StorageType.CHUNK, n * 3, 0xb4ea)) {
            if (raws.size() < n && "minecraft:full".equals(parse(raw).getString("Status").orElse(""))) {
                raws.add(raw);
            }
        }
        long rawTotal = 0;
        long full = 0;
        long deflate = 0;
        long[] rawWithout = new long[Part.values().length];
        long[] encWithout = new long[Part.values().length];
        for (byte[] raw : raws) {
            byte[] canonical = serialize(parse(raw)); // our writer, so that every variant is serialised alike
            rawTotal += canonical.length;
            full += strata(canonical, level, dict).body().length;
            deflate += paperDeflate(canonical).length;
            for (Part part : Part.values()) {
                CompoundTag chunk = parse(raw);
                strip(chunk, part);
                byte[] without = serialize(chunk);
                rawWithout[part.ordinal()] += without.length;
                encWithout[part.ordinal()] += strata(without, level, dict).body().length;
            }
        }
        System.out.printf(Locale.ROOT, "%d full region chunks of %s; zstd-%d %s; raw %d B, encoded %d B"
                + " (%.0f B/chunk), deflate-6 payload %d B (%.0f B/chunk)%n", raws.size(), worlds, level,
                dict == null ? "without dictionary" : "with dictionary " + dictDir, rawTotal, full,
                (double) full / raws.size(), deflate, (double) deflate / raws.size());
        System.out.println("part\traw_bytes\traw_share\tencoded_bytes\tencoded_share");
        long rest = full;
        long rawRest = rawTotal;
        for (Part part : Part.values()) {
            long r = rawTotal - rawWithout[part.ordinal()];
            long e = full - encWithout[part.ordinal()];
            rest -= e;
            rawRest -= r;
            System.out.printf(Locale.ROOT, "%s\t%d\t%.3f\t%d\t%.3f%n", part.name().toLowerCase(Locale.ROOT), r,
                    (double) r / rawTotal, e, (double) e / full);
        }
        System.out.printf(Locale.ROOT, "rest\t%d\t%.3f\t%d\t%.3f%n", rawRest, (double) rawRest / rawTotal, rest,
                (double) rest / full);
    }

    // ---- garbage in live .strata files -----------------------------------------------------------------------------

    static void garbage(List<Path> worlds) throws IOException {
        System.out.println("worlds: " + worlds);
        System.out.println("type\tfiles\tchunks\tfile_bytes\tgarbage_bytes\tgarbage_share\tfiles_due_for_compaction");
        for (StorageType type : StorageType.values()) {
            long files = 0;
            long chunks = 0;
            long bytes = 0;
            long garbage = 0;
            long due = 0;
            for (Path world : worlds) {
                List<Path> found;
                try (Stream<Path> walk = Files.walk(world)) {
                    found = walk.filter(p -> p.getFileName().toString().endsWith(".strata"))
                            .filter(p -> p.getParent().getFileName().toString().equals(type.dirName()))
                            .filter(p -> !world.relativize(p).startsWith("strata")).sorted().toList();
                }
                for (Path file : found) {
                    var coords = RegionFileNames.parse(file.getFileName().toString(), "strata").orElseThrow();
                    try (RegionContainer c = RegionContainer.openReadOnly(file, coords.x(), coords.z())) {
                        files++;
                        chunks += c.presentIndexes().count();
                        bytes += c.fileBytes();
                        garbage += c.garbageBytes();
                        if (c.garbageBytes() >= 262_144 && c.garbageBytes() >= 0.25 * c.fileBytes()) {
                            due++;
                        }
                    }
                }
            }
            System.out.printf(Locale.ROOT, "%s\t%d\t%d\t%d\t%d\t%.3f\t%d%n", type.dirName(), files, chunks, bytes,
                    garbage, bytes == 0 ? 0.0 : (double) garbage / bytes, due);
        }
    }
}
