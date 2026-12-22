package org.alex_melan.strata.cli;

import static org.alex_melan.strata.cli.ConvertExportTest.NO_SYNC;
import static org.alex_melan.strata.cli.ConvertExportTest.REGION;
import static org.alex_melan.strata.cli.ConvertExportTest.file;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.TreeMap;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.alex_melan.strata.cli.TestWorlds.Chunk;
import org.alex_melan.strata.format.anvil.AnvilRegionReader;
import org.alex_melan.strata.format.anvil.AnvilRegionWriter;
import org.alex_melan.strata.format.codec.ChunkCodec;
import org.alex_melan.strata.format.codec.CodecId;
import org.alex_melan.strata.format.container.ChunkEntry;
import org.alex_melan.strata.format.container.RegionContainer;
import org.alex_melan.strata.format.dict.DictionaryStore;
import org.alex_melan.strata.format.guard.WorldGuard;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Random regions, in every mixture of files that servers with and without Strata leave, go through random runs of
 * {@code convert} and {@code export} that are killed at random points, with a server writing in between. What a server
 * reads from the world must be the same all the time, at every single step of every run, and in the end everything is
 * converted, and exported, without a trace of what happened before.
 */
class WorldModelTest {

    private static final int GZIP = 1;
    private static final int LZ4 = 4;

    /** The world as it is now, and what a server must read from region (0, 0) of it. */
    private static final class Subject {
        final Path scratch;
        final Random random;
        final TreeMap<Integer, Chunk> model = new TreeMap<>();
        final int[] slots;
        Path world;
        int copies;
        int time = 1_700_000_000;
        String history = "";

        Subject(Path scratch, long seed) {
            this.scratch = scratch;
            this.random = new Random(seed);
            this.slots = random.ints(0, 1024).distinct().limit(8).toArray();
            this.world = scratch.resolve("world");
        }

        byte[] payload(int slot) throws IOException {
            if (random.nextInt(7) == 0) { // so large that Anvil needs an .mcc file for it
                byte[] noise = new byte[1_100_000];
                random.nextBytes(noise);
                return noise;
            }
            return TestWorlds.payload(random.nextLong(), "region", slot & 31, slot >> 5);
        }

        Path mca() {
            return file(world, REGION, 0, 0, "mca");
        }

        Path strata() {
            return file(world, REGION, 0, 0, "strata");
        }

        Path mcc(int slot) {
            return mca().resolveSibling("c." + (slot & 31) + "." + (slot >> 5) + ".mcc");
        }
    }

    // ---- fixtures --------------------------------------------------------------------------------------------------

    /** An {@code .mca} with chunks in every compression, inside the file or not, and dead {@code .mcc} files. */
    private static void writeMca(Subject s) throws IOException {
        TestWorlds.writeLevelDat(s.world);
        Files.createDirectories(s.mca().getParent());
        List<Integer> external = new ArrayList<>();
        int chunks = 0;
        try (AnvilRegionWriter writer = AnvilRegionWriter.create(s.mca())) {
            for (int slot : s.slots) {
                if (s.random.nextInt(10) < 3) {
                    continue;
                }
                byte[] raw = s.payload(slot);
                int version = GZIP + s.random.nextInt(LZ4);
                writer.writeStored(slot & 31, slot >> 5, version, TestWorlds.compress(version, raw),
                        s.time);
                s.model.put(slot, new Chunk(s.time++, raw));
                chunks++;
                if (!Files.exists(s.mcc(slot))) {
                    int kind = s.random.nextInt(6);
                    if (kind < 2) {
                        external.add(slot);
                    } else if (kind == 2) {
                        Files.write(s.mcc(slot), new byte[] {1, 2, 3}); // the chunk was larger once
                    }
                }
            }
        }
        for (int slot : external) {
            moveOut(s.mca(), slot, s.mcc(slot));
        }
        if (chunks == 0) {
            Files.delete(s.mca());
        }
    }

