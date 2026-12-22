package org.alex_melan.strata.format.container;

import static org.alex_melan.strata.format.container.RegionContainerCrashTest.flipByte;
import static org.alex_melan.strata.format.container.RegionContainerTest.randomChunk;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import org.alex_melan.strata.format.StrataFormatException;
import org.alex_melan.strata.format.codec.EncodedChunk;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A region file that lost its end after it was closed: cut short by a copy, or with its last blocks damaged. The
 * checkpoint that the file header points to was forced to disk before the header, so a file that ends in front of it,
 * or holds nothing intact from some place in front of it on, was not left like that by a crash: chunks are missing, and
 * they must not read as chunks that never existed.
 */
class LostEndTest {

    private static final int HEADER = 64;
    private static final int RECORD = 32;
    private static final int CHUNKS = 5;
    private static final ContainerOptions SYNC = ContainerOptions.DEFAULT;
    private static final ContainerOptions NO_SYNC = new ContainerOptions(false, 256, 0.25, 262_144);

    /** For the sweeps: nothing is lost here, and forcing hundreds of files would take all the time. */
    private static final RegionContainer.ChannelFactory UNFORCED =
            (file, options) -> new ForwardingChannel(FileChannel.open(file, options)) {
                @Override
                public void force(boolean metaData) {}
            };

    /** A region file with the chunks {@code (i, 0) = chunks[i]}, cleanly closed. */
    private record Region(byte[] bytes, EncodedChunk[] chunks, int[] offsets, int checkpoint) {}

    private static Region closedRegion(Path file, ContainerOptions options, int bodyBytes) throws IOException {
        EncodedChunk[] chunks = new EncodedChunk[CHUNKS];
        int[] offsets = new int[CHUNKS];
        try (RegionContainer region = RegionContainer.open(file, 0, 0, options)) {
            for (int i = 0; i < CHUNKS; i++) {
                chunks[i] = randomChunk(i + 1, bodyBytes);
                region.write(i, 0, chunks[i], 1000 + i);
                offsets[i] = (int) region.entry(i, 0).orElseThrow().offset();
            }
        }
        return new Region(Files.readAllBytes(file), chunks, offsets, (int) CheckpointTest.checkpointOffset(file));
    }

    private static byte[] zeroed(byte[] bytes, int from, int to) {
        byte[] damaged = bytes.clone();
        Arrays.fill(damaged, from, to, (byte) 0);
        return damaged;
    }

    @Test
    void aFileThatLostItsEndIsRefused(@TempDir Path dir) throws IOException {
        for (ContainerOptions options : List.of(SYNC, NO_SYNC)) {
            Path file = dir.resolve(options.sync() ? "sync.strata" : "nosync.strata");
            Region region = closedRegion(file, options, 900);
            byte[] all = region.bytes();
            int[] at = region.offsets();
            Map<String, byte[]> damages = new TreeMap<>();
            damages.put("the last record and the checkpoint zeroed", zeroed(all, at[4], all.length));
            damages.put("the last two records and the checkpoint zeroed", zeroed(all, at[3], all.length));
            damages.put("every record zeroed", zeroed(all, HEADER, all.length));
            damages.put("cut in front of the checkpoint", Arrays.copyOf(all, region.checkpoint()));
            damages.put("cut in the last record", Arrays.copyOf(all, at[4] + 100));
            damages.put("cut in front of the last record", Arrays.copyOf(all, at[4]));
            damages.put("cut in half", Arrays.copyOf(all, all.length / 2));
            damages.put("cut to the bare header", Arrays.copyOf(all, HEADER));
            damages.forEach((name, bytes) -> {
                String as = name + ", sync " + options.sync();
                try {
                    Files.write(file, bytes);
                    assertThatThrownBy(() -> RegionContainer.openReadOnly(file, 0, 0).close()).as(as)
                            .isInstanceOf(StrataFormatException.class)
                            .hasMessageContaining(file.toString())
                            .hasMessageContaining("offset " + region.checkpoint())
                            .hasMessageContaining("strata-cli salvage");
                    assertThatThrownBy(() -> RegionContainer.open(file, 0, 0, options).close()).as(as)
                            .isInstanceOf(StrataFormatException.class)
                            .hasMessageContaining("strata-cli salvage");
                    assertThat(file).as(as + ": left alone").hasBinaryContent(bytes);
                } catch (IOException e) {
                    throw new AssertionError(as, e);
                }
            });
        }
    }

