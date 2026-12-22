package org.alex_melan.strata.format.container;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.ByteBuffer;
import java.util.zip.CRC32C;
import org.alex_melan.strata.format.NewerFormatException;
import org.alex_melan.strata.format.StrataFormatException;
import org.alex_melan.strata.format.container.RecordCodec.FileHeader;
import org.alex_melan.strata.format.container.RecordCodec.RecordHeader;
import org.alex_melan.strata.format.container.RecordCodec.RecordType;
import org.junit.jupiter.api.Test;

class RecordCodecTest {

    private static final byte[] BODY = {1, 2, 3, 4, 5, 6, 7};
    private static final long NONCE = 0x0123_4567_89AB_CDEFL;

    private static byte[] header() {
        return RecordCodec.encodeRecordHeader(NONCE, RecordType.CHUNK, 1, 999, 0xCAFEBABE, 1_700_000_000, 4096,
                BODY);
    }

    /** CRC32C seeded with the file nonce (8 bytes, big-endian), then {@code bytes[off, off + len)}. */
    private static int seeded(long nonce, byte[] bytes, int off, int len) {
        CRC32C crc = new CRC32C();
        crc.update(ByteBuffer.allocate(8).putLong(0, nonce).array());
        crc.update(bytes, off, len);
        return (int) crc.getValue();
    }

    @Test
    void recordHeaderLayoutIsTheV1Format() {
        byte[] header = header();
        ByteBuffer in = ByteBuffer.wrap(header);

        assertThat(header).hasSize(32);
        assertThat(in.getInt(0)).isEqualTo(0x53524331);
        assertThat(in.get(4)).isEqualTo((byte) 1);
        assertThat(in.get(5)).isEqualTo((byte) 1);
        assertThat(in.getShort(6)).isEqualTo((short) 999);
        assertThat(in.getInt(8)).isEqualTo(0xCAFEBABE);
        assertThat(in.getInt(12)).isEqualTo(1_700_000_000);
        assertThat(in.getInt(16)).isEqualTo(4096);
        assertThat(in.getInt(20)).isEqualTo(BODY.length);
        assertThat(in.getInt(24)).isEqualTo(seeded(NONCE, header, 0, 24)); // R33: both checksums bind the file
        assertThat(in.getInt(28)).isEqualTo(seeded(NONCE, BODY, 0, BODY.length));
    }

    @Test
    void decodeReturnsTheFields() {
        RecordHeader h = RecordCodec.decodeRecordHeader(header(), NONCE);

        assertThat(h).isNotNull();
        assertThat(h.type()).isEqualTo(RecordType.CHUNK);
        assertThat(h.codec()).isEqualTo(1);
        assertThat(h.index()).isEqualTo(999);
        assertThat(h.dictId()).isEqualTo(0xCAFEBABE);
        assertThat(h.timestamp()).isEqualTo(1_700_000_000);
        assertThat(h.rawLength()).isEqualTo(4096);
        assertThat(h.bodyLength()).isEqualTo(BODY.length);
        assertThat(h.recordBytes()).isEqualTo(32 + BODY.length);
        assertThat(h.bodyCrc()).isEqualTo(seeded(NONCE, BODY, 0, BODY.length));
        assertThat(h.bodyCrc()).isEqualTo(RecordCodec.bodyCrc(NONCE, BODY, 0, BODY.length));
    }

    @Test
    void aRecordHeaderOnlyDecodesWithTheNonceOfItsFile() {
        assertThat(RecordCodec.decodeRecordHeader(header(), NONCE + 1)).isNull();
        assertThat(RecordCodec.decodeRecordHeader(header(), 0)).isNull();
        assertThat(RecordCodec.bodyCrc(NONCE + 1, BODY, 0, BODY.length))
                .isNotEqualTo(RecordCodec.bodyCrc(NONCE, BODY, 0, BODY.length));
    }

    @Test
    void newNoncesAreRandomAndNeverZero() {
        java.util.Set<Long> seen = new java.util.HashSet<>();
        for (int i = 0; i < 10_000; i++) {
            long nonce = RecordCodec.newNonce();
            assertThat(nonce).isNotZero();
            seen.add(nonce);
        }
        assertThat(seen).hasSize(10_000);
    }

    @Test
    void anyDamageToTheFirst28BytesMakesTheHeaderInvalid() {
        for (int i = 0; i < 28; i++) {
            for (int bit = 0; bit < 8; bit++) {
                byte[] header = header();
                header[i] ^= (byte) (1 << bit);
                assertThat(RecordCodec.decodeRecordHeader(header, NONCE)).as("byte %d bit %d", i, bit).isNull();
            }
        }
    }

