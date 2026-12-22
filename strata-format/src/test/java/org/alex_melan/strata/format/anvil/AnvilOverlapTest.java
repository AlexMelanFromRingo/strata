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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import org.alex_melan.strata.format.StrataFormatException;
import org.alex_melan.strata.format.nbt.ArrayTags.IntArrayTag;
import org.alex_melan.strata.format.nbt.CompoundTag;
import org.alex_melan.strata.format.nbt.NbtIo;
import org.alex_melan.strata.format.nbt.NumericTags.IntTag;
import org.alex_melan.strata.format.nbt.StringTag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Ruling R24 (F-I1): a header slot that points at sectors another slot also uses must never return the other chunk;
 * only the slot whose data names it as its position may read them. And F-I2: an interrupted read does not leave the
 * reader unusable for every other thread.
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
        return nbt(new CompoundTag()
                .put("DataVersion", new IntTag(4750))
                .put("xPos", new IntTag(RX * 32 + localX))
                .put("zPos", new IntTag(RZ * 32 + localZ))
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
        return nbt(new CompoundTag()
                .put("DataVersion", new IntTag(4750))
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
    void theOwnerOfSharedChunkSectorsReadsThemAndTheOtherSlotThrows(@TempDir Path dir) throws IOException {
        byte[] b = chunkAt(1, 0);
        Path mca = aPointsAtB(dir, "region", chunkAt(0, 0), b);

        try (AnvilRegionReader r = AnvilRegionReader.open(mca)) {
            assertThat(r.has(0, 0)).isTrue();
            assertThat(r.readRaw(1, 0)).as("B's data names B").isEqualTo(b);
            assertThat(r.storage(1, 0)).isNotNull();
            assertThatThrownBy(() -> r.readRaw(0, 0))
                    .isInstanceOf(StrataFormatException.class)
                    .hasMessageContaining("overlapping allocation")
                    .hasMessageContaining("(0, 0)")
                    .hasMessageContaining("(1, 0)");
            assertThatThrownBy(() -> r.storage(0, 0))
                    .isInstanceOf(StrataFormatException.class)
                    .hasMessageContaining("overlapping allocation");
        }
    }

    @Test
    void legacyChunkDataNamesItsPositionInsideLevel(@TempDir Path dir) throws IOException {
        byte[] b = legacyChunkAt(1, 0);
        Path mca = aPointsAtB(dir, "region", legacyChunkAt(0, 0), b);

        try (AnvilRegionReader r = AnvilRegionReader.open(mca)) {
            assertThat(r.readRaw(1, 0)).isEqualTo(b);
            assertThatThrownBy(() -> r.readRaw(0, 0)).hasMessageContaining("overlapping allocation");
        }
    }

    @Test
    void entityDataIsCheckedByItsPosition(@TempDir Path dir) throws IOException {
        byte[] b = entitiesAt(1, 0);
        Path mca = aPointsAtB(dir, "entities", entitiesAt(0, 0), b);

        try (AnvilRegionReader r = AnvilRegionReader.open(mca)) {
            assertThat(r.readRaw(1, 0)).isEqualTo(b);
            assertThatThrownBy(() -> r.readRaw(0, 0)).hasMessageContaining("overlapping allocation");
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
                .put("pad", new org.alex_melan.strata.format.nbt.ArrayTags.ByteArrayTag(new byte[6000]))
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
            assertThatThrownBy(() -> r.readRaw(2, 0)).isInstanceOf(StrataFormatException.class);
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