    /** Wherever the end is lost: every chunk reads as it was, or as an error, or the file is refused. */
    @Test
    void noChunkOfAFileThatLostItsEndVanishesSilently(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("r.0.0.strata");
        Region region = closedRegion(file, SYNC, 20);
        byte[] all = region.bytes();
        int opened = 0;
        for (int from = HEADER; from < all.length; from++) {
            for (byte[] damaged : List.of(Arrays.copyOf(all, from), zeroed(all, from, all.length))) {
                String as = (damaged.length < all.length ? "cut at " : "zeroed from ") + from;
                Files.write(file, damaged);
                try (RegionContainer read = RegionContainer.openReadOnly(file, 0, 0, UNFORCED)) {
                    for (int i = 0; i < CHUNKS; i++) {
                        assertThat(read.read(i, 0)).as(as + ", chunk " + i).isEqualTo(region.chunks()[i]);
                    }
                    assertThat(read.recoveryWarning().isPresent() || Arrays.equals(damaged, all)).as(as + " is noted")
                            .isTrue();
                    opened++;
                } catch (StrataFormatException e) {
                    assertThat(from).as(as + " is refused: " + e.getMessage()).isLessThanOrEqualTo(region.checkpoint());
                }
            }
        }
        assertThat(opened).as("a file whose checkpoint alone is damaged opens").isPositive();
    }

    /** {@code verify} may look at a region while a server writes to it: the file is longer than a moment ago. */
    @Test
    void aFileThatGrowsWhileItIsOpenedWasNotCutShort(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("r.0.0.strata");
        Region region = closedRegion(file, SYNC, 100);
        RegionContainer.ChannelFactory growing = (path, options) -> new ForwardingChannel(
                FileChannel.open(path, options)) {
            private boolean headerRead;

            @Override
            public int read(java.nio.ByteBuffer dst, long position) throws IOException {
                headerRead |= position == 0;
                return super.read(dst, position);
            }

            @Override
            public long size() throws IOException {
                return headerRead ? super.size() : region.checkpoint();
            }
        };
        try (RegionContainer read = RegionContainer.openReadOnly(file, 0, 0, growing)) {
            assertThat(read.read(4, 0)).isEqualTo(region.chunks()[4]);
            assertThat(read.recoveryWarning()).isEmpty();
        }
        assertThat(RegionSalvage.examine(file, 0, 0, growing).complete()).isTrue();
    }

    @Test
    void aDamagedCheckpointIsSaidAndReplaced(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("r.0.0.strata");
        Region region = closedRegion(file, SYNC, 300);
        flipByte(file, region.checkpoint() + RECORD + 3);
        byte[] damaged = Files.readAllBytes(file);

        try (RegionContainer read = RegionContainer.openReadOnly(file, 0, 0)) {
            assertThat(read.recoveryWarning().orElseThrow()).contains(file.toString(),
                    "checkpoint at offset " + region.checkpoint(), "damaged");
        }
        assertThat(file).hasBinaryContent(damaged);

        try (RegionContainer write = RegionContainer.open(file, 0, 0, SYNC)) {
            assertThat(write.recoveryWarning()).isPresent();
        }
        try (RegionContainer read = RegionContainer.openReadOnly(file, 0, 0)) {
            assertThat(read.recoveryWarning()).as("a new checkpoint was written").isEmpty();
            for (int i = 0; i < CHUNKS; i++) {
                assertThat(read.read(i, 0)).isEqualTo(region.chunks()[i]);
            }
        }
    }