    @Test
    void bodyChecksumFieldIsNotPartOfTheHeaderChecksum() {
        byte[] header = header();
        header[29] ^= 0x10;

        RecordHeader h = RecordCodec.decodeRecordHeader(header, NONCE);

        assertThat(h).isNotNull();
        assertThat(h.bodyCrc()).isNotEqualTo(seeded(NONCE, BODY, 0, BODY.length));
    }

    @Test
    void checkpointRecordsUseTheReservedIndex() {
        byte[] checkpoint = RecordCodec.encodeRecordHeader(
                NONCE, RecordType.CHECKPOINT, 0, RecordCodec.CHECKPOINT_INDEX, 0, 0, 0, new byte[0]);

        assertThat(RecordCodec.decodeRecordHeader(checkpoint, NONCE)).isNotNull();
    }

    @Test
    void fileHeaderRoundTrips() throws StrataFormatException {
        for (boolean forced : new boolean[] {false, true}) {
            byte[] header = RecordCodec.encodeFileHeader(-7, 12, 123_456_789_012L, NONCE, forced);

            assertThat(ByteBuffer.wrap(header).getShort(10)).isEqualTo((short) (forced ? 1 : 0));
            assertThat(RecordCodec.decodeFileHeader(header))
                    .isEqualTo(new FileHeader(-7, 12, 123_456_789_012L, NONCE, forced));
        }
    }

    @Test
    void theNonceSitsInTheFileHeaderAndIsCoveredByItsChecksum() throws StrataFormatException {
        byte[] header = RecordCodec.encodeFileHeader(1, 2, 0, NONCE, false);

        assertThat(ByteBuffer.wrap(header).getLong(28)).isEqualTo(NONCE);
        assertThat(RecordCodec.fileNonce(header)).isEqualTo(NONCE);
        for (int i = 28; i < 36; i++) {
            byte[] damaged = header.clone();
            damaged[i] ^= 0x01;
            assertThat(RecordCodec.decodeFileHeader(damaged)).as("byte %d", i).isNull();
        }
    }

    @Test
    void aHeaderWithoutANonceIsAPreReleaseFile() {
        assertThatThrownBy(() -> RecordCodec.decodeFileHeader(withValidCrc(h -> h.putLong(28, 0))))
                .isInstanceOf(StrataFormatException.class)
                .hasMessageContaining("pre-release");
    }

    @Test
    void fileHeaderChecksumIsCheckedBeforeAnyField() throws StrataFormatException {
        byte[] newer = RecordCodec.encodeFileHeader(1, 2, 0, NONCE, false);
        newer[9] = 2; // version 1 -> 2 by damage: the checksum no longer matches
        byte[] badMagic = RecordCodec.encodeFileHeader(1, 2, 0, NONCE, false);
        badMagic[0] = 'X';

        assertThat(RecordCodec.decodeFileHeader(newer)).isNull();
        assertThat(RecordCodec.decodeFileHeader(badMagic)).isNull();
    }

    @Test
    void fileHeaderWithValidChecksumIsStillValidated() {
        assertThatThrownBy(() -> RecordCodec.decodeFileHeader(withValidCrc(h -> h.putShort(8, (short) 2))))
                .isInstanceOf(StrataFormatException.class)
                .isInstanceOf(NewerFormatException.class)
                .hasMessageContaining("unsupported format version 2");
        assertThatThrownBy(() -> RecordCodec.decodeFileHeader(withValidCrc(h -> h.put(0, (byte) 'X'))))
                .isInstanceOf(StrataFormatException.class)
                .hasMessageContaining("bad magic");
        assertThatThrownBy(() -> RecordCodec.decodeFileHeader(withValidCrc(h -> h.putShort(8, (short) 0))))
                .isInstanceOf(StrataFormatException.class)
                .hasMessageContaining("corrupt header");
        assertThatThrownBy(() -> RecordCodec.decodeFileHeader(withValidCrc(h -> h.putShort(10, (short) 2))))
                .isInstanceOf(StrataFormatException.class)
                .hasMessageContaining("flags");
    }

    private static byte[] withValidCrc(java.util.function.Consumer<ByteBuffer> patch) {
        ByteBuffer header = ByteBuffer.wrap(RecordCodec.encodeFileHeader(0, 0, 0, NONCE, false));
        patch.accept(header);
        header.putInt(60, crc32c(header.array(), 0, 60));
        return header.array();
    }

    private static int crc32c(byte[] bytes, int off, int len) {
        CRC32C crc = new CRC32C();
        crc.update(bytes, off, len);
        return (int) crc.getValue();
    }
}
