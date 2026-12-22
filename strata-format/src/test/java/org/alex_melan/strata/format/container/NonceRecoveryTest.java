package org.alex_melan.strata.format.container;

import static org.alex_melan.strata.format.container.RegionContainerCrashTest.flipByte;
import static org.alex_melan.strata.format.container.RegionContainerCrashTest.writeAndCrash;
import static org.alex_melan.strata.format.container.RegionContainerTest.randomChunk;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Random;
import org.alex_melan.strata.format.StrataFormatException;
import org.alex_melan.strata.format.codec.CodecId;
import org.alex_melan.strata.format.codec.EncodedChunk;
import org.alex_melan.strata.format.container.RecordCodec.RecordHeader;
import org.alex_melan.strata.format.container.RecordCodec.RecordType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The tail of ruling R33: a file whose nonce bytes are damaged. CRC32C is linear, so a record's own checksum tells what
 * the nonce did to it, and the record's body checksum confirms it.
 */
class NonceRecoveryTest {

    private static final ContainerOptions OPTS = ContainerOptions.DEFAULT;
    private static final int HEADER = 64;
    private static final int RECORD_HEADER = 32;

    // --- The arithmetic ----------------------------------------------------------------------------------------------

    @Test
    void oneRecordHeaderDeterminesANonceThatFitsEveryRecordOfTheFile() {
        Random random = new Random(3);
        for (int n = 0; n < 2000; n++) {
            long nonce = n == 0 ? 1 : n == 1 ? -1 : RecordCodec.newNonce();
            byte[] body = new byte[random.nextInt(50)];
            random.nextBytes(body);
            byte[] header = RecordCodec.encodeRecordHeader(nonce, RecordType.CHUNK, 1, random.nextInt(1024),
                    random.nextInt(), random.nextInt(), random.nextInt(1 << 30), body);

            long solved = NonceRecovery.nonceFor(NonceRecovery.checksumOfNonce(header));

            assertThat(solved).isNotZero();
            RecordHeader h = RecordCodec.decodeRecordHeader(header, solved);
            assertThat(h).as("nonce %x", nonce).isEqualTo(RecordCodec.decodeRecordHeader(header, nonce)).isNotNull();
            assertThat(RecordCodec.bodyCrc(solved, body, 0, body.length)).isEqualTo(h.bodyCrc());
            byte[] another = new byte[1 + random.nextInt(3000)]; // of any length: the nonce goes in first
            random.nextBytes(another);
            assertThat(RecordCodec.bodyCrc(solved, another, 0, another.length))
                    .isEqualTo(RecordCodec.bodyCrc(nonce, another, 0, another.length));
        }
    }

    @Test
    void aNonceIsNeverZeroEvenForTheChecksumOfZero() {
        java.util.zip.CRC32C crc = new java.util.zip.CRC32C();
        crc.update(new byte[8]);

        long nonce = NonceRecovery.nonceFor((int) crc.getValue());

        assertThat(nonce).isNotZero();
        assertThat(RecordCodec.bodyCrc(nonce, new byte[0], 0, 0)).isEqualTo((int) crc.getValue());
    }

    // --- Opening a file ----------------------------------------------------------------------------------------------

    private static void overwrite(Path file, int offset, byte[] bytes) throws IOException {
        byte[] all = Files.readAllBytes(file);
        System.arraycopy(bytes, 0, all, offset, bytes.length);
        Files.write(file, all);
    }