    /** Puts a chunk's stream into an {@code .mcc} file, however small it is, and leaves the stub that refers to it. */
    private static void moveOut(Path mca, int slot, Path mcc) throws IOException {
        try (FileChannel channel = FileChannel.open(mca, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            ByteBuffer entry = ByteBuffer.allocate(4);
            channel.read(entry, 4L * slot);
            long at = (entry.getInt(0) >>> 8) * 4096L;
            ByteBuffer head = ByteBuffer.allocate(5);
            channel.read(head, at);
            if ((head.get(4) & 128) != 0) {
                return; // it is large enough to be there already
            }
            ByteBuffer stream = ByteBuffer.allocate(head.getInt(0) - 1);
            channel.read(stream, at + 5);
            Files.write(mcc, stream.array());
            channel.write(ByteBuffer.allocate(5).putInt(1).put((byte) (head.get(4) | 128)).flip(), at);
        }
    }

    /** A server with Strata saves and deletes a few chunks. */
    private static void play(Subject s, int writes) throws IOException {
        WorldGuard.arm(s.world);
        try (RegionContainer region = RegionContainer.open(s.strata(), 0, 0, NO_SYNC)) {
            for (int i = 0; i < writes; i++) {
                int slot = s.slots[s.random.nextInt(s.slots.length)];
                if (s.random.nextInt(4) == 0) {
                    region.delete(slot & 31, slot >> 5, s.time++);
                    s.model.remove(slot);
                } else {
                    byte[] raw = s.payload(slot);
                    CodecId codec = s.random.nextInt(4) == 0 ? CodecId.RAW : CodecId.ZSTD;
                    region.write(slot & 31, slot >> 5, ChunkCodec.encode(raw, 0, raw.length, codec, 1, null), s.time);
                    s.model.put(slot, new Chunk(s.time++, raw));
                }
            }
        }
    }

    // ---- what a server reads ---------------------------------------------------------------------------------------

    private static TreeMap<Integer, Chunk> view(Path world) throws IOException {
        Path mca = file(world, REGION, 0, 0, "mca");
        Path strata = file(world, REGION, 0, 0, "strata");
        TreeMap<Integer, Chunk> view = new TreeMap<>();
        if (Files.exists(mca)) {
            try (AnvilRegionReader reader = AnvilRegionReader.open(mca);
                    RegionContainer region =
                            Files.exists(strata) ? RegionContainer.openReadOnly(strata, 0, 0) : null) {
                for (int slot : reader.presentIndexes().toArray()) {
                    // Readable even if the .strata covers it: the next convert or export would refuse the region else.
                    byte[] raw = reader.readRaw(slot & 31, slot >> 5);
                    if (region == null || region.entry(slot & 31, slot >> 5).isEmpty()) {
                        view.put(slot, new Chunk(reader.timestamp(slot & 31, slot >> 5), raw));
                    }
                }
                assertThat(reader.headerWarning()).isEmpty();
            }
        }
        if (Files.exists(strata)) {
            assertThat(WorldGuard.isArmed(world)).as("protected while it holds a .strata").isTrue();
            DictionaryStore dictionaries = DictionaryStore.forWorld(world);
            try (RegionContainer region = RegionContainer.openReadOnly(strata, 0, 0)) {
                assertThat(region.recoveryWarning()).isEmpty();
                for (int slot = 0; slot < 1024; slot++) {
                    Optional<ChunkEntry> entry = region.entry(slot & 31, slot >> 5);
                    if (entry.isPresent() && !entry.get().tombstone()) {
                        view.put(slot, new Chunk(entry.get().timestamp(),
                                ChunkCodec.decode(region.read(slot & 31, slot >> 5), dictionaries)));
                    }
                }
            }
        }
        return view;
    }

    // ---- runs ------------------------------------------------------------------------------------------------------

    /** Runs a command. At every step that it takes on the disk, the world is as a kill right then would leave it. */
    private static CliRun run(Subject s, Object... args) {
        s.history += " > " + String.join(" ", Stream.of(args).skip(1).map(String::valueOf).toList()) + " " + args[0];
        List<Path> killed = new ArrayList<>();
        Consumer<Path> step = file -> {
            try {
                Path copy = s.scratch.resolve("killed-" + s.copies++);
                TestWorlds.copyTree(s.world, copy);
                assertThat(view(copy)).as("%s, step %d (%s)", s.history, killed.size(), file.getFileName())
                        .isEqualTo(s.model);
                killed.add(copy);
            } catch (IOException e) {
                throw new UncheckedIOException(s.history + ": " + e.getMessage(), e);
            }
        };
        Object[] all = Stream.concat(Stream.of(args[0], s.world), Stream.of(args).skip(1)).toArray();
        CliRun run = CliRun.with(cli -> {
            ConvertCommand convert = CliRun.command(cli, "convert", ConvertCommand.class);
            ExportCommand export = CliRun.command(cli, "export", ExportCommand.class);
            Disk.Deleter deleter = file -> {
                boolean there = Files.deleteIfExists(file);
                step.accept(file);
                return there;
            };
            convert.beforeProof = step;
            convert.sync = step::accept;
            convert.folderSync = step::accept;
            convert.deleter = deleter;
            export.beforeProof = step;
            export.afterExternalMoved = step;
            export.sync = step::accept;
            export.folderSync = step::accept;
            export.deleter = deleter;
        }, all);
        assertThat(run.err()).doesNotContain("Expecting").doesNotContain(s.history);
        s.history += "=" + run.exit();
        if (!killed.isEmpty() && s.random.nextInt(2) == 0) {
            int step2 = s.random.nextInt(killed.size());
            s.history += " (killed at " + step2 + ")";
            s.world = killed.get(step2);
        }
        return run;
    }

    private static void story(Path scratch, long seed) throws IOException {
        Subject s = new Subject(scratch, seed);
        s.history = "seed " + seed;
        writeMca(s);
        if (s.random.nextBoolean()) {
            play(s, 1 + s.random.nextInt(8));
            for (int slot : s.slots) { // an .mcc that a killed run left: the .strata covers its chunk
                try (RegionContainer region = RegionContainer.openReadOnly(s.strata(), 0, 0)) {
                    if (s.random.nextBoolean() && !Files.exists(s.mcc(slot))
                            && region.entry(slot & 31, slot >> 5).isPresent()) {
                        Files.write(s.mcc(slot), new byte[] {4, 5, 6});
                    }
                }
            }
        }
        assertThat(view(s.world)).as(s.history).isEqualTo(s.model);

        for (int steps = s.random.nextInt(5); steps > 0; steps--) {
            switch (s.random.nextInt(5)) {
                case 0 -> {
                    play(s, 1 + s.random.nextInt(5));
                    s.history += " > play";
                }
                case 1 -> assertThat(run(s, "convert", "--level", "1", "--keep-original").exit()).as(s.history)
                        .isZero();
                case 2 -> assertThat(run(s, "convert", "--level", "1").exit()).as(s.history).isZero();
                case 3 -> mayRefuse(run(s, "export", "--keep-strata"), s);
                default -> mayRefuse(run(s, "export"), s);
            }
            assertThat(view(s.world)).as(s.history).isEqualTo(s.model);
        }

        CliRun convert = run(s, "convert", "--level", "1");
        assertThat(convert.exit()).as(s.history + convert.all()).isZero();
        CliRun verify = CliRun.of("verify", s.world);
        assertThat(verify.exit()).as(s.history + verify.all()).isZero();
        CliRun again = CliRun.of("convert", s.world); // that run may have been killed
        assertThat(again.exit()).as(s.history + again.all()).isZero();
        assertThat(view(s.world)).as(s.history).isEqualTo(s.model);
        for (String suffix : List.of(".mca", ".mcc", ".tmp")) {
            assertThat(TestWorlds.files(s.world, suffix)).as(s.history).isEmpty();
        }

        CliRun export = CliRun.of("export", s.world);
        assertThat(export.exit()).as(s.history + export.all()).isZero();
        assertThat(view(s.world)).as(s.history).isEqualTo(s.model);
        for (String suffix : List.of(".strata", ".tmp")) {
            assertThat(TestWorlds.files(s.world, suffix)).as(s.history).isEmpty();
        }
        assertThat(WorldGuard.isArmed(s.world)).as(s.history).isFalse();
        assertThat(TestWorlds.files(s.world, ".mcc")).as(s.history).hasSize((int) s.model.entrySet().stream()
                .filter(e -> e.getValue().bytes().length > 1_000_000).count());
    }

    /** Export refuses a region if a crash could leave an {@code .mcc} under a stub of another compression. */
    private static void mayRefuse(CliRun export, Subject s) {
        if (export.exit() != 0) {
            assertThat(export.err()).as(s.history).contains("convert");
        }
    }

    private static void stories(Path scratch, int from, int to) throws IOException {
        for (int seed = from; seed < to; seed++) {
            Path dir = Files.createDirectories(scratch.resolve("seed-" + seed));
            story(dir, seed);
            Disk.deleteTree(dir);
        }
    }

    @Test
    void whatAServerReadsNeverChanges(@TempDir Path scratch) throws IOException {
        stories(scratch, 0, 20);
    }

    @Test
    @Tag("exhaustive")
    void whatAServerReadsNeverChangesExhaustive(@TempDir Path scratch) throws IOException {
        stories(scratch, 20, 250);
    }

    // ---- one compression at a time ---------------------------------------------------------------------------------

    /** Every chunk of the region in one compression, inside the {@code .mca} and outside: there and back. */
    @Test
    void everyCompressionSurvivesConvertAndExport(@TempDir Path scratch) throws IOException {
        for (int version = GZIP; version <= LZ4; version++) {
            Path w = scratch.resolve("v" + version);
            TestWorlds.writeLevelDat(w);
            Path mca = file(w, REGION, 0, 0, "mca");
            Files.createDirectories(mca.getParent());
            TreeMap<Integer, Chunk> model = new TreeMap<>();
            try (AnvilRegionWriter writer = AnvilRegionWriter.create(mca)) {
                for (int slot = 0; slot < 4; slot++) {
                    byte[] raw = TestWorlds.payload(slot, "region", slot, 0);
                    writer.writeStored(slot, 0, version, TestWorlds.compress(version, raw), 5 + slot);
                    model.put(slot, new Chunk(5 + slot, raw));
                }
            }
            moveOut(mca, 1, mca.resolveSibling("c.1.0.mcc"));
            moveOut(mca, 3, mca.resolveSibling("c.3.0.mcc"));
            assertThat(view(w)).as("version " + version).isEqualTo(model);

            for (String[] command : new String[][] {{"convert"}, {"verify"}, {"export"}}) {
                CliRun run = CliRun.of(command[0], w);
                assertThat(run.exit()).as("version " + version + ": " + run.all()).isZero();
                assertThat(view(w)).as("version " + version + " after " + command[0]).isEqualTo(model);
            }
            assertThat(TestWorlds.files(w, ".mcc")).as("they fit into the .mca").isEmpty();
        }
    }
}
