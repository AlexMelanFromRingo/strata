package org.alex_melan.strata.format.anvil;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.channels.ClosedByInterruptException;
import java.nio.channels.ClosedChannelException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import org.alex_melan.strata.format.StrataFormatException;
import org.alex_melan.strata.format.nbt.ArrayTags.ByteArrayTag;
import org.alex_melan.strata.format.nbt.ArrayTags.IntArrayTag;
import org.alex_melan.strata.format.nbt.CompoundTag;
import org.alex_melan.strata.format.nbt.NbtIo;
import org.alex_melan.strata.format.nbt.NumericTags.IntTag;
import org.alex_melan.strata.format.nbt.NumericTags.LongTag;
import org.alex_melan.strata.format.nbt.StringTag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;

/**
 * Ruling R24: a header slot that leads to another chunk's data must never return that chunk, and never read as absent:
 * the chunks are located by the position their data names, as Paper does it. And F-I2: an interrupted read does not
 * leave the reader unusable for every other thread.
 */
class AnvilOverlapTest {

    /** Region r.1.-1: chunk (lx, lz) is world chunk (32 + lx, -32 + lz). */
    private static final int RX = 1;
    private static final int RZ = -1;

    private static byte[] nbt(CompoundTag root) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        NbtIo.writeNamedRoot(new DataOutputStream(bytes), "", root);
        return bytes.toByteArray();
    }

    /** Chunk data as Minecraft 1.18+ stores it: xPos/zPos at the root. */
    private static byte[] chunkAt(int localX, int localZ) throws IOException {
        return chunkAt(localX, localZ, 100);
    }

    private static byte[] chunkAt(int localX, int localZ, long lastUpdate) throws IOException {
        return chunkAt(localX, localZ, lastUpdate, 0);
    }

    private static byte[] chunkAt(int localX, int localZ, long lastUpdate, int padding) throws IOException {
        byte[] noise = new byte[padding];
        new Random(padding).nextBytes(noise);
        return nbt(new CompoundTag()
                .put("DataVersion", new IntTag(4750))
                .put("block_entities", new CompoundTag().put("xPos", new IntTag(7)).put("zPos", new IntTag(7)))
                .put("xPos", new IntTag(RX * 32 + localX))
                .put("zPos", new IntTag(RZ * 32 + localZ))
                .put("LastUpdate", new LongTag(lastUpdate))
                .put("noise", new ByteArrayTag(noise))
                .put("Status", new StringTag("minecraft:full")));
    }

    /** Chunk data as Minecraft before 1.18 (data version 2842) stored it: inside a Level compound. */
    private static byte[] legacyChunkAt(int localX, int localZ) throws IOException {
        return nbt(new CompoundTag()
                .put("DataVersion", new IntTag(2730))
                .put("Level", new CompoundTag()
                        .put("xPos", new IntTag(RX * 32 + localX))
                        .put("zPos", new IntTag(RZ * 32 + localZ))));
    }

    private static byte[] entitiesAt(int localX, int localZ) throws IOException {
        return entitiesAt(localX, localZ, 0);
    }

    private static byte[] entitiesAt(int localX, int localZ, int version) throws IOException {
        return nbt(new CompoundTag()
                .put("DataVersion", new IntTag(4750))
                .put("version", new IntTag(version))
                .put("Position", new IntArrayTag(new int[] {RX * 32 + localX, RZ * 32 + localZ})));
    }

    private static byte[] poi() throws IOException {
        return nbt(new CompoundTag().put("DataVersion", new IntTag(4750)).put("Sections", new CompoundTag()));
    }

    /**
     * Slot B = (1, 0) holds {@code b}; slot A = (0, 0) points at B's sectors (its own data {@code a} sits in sectors no
     * slot refers to any more). Written into {@code <dir>/<folder>/r.1.-1.mca}.
     */
    private static Path aPointsAtB(Path dir, String folder, byte[] a, byte[] b) throws IOException {
        Path mca = Files.createDirectories(dir.resolve(folder)).resolve("r.1.-1.mca");
        new McaBuilder()
                .chunk(0, 0, 3, a, 1) // sectors 2..: A's real data
                .chunk(1, 0, 3, b, 2) // B's
                .headerEntry(0, 0, 2 + sectorsOf(a), sectorsOf(b), 1) // A -> B's sectors
                .writeTo(mca);
        return mca;
    }

    private static int sectorsOf(byte[] stream) {
        return (stream.length + 5 + McaBuilder.SECTOR - 1) / McaBuilder.SECTOR;
    }

    @Test
    void aChunkWhoseSlotLeadsToAnotherChunkIsFoundWhereItsDataIs(@TempDir Path dir) throws IOException {
        byte[] a = chunkAt(0, 0);
        byte[] b = chunkAt(1, 0);
        Path mca = aPointsAtB(dir, "region", a, b);
        byte[] file = Files.readAllBytes(mca);

        try (AnvilRegionReader r = AnvilRegionReader.open(mca)) {
            assertThat(r.headerWarning()).as("overlapping sectors are seen at once").isPresent().get().asString()
                    .contains(mca.toString()).contains("(0, 0)").contains("(1, 0)").contains("share sectors");
            assertThat(r.readRaw(0, 0)).isEqualTo(a);
            assertThat(r.readRaw(1, 0)).isEqualTo(b);
            assertThat(r.storage(0, 0)).isEqualTo(new AnvilRegionReader.Storage(3, false));
            assertThat(r.presentIndexes().toArray()).containsExactly(0, 1);
        }
        assertThat(mca).as("nothing is repaired on disk").hasBinaryContent(file);
    }

    @Test
    void aChunkWhoseDataIsNowhereIsAnErrorAndNotAbsent(@TempDir Path dir) throws IOException {
        byte[] b = chunkAt(1, 0);
        Path mca = aPointsAtB(dir, "region", "overwritten".getBytes(), b);

        try (AnvilRegionReader r = AnvilRegionReader.open(mca)) {
            assertThat(r.has(0, 0)).isTrue();
            assertThat(r.readRaw(1, 0)).as("B's data names B").isEqualTo(b);
            assertThat(r.storage(1, 0)).isNotNull();
            for (Executable read : List.<Executable>of(() -> r.readRaw(0, 0), () -> r.storage(0, 0))) {
                assertThatThrownBy(read::execute)
                        .isInstanceOf(StrataFormatException.class)
                        .hasMessageContaining("(0, 0)")
                        .hasMessageContaining("[33, -32]") // B, the chunk that is there instead
                        .hasMessageContaining("whole file");
            }
            assertThat(r.headerWarning().orElseThrow()).contains("Not found").contains("(0, 0)");
        }
    }

    @Test
    void aSlotThatLeadsToAnotherChunkWithoutAnOverlapIsNoticedWhenItIsRead(@TempDir Path dir) throws IOException {
        // A's own entry was wiped, B's leads to A: no two slots share sectors
        byte[] a = chunkAt(0, 0);
        byte[] b = chunkAt(1, 0);
        for (byte[] bInFile : new byte[][] {b, "overwritten".getBytes()}) {
            Path mca = Files.createDirectories(dir.resolve("region")).resolve("r.1.-1.mca");
            new McaBuilder().chunk(0, 0, 3, a, 1).chunk(1, 0, 3, bInFile, 2)
                    .headerEntry(1, 0, 2, 1, 2).headerEntry(0, 0, 0, 0, 0).writeTo(mca);

            try (AnvilRegionReader r = AnvilRegionReader.open(mca)) {
                assertThat(r.headerWarning()).isEmpty();
                assertThat(r.has(0, 0)).as("nothing is known yet").isFalse();

                if (bInFile == b) {
                    assertThat(r.readRaw(1, 0)).isEqualTo(b);
                } else {
                    assertThatThrownBy(() -> r.readRaw(1, 0)).isInstanceOf(StrataFormatException.class);
                }

                assertThat(r.headerWarning().orElseThrow()).contains("not listed").contains("(0, 0)");
                assertThat(r.presentIndexes().toArray()).containsExactly(0, 1);
                assertThat(r.readRaw(0, 0)).isEqualTo(a);
            }
        }
    }

    @Test
    void theNewestVersionOfAChunkCounts(@TempDir Path dir) throws IOException {
        Path mca = Files.createDirectories(dir.resolve("region")).resolve("r.1.-1.mca");
        byte[] newest = chunkAt(0, 0, 300);
        byte[] first = chunkAt(2, 0, 100, 1);
        byte[] listed = chunkAt(2, 0, 100, 2);
        byte[] last = chunkAt(2, 0, 100, 3);
        McaBuilder builder = new McaBuilder()
                .chunk(0, 0, 2, McaBuilder.zlib(chunkAt(0, 0, 200)), 1) // sector 2
                .chunk(0, 0, 1, McaBuilder.gzip(newest), 1) // 3
                .chunk(0, 0, 4, McaBuilder.lz4(chunkAt(0, 0, 100)), 1) // 4
                .chunk(2, 0, 3, first, 1) // 5
                .chunk(2, 0, 3, listed, 1) // 6
                .chunk(2, 0, 3, last, 1) // 7
                .headerEntry(0, 0, 4, 1, 1).headerEntry(1, 0, 4, 1, 1); // (1, 0) leads there, too: a damaged header
        builder.headerEntry(2, 0, 6, 1, 1).writeTo(mca);
        try (AnvilRegionReader r = AnvilRegionReader.open(mca)) {
            assertThat(r.readRaw(0, 0)).isEqualTo(newest);
            assertThat(r.readRaw(2, 0)).as("between equals the header decides").isEqualTo(listed);
        }

        builder.headerEntry(2, 0, 4, 1, 1).writeTo(mca);
        try (AnvilRegionReader r = AnvilRegionReader.open(mca)) {
            assertThat(r.readRaw(2, 0)).as("else the last one, as in Paper").isEqualTo(last);
        }
    }

    @Test
    void externalChunksTakePartWithTheirOwnPositionAndTime(@TempDir Path dir) throws IOException {
        Path folder = Files.createDirectories(dir.resolve("region"));
        Path mca = folder.resolve("r.1.-1.mca");
        byte[] external = chunkAt(0, 0, 200);
        new McaBuilder()
                .chunk(3, 0, 3, chunkAt(3, 0), 1) // sector 2
                .chunk(0, 0, 3, chunkAt(0, 0, 100), 1) // 3: an older version inside the file
                .chunk(1, 0, 3, chunkAt(1, 0, 300), 1) // 4: newer than its .mcc
                .headerEntry(0, 0, 2, 1, 1).headerEntry(1, 0, 2, 1, 1).headerEntry(2, 0, 2, 1, 1).writeTo(mca);
        Files.write(folder.resolve("c.32.-32.mcc"), McaBuilder.gzip(external)); // which compression is not known
        Files.write(folder.resolve("c.33.-32.mcc"), McaBuilder.zlib(chunkAt(1, 0, 299)));
        Files.write(folder.resolve("c.34.-32.mcc"), McaBuilder.zlib(chunkAt(9, 9, 999))); // another chunk's data

        try (AnvilRegionReader r = AnvilRegionReader.open(mca)) {
            assertThat(r.readRaw(0, 0)).isEqualTo(external);
            assertThat(r.storage(0, 0)).isEqualTo(new AnvilRegionReader.Storage(1, true));
            assertThat(r.readRaw(1, 0)).isEqualTo(chunkAt(1, 0, 300));
            assertThat(r.storage(1, 0)).isEqualTo(new AnvilRegionReader.Storage(3, false));
            assertThatThrownBy(() -> r.readRaw(2, 0)).isInstanceOf(StrataFormatException.class);
            assertThat(r.readRaw(3, 0)).isEqualTo(chunkAt(3, 0));
            assertThat(r.has(9, 9)).isFalse();
        }
    }

    @Test
    void anExternalFileWithTheDataOfAnotherChunkIsNotReturned(@TempDir Path dir) throws IOException {
        Path folder = Files.createDirectories(dir.resolve("region"));
        Path mca = new McaBuilder().chunk(0, 0, 2 | 128, new byte[0], 1).writeTo(folder.resolve("r.1.-1.mca"));
        Files.write(folder.resolve("c.32.-32.mcc"), McaBuilder.zlib(chunkAt(1, 0)));

        try (AnvilRegionReader r = AnvilRegionReader.open(mca)) {
            assertThatThrownBy(() -> r.readRaw(0, 0)).isInstanceOf(StrataFormatException.class)
                    .hasMessageContaining("[33, -32]");
            assertThat(r.has(0, 0)).isTrue();
        }
    }

    @Test
    void legacyChunkDataNamesItsPositionInsideLevel(@TempDir Path dir) throws IOException {
        byte[] a = legacyChunkAt(0, 0);
        byte[] b = legacyChunkAt(1, 0);
        Path mca = aPointsAtB(dir, "region", a, b);

        try (AnvilRegionReader r = AnvilRegionReader.open(mca)) {
            assertThat(r.readRaw(0, 0)).isEqualTo(a);
            assertThat(r.readRaw(1, 0)).isEqualTo(b);
        }
    }

    @Test
    void entityDataIsLocatedByItsPosition(@TempDir Path dir) throws IOException {
        byte[] a = entitiesAt(0, 0);
        byte[] b = entitiesAt(1, 0);
        Path mca = aPointsAtB(dir, "entities", a, b);

        try (AnvilRegionReader r = AnvilRegionReader.open(mca)) {
            assertThat(r.readRaw(0, 0)).isEqualTo(a);
            assertThat(r.readRaw(1, 0)).isEqualTo(b);
        }
    }

    /** Entity data does not say when it was saved: an old version would bring dead or moved entities back. */
    @Test
    void severalVersionsOfEntitiesAreOnlyReadWhereTheHeaderLeads(@TempDir Path dir) throws IOException {
        Path mca = Files.createDirectories(dir.resolve("entities")).resolve("r.1.-1.mca");
        byte[] old = entitiesAt(0, 0, 1);
        byte[] current = entitiesAt(0, 0, 2);
        McaBuilder builder = new McaBuilder()
                .chunk(0, 0, 3, old, 1) // sector 2
                .chunk(0, 0, 3, current, 1) // 3
                .chunk(0, 0, 3, old, 1) // 4
                .chunk(1, 0, 3, entitiesAt(1, 0), 1) // 5
                .chunk(1, 0, 3, entitiesAt(1, 0), 1) // 6: the same version once more
                .headerEntry(2, 0, 5, 1, 1).headerEntry(1, 0, 5, 1, 1);

        builder.headerEntry(0, 0, 3, 1, 1).writeTo(mca);
        try (AnvilRegionReader r = AnvilRegionReader.open(mca)) {
            assertThat(r.readRaw(0, 0)).isEqualTo(current);
        }
        builder.headerEntry(0, 0, 5, 1, 1).headerEntry(1, 0, 0, 0, 0).writeTo(mca);
        try (AnvilRegionReader r = AnvilRegionReader.open(mca)) {
            assertThatThrownBy(() -> r.readRaw(0, 0)).isInstanceOf(StrataFormatException.class)
                    .hasMessageContaining("several versions").hasMessageContaining("(0, 0)");
            assertThat(r.readRaw(1, 0)).isEqualTo(entitiesAt(1, 0));
        }
    }

    @Test
    void dataThatDoesNotSayWhoseItIsStaysWhereTheHeaderHasIt(@TempDir Path dir) throws IOException {
        Path mca = Files.createDirectories(dir.resolve("region")).resolve("r.1.-1.mca");
        byte[] nameless = nbt(new CompoundTag().put("DataVersion", new IntTag(4750)));
        byte[] elsewhere = nbt(new CompoundTag().put("DataVersion", new IntTag(4750))
                .put("xPos", new IntTag(5000)).put("zPos", new IntTag(5000))); // a region file that was renamed
        byte[] notNbt = {1, 2, 3, 4, 5, 6, 7};
        McaBuilder builder = new McaBuilder()
                .chunk(5, 0, 3, nameless, 1).chunk(6, 0, 3, elsewhere, 1).chunk(7, 0, 2, McaBuilder.zlib(notNbt), 1)
                .chunk(0, 0, 3, chunkAt(0, 0), 1);
        for (boolean damaged : new boolean[] {false, true}) {
            if (damaged) {
                builder.headerEntry(1, 0, 5, 1, 1).headerEntry(8, 0, 2, 1, 1);
            }
            builder.writeTo(mca);
            try (AnvilRegionReader r = AnvilRegionReader.open(mca)) {
                assertThat(r.headerWarning().isPresent()).isEqualTo(damaged);
                assertThat(r.readRaw(6, 0)).isEqualTo(elsewhere);
                assertThat(r.readRaw(7, 0)).isEqualTo(notNbt);
                assertThat(r.readRaw(0, 0)).isEqualTo(chunkAt(0, 0));
                if (damaged) { // two slots claim the nameless chunk
                    assertThatThrownBy(() -> r.readRaw(5, 0)).hasMessageContaining("overlapping allocation");
                    assertThatThrownBy(() -> r.readRaw(8, 0)).hasMessageContaining("overlapping allocation");
                } else {
                    assertThat(r.readRaw(5, 0)).isEqualTo(nameless);
                }
                assertThat(r.headerWarning().isPresent()).isEqualTo(damaged);
            }
        }
    }

    /** Whatever the header says, a slot reads as its own chunk or fails; what the file holds is found. */
    @Test
    void noHeaderMakesASlotReturnAnotherChunk(@TempDir Path dir) throws IOException {
        for (String folder : List.of("region", "entities")) {
            Path mca = Files.createDirectories(dir.resolve(folder)).resolve("r.1.-1.mca");
            for (int seed = 0; seed < 300; seed++) {
                Random random = new Random(seed);
                McaBuilder builder = new McaBuilder();
                Map<Integer, byte[]> chunks = new TreeMap<>();
                List<int[]> places = new ArrayList<>();
                int sector = 2;
                for (int i = 0; i < 12; i++) {
                    int slot = random.nextInt(1024);
                    if (chunks.containsKey(slot)) {
                        continue;
                    }
                    byte[] data = folder.equals("region")
                            ? chunkAt(slot % 32, slot / 32, 100, random.nextInt(9000))
                            : entitiesAt(slot % 32, slot / 32, i);
                    chunks.put(slot, data);
                    builder.chunk(slot % 32, slot / 32, 3, data, 1);
                    places.add(new int[] {sector, sectorsOf(data)});
                    sector += sectorsOf(data);
                }
                Set<Integer> listed = new TreeSet<>(chunks.keySet());
                for (int damage = 1 + random.nextInt(6); damage > 0; damage--) { // damaged entries of the header
                    int slot = random.nextInt(4) == 0 ? random.nextInt(1024)
                            : List.copyOf(chunks.keySet()).get(random.nextInt(chunks.size()));
                    int[] place = switch (random.nextInt(3)) {
                        case 0 -> places.get(random.nextInt(places.size()));
                        case 1 -> new int[] {random.nextInt(sector + 3), random.nextInt(256)};
                        default -> new int[] {0, 0};
                    };
                    builder.headerEntry(slot % 32, slot / 32, place[0], place[1], 1);
                    if (place[0] != 0 || place[1] != 0) {
                        listed.add(slot);
                    } else {
                        listed.remove(slot);
                    }
                }
                builder.writeTo(mca);
                try (AnvilRegionReader r = AnvilRegionReader.open(mca)) {
                    for (int pass = 0; pass < 2; pass++) {
                        for (int slot = 0; slot < 1024; slot++) {
                            byte[] want = chunks.get(slot);
                            String what = folder + " seed " + seed + " slot " + slot + " pass " + pass;
                            byte[] have;
                            try {
                                have = r.readRaw(slot % 32, slot / 32);
                            } catch (StrataFormatException e) {
                                assertThat(listed).as(what).contains(slot);
                                assertThat(want == null || r.headerWarning().isEmpty()).as(what + ": " + e).isTrue();
                                continue;
                            }
                            if (have == null) {
                                assertThat(listed).as(what).doesNotContain(slot);
                                assertThat(want == null || r.headerWarning().isEmpty()).as(what).isTrue();
                            } else {
                                assertThat(have).as(what).isEqualTo(want);
                            }
                        }
                    }
                }
            }
        }
    }

    /** Servers before Minecraft 1.15 (Spigot) kept big chunks inside the file, with a sector count of 255. */
    @Test
    void aChunkOfMoreThan255SectorsInsideTheFileIsRead(@TempDir Path dir) throws IOException {
        Path mca = Files.createDirectories(dir.resolve("region")).resolve("r.1.-1.mca");
        byte[] big = chunkAt(0, 0, 100, 1_500_000);
        McaBuilder builder = new McaBuilder().chunk(0, 0, 3, big, 1).chunk(1, 0, 3, chunkAt(1, 0), 1)
                .headerEntry(0, 0, 2, 255, 1);
        builder.writeTo(mca);
        try (AnvilRegionReader r = AnvilRegionReader.open(mca)) {
            assertThat(r.readRaw(0, 0)).isEqualTo(big);
            assertThat(r.headerWarning()).isEmpty();
        }

        builder.headerEntry(2, 0, 2 + 300, 1, 1).writeTo(mca); // into the sectors beyond the 255
        try (AnvilRegionReader r = AnvilRegionReader.open(mca)) {
            assertThat(r.headerWarning().orElseThrow()).contains("share sectors");
            assertThat(r.readRaw(0, 0)).isEqualTo(big);
            assertThat(r.readRaw(1, 0)).isEqualTo(chunkAt(1, 0));
            assertThatThrownBy(() -> r.readRaw(2, 0)).isInstanceOf(StrataFormatException.class);
        }
    }

    @Test
    void poiDataNamesNoPositionSoEveryOverlappingSlotThrows(@TempDir Path dir) throws IOException {
        Path mca = aPointsAtB(dir, "poi", poi(), poi());

        try (AnvilRegionReader r = AnvilRegionReader.open(mca)) {
            assertThatThrownBy(() -> r.readRaw(0, 0)).hasMessageContaining("overlapping allocation");
            assertThatThrownBy(() -> r.readRaw(1, 0)).hasMessageContaining("overlapping allocation");
            assertThatThrownBy(() -> r.storage(1, 0)).hasMessageContaining("overlapping allocation");
        }
    }

    @Test
    void anOverlapInAFolderOfUnknownTypeCannotBeResolved(@TempDir Path dir) throws IOException {
        Path mca = aPointsAtB(dir, "elsewhere", chunkAt(0, 0), chunkAt(1, 0));

        try (AnvilRegionReader r = AnvilRegionReader.open(mca)) {
            assertThatThrownBy(() -> r.readRaw(1, 0)).hasMessageContaining("overlapping allocation");
        }
    }

    @Test
    void aPartialOverlapIsAnOverlapToo(@TempDir Path dir) throws IOException {
        byte[] big = nbt(new CompoundTag()
                .put("xPos", new IntTag(RX * 32))
                .put("zPos", new IntTag(RZ * 32))
                .put("pad", new ByteArrayTag(new byte[6000]))
                .put("DataVersion", new IntTag(4750)));
        byte[] c = chunkAt(2, 0);
        Path mca = Files.createDirectories(dir.resolve("region")).resolve("r.1.-1.mca");
        new McaBuilder()
                .chunk(0, 0, 3, big, 1) // sectors 2, 3
                .chunk(2, 0, 3, c, 1) // sector 4
                .headerEntry(2, 0, 3, 2, 1) // C -> sectors 3, 4: overlaps the second sector of A
                .writeTo(mca);

        try (AnvilRegionReader r = AnvilRegionReader.open(mca)) {
            assertThat(r.readRaw(0, 0)).as("A's data names A").isEqualTo(big);
            assertThat(r.readRaw(2, 0)).as("found one sector further on").isEqualTo(c);
        }
    }

    @Test
    void slotsThatDoNotOverlapAreNotDecodedToBeChecked(@TempDir Path dir) throws IOException {
        Path mca = Files.createDirectories(dir.resolve("poi")).resolve("r.1.-1.mca");
        byte[] data = poi();
        new McaBuilder().chunk(0, 0, 3, data, 1).chunk(1, 0, 3, data, 1).writeTo(mca);

        try (AnvilRegionReader r = AnvilRegionReader.open(mca)) {
            assertThat(r.readRaw(0, 0)).isEqualTo(data);
            assertThat(r.readRaw(1, 0)).isEqualTo(data);
        }
    }

    // --- F-I2: an interrupt closes the shared channel; the reader opens it again for the next caller ---

    @Test
    void aReadInterruptedOnOneThreadDoesNotBreakReadsOnOthers(@TempDir Path dir) throws Exception {
        byte[] b = chunkAt(1, 0);
        Path mca = Files.createDirectories(dir.resolve("region")).resolve("r.1.-1.mca");
        new McaBuilder().chunk(0, 0, 3, chunkAt(0, 0), 1).chunk(1, 0, 3, b, 1).writeTo(mca);

        try (AnvilRegionReader r = AnvilRegionReader.open(mca)) {
            AtomicReference<Throwable> interrupted = new AtomicReference<>();
            Thread t = new Thread(() -> {
                Thread.currentThread().interrupt(); // the next channel I/O of this thread closes the channel
                try {
                    r.readRaw(0, 0);
                } catch (Throwable e) {
                    interrupted.set(e);
                }
            });
            t.start();
            t.join();
            assertThat(interrupted.get()).isInstanceOf(ClosedByInterruptException.class);

            assertThat(CompletableFuture.supplyAsync(() -> {
                try {
                    return r.readRaw(1, 0);
                } catch (IOException e) {
                    throw new RuntimeException(e);
                }
            }).get()).isEqualTo(b);
            assertThat(r.readRaw(0, 0)).isEqualTo(chunkAt(0, 0));
            assertThat(r.storage(1, 0)).isNotNull();
        }
    }

    @Test
    void aClosedReaderIsNotReopened(@TempDir Path dir) throws IOException {
        Path mca = Files.createDirectories(dir.resolve("region")).resolve("r.1.-1.mca");
        new McaBuilder().chunk(0, 0, 3, chunkAt(0, 0), 1).writeTo(mca);
        AnvilRegionReader r = AnvilRegionReader.open(mca);
        r.close();

        assertThatThrownBy(() -> r.readRaw(0, 0)).isInstanceOf(ClosedChannelException.class);
    }

    @Test
    void aFileReplacedWhileTheChannelWasClosedIsNotReadThroughTheOldHeader(@TempDir Path dir) throws Exception {
        Path mca = Files.createDirectories(dir.resolve("region")).resolve("r.1.-1.mca");
        new McaBuilder().chunk(0, 0, 3, chunkAt(0, 0), 1).writeTo(mca);
        try (AnvilRegionReader r = AnvilRegionReader.open(mca)) {
            Path other = dir.resolve("other.mca");
            new McaBuilder().chunk(5, 5, 3, chunkAt(5, 5), 1).chunk(0, 0, 3, chunkAt(0, 0), 1).writeTo(other);
            Files.move(other, mca, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            CountDownLatch done = new CountDownLatch(1);
            Thread t = new Thread(() -> {
                Thread.currentThread().interrupt();
                try {
                    r.readRaw(0, 0);
                } catch (IOException e) {
                    // closed by the interrupt
                } finally {
                    done.countDown();
                }
            });
            t.start();
            done.await();
            t.join();

            org.junit.jupiter.api.Assumptions.assumeTrue(
                    Files.readAttributes(mca, java.nio.file.attribute.BasicFileAttributes.class).fileKey() != null);
            assertThatThrownBy(() -> r.readRaw(0, 0))
                    .isInstanceOf(IOException.class)
                    .hasMessageContaining("replaced");
        }
    }
}