    @Test
    void aFileWithDamagedNonceBytesOpensAndIsRepairedByTheNextWrite(@TempDir Path dir) throws IOException {
        EncodedChunk a = randomChunk(1, 300);
        EncodedChunk b = randomChunk(2, 400);
        EncodedChunk c = randomChunk(3, 100);
        for (boolean checkpoint : new boolean[] {true, false}) {
            for (int i = 28; i < 36; i++) {
                Path file = dir.resolve(checkpoint + "-" + i + ".strata");
                RegionContainerCrashTest.IoConsumer<RegionContainer> writes = region -> {
                    region.write(1, 0, a, 1);
                    region.write(2, 0, b, 1);
                    region.delete(3, 0, 1);
                    if (checkpoint) {
                        region.flush();
                    }
                };
                writeAndCrash(file, writes);
                flipByte(file, i);
                byte[] damaged = Files.readAllBytes(file);

                try (RegionContainer region = RegionContainer.openReadOnly(file, 0, 0)) {
                    assertThat(region.read(1, 0)).isEqualTo(a);
                    assertThat(region.recoveryWarning()).hasValueSatisfying(w -> assertThat(w).contains("header"));
                }
                assertThat(Files.readAllBytes(file)).as("read-only").isEqualTo(damaged);

                try (RegionContainer region = RegionContainer.open(file, 0, 0, OPTS)) {
                    assertThat(region.read(2, 0)).isEqualTo(b);
                    region.write(4, 0, c, 2);
                }
                try (RegionContainer region = RegionContainer.open(file, 0, 0, OPTS)) {
                    assertThat(region.recoveryWarning()).isEmpty();
                    assertThat(region.read(1, 0)).isEqualTo(a);
                    assertThat(region.read(2, 0)).isEqualTo(b);
                    assertThat(region.entry(3, 0).orElseThrow().tombstone()).isTrue();
                    assertThat(region.read(4, 0)).isEqualTo(c);
                }
                assertThat(RecordCodec.decodeFileHeader(Arrays.copyOf(Files.readAllBytes(file), HEADER))).isNotNull();
            }
        }
    }

    /** Six chunks of 200 bytes in slots 0..5, checkpointed; the first 512 bytes (header, records 0 and 1) are lost. */
    private static Path firstSectorLost(Path dir, boolean checkpoint) throws IOException {
        Path file = dir.resolve(RegionContainer.fileName(0, 0));
        writeAndCrash(file, region -> {
            for (int i = 0; i < 6; i++) {
                region.write(i, 0, randomChunk(i, 200), 1);
            }
            if (checkpoint) {
                region.flush();
            }
        });
        overwrite(file, 0, new byte[512]);
        return file;
    }

    @Test
    void chunksLostWithTheFirstSectorAreCorruptNotAbsent(@TempDir Path dir) throws IOException {
        Path file = firstSectorLost(dir, true);

        try (RegionContainer region = RegionContainer.open(file, 0, 0, OPTS)) {
            for (int lost : new int[] {0, 1}) { // record 1 ends at 528: its last 16 bytes are left
                assertThatThrownBy(() -> region.read(lost, 0)).isInstanceOf(StrataFormatException.class);
                assertThat(region.entry(lost, 0).orElseThrow().corrupted()).isTrue();
            }
            for (int i = 2; i < 6; i++) {
                assertThat(region.read(i, 0)).isEqualTo(randomChunk(i, 200));
            }
        }
        // The header is rebuilt at close; the lost chunks stay errors.
        try (RegionContainer region = RegionContainer.open(file, 0, 0, OPTS)) {
            assertThat(region.presentIndexes()).containsExactly(0, 1, 2, 3, 4, 5);
            assertThatThrownBy(() -> region.read(0, 0)).isInstanceOf(StrataFormatException.class);
        }
    }

    @Test
    void withoutACheckpointNobodyKnowsWhichChunksWereLostSoTheRegionIsRefused(@TempDir Path dir) throws IOException {
        Path file = firstSectorLost(dir, false);
        byte[] before = Files.readAllBytes(file);

        // A crash keeps the nonce bytes (every header rewrite writes the same ones): this is bit rot.
        assertThatThrownBy(() -> RegionContainer.open(file, 0, 0, OPTS))
                .isInstanceOf(StrataFormatException.class)
                .hasMessageContaining("strata-cli salvage");
        assertThat(Files.readAllBytes(file)).isEqualTo(before);
    }

    @Test
    void aTornHeaderWithAnIntactNonceStillMakesDamageBeforeTheLastCheckpointAnError(@TempDir Path dir)
            throws IOException {
        Path file = dir.resolve(RegionContainer.fileName(0, 0));
        EncodedChunk newer = randomChunk(9, 200);
        writeAndCrash(file, region -> {
            region.write(1, 0, randomChunk(1, 200), 1);
            region.write(1, 0, randomChunk(2, 200), 2);
            region.write(2, 0, randomChunk(3, 200), 2);
            region.flush();
            region.write(3, 0, newer, 3);
        });
        flipByte(file, 25);
        flipByte(file, HEADER + RECORD_HEADER + 200 + RECORD_HEADER + 9); // slot 1's newest version

        try (RegionContainer region = RegionContainer.open(file, 0, 0, OPTS)) {
            assertThatThrownBy(() -> region.read(1, 0)).as("not rolled back").isInstanceOf(StrataFormatException.class);
            assertThat(region.read(2, 0)).isEqualTo(randomChunk(3, 200));
            assertThat(region.read(3, 0)).isEqualTo(newer);
        }
    }