    /**
     * A damaged checkpoint at the end of the file is cut off before the next append. A crash at any point of that must
     * not leave a header that points past the end of the file: it would be refused although nothing is lost.
     */
    @Test
    void aPowerLossWhileADamagedCheckpointIsReplacedLosesNothing(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("r.0.0.strata");
        Path image = dir.resolve("image.strata");
        for (ContainerOptions options : List.of(SYNC, NO_SYNC)) {
            Files.deleteIfExists(file);
            Region region = closedRegion(file, options, 100);
            flipByte(file, region.checkpoint() + 5); // its header: nothing after it can be told
            FaultyFileSystem fs = new FaultyFileSystem();
            fs.startFrom(Files.readAllBytes(file));
            EncodedChunk newer = randomChunk(77, 100);
            try (RegionContainer write = RegionContainer.open(file, 0, 0, options, fs)) {
                write.write(0, 0, newer, 2000);
                write.write(1, 0, newer, 2000);
            }
            for (int upTo = 2; upTo <= fs.journalSize(); upTo++) {
                int from = fs.durable(upTo);
                for (int lost = 0; lost < 1 << Math.min(upTo - from, 6); lost++) {
                    for (int torn : new int[] {-1, 0, 22, 40}) {
                        int gone = lost;
                        Files.write(image, fs.powerLossImage(upTo, i -> (gone >> i - from & 1) != 0, torn));
                        String as = "sync " + options.sync() + ", after operation " + upTo + ", lost " + lost
                                + ", torn " + torn;
                        try (RegionContainer read = RegionContainer.openReadOnly(image, 0, 0)) {
                            for (int i = 0; i < CHUNKS; i++) {
                                assertThat(read.read(i, 0)).as(as + ", chunk " + i)
                                        .isIn(i < 2 ? List.of(region.chunks()[i], newer) : List.of(region.chunks()[i]));
                            }
                        } catch (StrataFormatException e) {
                            throw new AssertionError(as + ": " + e.getMessage(), e);
                        }
                    }
                }
            }
        }
    }

    /**
     * With a damaged file header the last checkpoint in the file stands in for the one it pointed to. Nothing says that
     * this one ever was forced to disk (the process may have been killed before), so it is, before a header names it.
     */
    @Test
    void aCheckpointFoundBySearchIsForcedBeforeTheHeaderNamesIt(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("r.0.0.strata");
        closedRegion(file, NO_SYNC, 100);
        flipByte(file, 22);
        FaultyFileSystem fs = new FaultyFileSystem();
        try (RegionContainer region = RegionContainer.open(file, 0, 0, NO_SYNC, fs)) {
            region.write(9, 0, randomChunk(9, 100), 2000);
        }
        List<String> untilHeader = new ArrayList<>(fs.events().subList(0, fs.events().indexOf("write 0 64")));
        assertThat(untilHeader).contains("force");
    }

    /**
     * What is damaged after the last checkpoint is damage and not a crash as long as the header says that every append
     * was forced. A session that does not force takes that back, so it settles the damage with a checkpoint first.
     */
    @Test
    void aCorruptRecordStaysCorruptWhenALaterSessionDoesNotForce(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("r.0.0.strata");
        Path crash = dir.resolve("crash.strata");
        long damaged;
        try (RegionContainer region = RegionContainer.open(file, 0, 0, SYNC)) {
            region.write(0, 0, randomChunk(1, 100), 1000);
            region.write(1, 0, randomChunk(2, 100), 1000);
            damaged = region.entry(1, 0).orElseThrow().offset();
            region.write(2, 0, randomChunk(3, 100), 1000);
            Files.copy(file, crash);
        }
        flipByte(crash, damaged + RECORD + 7);
        Path later = dir.resolve("later.strata");
        try (RegionContainer region = RegionContainer.open(crash, 0, 0, NO_SYNC)) {
            assertThatThrownBy(() -> region.read(1, 0)).isInstanceOf(StrataFormatException.class);
            region.write(3, 0, randomChunk(4, 100), 2000);
            Files.copy(crash, later); // killed
        }
        try (RegionContainer region = RegionContainer.openReadOnly(later, 0, 0)) {
            assertThat(region.entry(1, 0).map(ChunkEntry::corrupted)).isEqualTo(Optional.of(true));
            assertThatThrownBy(() -> region.read(1, 0)).isInstanceOf(StrataFormatException.class);
            assertThat(region.read(3, 0)).isEqualTo(randomChunk(4, 100));
        }
    }
}