    // --- Records of other files --------------------------------------------------------------------------------------

    /** The records (not the header) of another region file with {@code n} chunks of {@code bytes} bytes. */
    private static byte[] foreignRecords(Path dir, int n, int bytes) throws IOException {
        Path file = dir.resolve("foreign.strata");
        writeAndCrash(file, region -> {
            for (int i = 0; i < n; i++) {
                region.write(10 + i, 0, randomChunk(100 + i, bytes), 1);
            }
        });
        byte[] all = Files.readAllBytes(file);
        Files.delete(file);
        return Arrays.copyOfRange(all, HEADER, all.length);
    }

    @Test
    void theRecordRightAfterTheHeaderOutweighsAnyForeignRecordInAHole(@TempDir Path dir) throws IOException {
        Path file = dir.resolve(RegionContainer.fileName(0, 0));
        EncodedChunk a = randomChunk(1, 100);
        writeAndCrash(file, region -> {
            region.write(1, 0, a, 1);
            region.write(2, 0, randomChunk(2, 5000), 1);
        });
        byte[] foreign = foreignRecords(dir, 3, 1000);
        overwrite(file, HEADER + RECORD_HEADER + 100, new byte[RECORD_HEADER]); // the second record is a hole of
        overwrite(file, HEADER + RECORD_HEADER + 100 + 500, foreign); // stale blocks of another file
        overwrite(file, 28, new byte[8]);

        try (RegionContainer region = RegionContainer.openReadOnly(file, 0, 0)) {
            assertThat(region.read(1, 0)).isEqualTo(a);
            assertThat(region.presentIndexes()).containsExactly(1);
        }
    }

    @Test
    void recordsOfTwoFilesWithoutTheFirstOneAreRefused(@TempDir Path dir) throws IOException {
        Path file = firstSectorLost(dir, true);
        byte[] foreign = foreignRecords(dir, 1, 100);
        overwrite(file, 300, foreign); // inside what was lost
        byte[] before = Files.readAllBytes(file);

        assertThatThrownBy(() -> RegionContainer.open(file, 0, 0, OPTS))
                .isInstanceOf(StrataFormatException.class)
                .hasMessageContaining("corrupt header")
                .hasMessageContaining("strata-cli salvage");
        assertThat(Files.readAllBytes(file)).isEqualTo(before);
    }

    @Test
    void aFewForeignRecordsInAFileOfDamageAreNotTakenForTheRegion(@TempDir Path dir) throws IOException {
        Path file = dir.resolve(RegionContainer.fileName(0, 0));
        byte[] junk = new byte[8000];
        new Random(4).nextBytes(junk);
        byte[] foreign = foreignRecords(dir, 1, 100);
        System.arraycopy(foreign, 0, junk, 5000, foreign.length);
        Files.write(file, junk);

        assertThatThrownBy(() -> RegionContainer.open(file, 0, 0, OPTS))
                .isInstanceOf(StrataFormatException.class)
                .hasMessageContaining("corrupt header");
    }

    @Test
    void recordImagesInsideAnIntactRecordAreNotEvenLookedAt(@TempDir Path dir) throws IOException {
        // A player can put any bytes into a chunk (a RAW body keeps them as they are), a whole forged region included.
        Path file = dir.resolve(RegionContainer.fileName(0, 0));
        byte[] forged = foreignRecords(dir, 20, 30);
        EncodedChunk trap = new EncodedChunk(CodecId.RAW, 0, forged.length, forged);
        EncodedChunk a = randomChunk(1, 100);
        writeAndCrash(file, region -> {
            region.write(0, 0, randomChunk(0, 100), 1);
            region.write(1, 0, trap, 1);
            region.write(2, 0, a, 1);
            region.flush();
        });
        overwrite(file, 0, new byte[HEADER + RECORD_HEADER]); // the header and the first record are lost

        try (RegionContainer region = RegionContainer.openReadOnly(file, 0, 0)) {
            assertThat(region.read(1, 0)).isEqualTo(trap);
            assertThat(region.read(2, 0)).isEqualTo(a);
            assertThatThrownBy(() -> region.read(0, 0)).isInstanceOf(StrataFormatException.class);
            assertThat(region.presentIndexes()).containsExactly(0, 1, 2);
        }
    }
}
