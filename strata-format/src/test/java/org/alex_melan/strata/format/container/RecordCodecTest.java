package org.alex_melan.strata.format.container;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.ByteBuffer;
import java.util.zip.CRC32C;
import org.alex_melan.strata.format.StrataFormatException;
import org.alex_melan.strata.format.container.RecordCodec.FileHeader;
import org.alex_melan.strata.format.container.RecordCodec.RecordHeader;
import org.alex_melan.strata.format.container.RecordCodec.RecordType;
import org.junit.jupiter.api.Test;

class RecordCodecTest {

    private static final byte[] BODY = {1, 2, 3, 4, 5, 6, 7};

    private static byte[] header() {
        return RecordCodec.encodeRecordHeader(RecordType.CHUNK, 1, 999, 0xCAFEBABE, 1_700_000_000, 4096, BODY);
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
        assertThat(in.getInt(24)).isEqualTo(crc32c(header, 0, 24));
        assertThat(in.getInt(28)).isEqualTo(crc32c(BODY, 0, BODY.length));
    }

    @Test
    void decodeReturnsTheFields() {
        RecordHeader h = RecordCodec.decodeRecordHeader(header());

        assertThat(h).isNotNull();
        assertThat(h.type()).isEqualTo(RecordType.CHUNK);
        assertThat(h.codec()).isEqualTo(1);
        assertThat(h.index()).isEqualTo(999);
        assertThat(h.dictId()).isEqualTo(0xCAFEBABE);
        assertThat(h.timestamp()).isEqualTo(1_700_000_000);
        assertThat(h.rawLength()).isEqualTo(4096);
        assertThat(h.bodyLength()).isEqualTo(BODY.length);
        assertThat(h.recordBytes()).isEqualTo(32 + BODY.length);
        assertThat(h.bodyCrc()).isEqualTo(crc32c(BODY, 0, BODY.length));
    }

    @Test
    void anyDamageToTheFirst28BytesMakesTheHeaderInvalid() {
        for (int i = 0; i < 28; i++) {
            for (int bit = 0; bit < 8; bit++) {
                byte[] header = header();
                header[i] ^= (byte) (1 << bit);
                assertThat(RecordCodec.decodeRecordHeader(header)).as("byte %d bit %d", i, bit).isNull();
            }
        }
    }

    @Test
    void bodyChecksumFieldIsNotPartOfTheHeaderChecksum() {
        byte[] header = header();
        header[29] ^= 0x10;

        RecordHeader h = RecordCodec.decodeRecordHeader(header);

        assertThat(h).isNotNull();
        assertThat(h.bodyCrc()).isNotEqualTo(crc32c(BODY, 0, BODY.length));
    }

    @Test
    void checkpointRecordsUseTheReservedIndex() {
        byte[] checkpoint = RecordCodec.encodeRecordHeader(
                RecordType.CHECKPOINT, 0, RecordCodec.CHECKPOINT_INDEX, 0, 0, 0, new byte[0]);

        assertThat(RecordCodec.decodeRecordHeader(checkpoint)).isNotNull();
    }

    @Test
    void fileHeaderRoundTrips() throws StrataFormatException {
        FileHeader h = RecordCodec.decodeFileHeader(RecordCodec.encodeFileHeader(-7, 12, 123_456_789_012L));

        assertThat(h).isEqualTo(new FileHeader(-7, 12, 123_456_789_012L));
    }

    @Test
    void fileHeaderChecksumIsCheckedBeforeAnyField() throws StrataFormatException {
        byte[] newer = RecordCodec.encodeFileHeader(1, 2, 0);
        newer[9] = 2; // version 1 -> 2 by damage: the checksum no longer matches
        byte[] badMagic = RecordCodec.encodeFileHeader(1, 2, 0);
        badMagic[0] = 'X';

        assertThat(RecordCodec.decodeFileHeader(newer)).isNull();
        assertThat(RecordCodec.decodeFileHeader(badMagic)).isNull();
    }

    @Test
    void fileHeaderWithValidChecksumIsStillValidated() {
        assertThatThrownBy(() -> RecordCodec.decodeFileHeader(withValidCrc(h -> h.putShort(8, (short) 2))))
                .isInstanceOf(StrataFormatException.class)
                .hasMessageContaining("unsupported format version 2");
        assertThatThrownBy(() -> RecordCodec.decodeFileHeader(withValidCrc(h -> h.put(0, (byte) 'X'))))
                .isInstanceOf(StrataFormatException.class)
                .hasMessageContaining("bad magic");
        assertThatThrownBy(() -> RecordCodec.decodeFileHeader(withValidCrc(h -> h.putShort(8, (short) 0))))
                .isInstanceOf(StrataFormatException.class)
                .hasMessageContaining("corrupt header");
        assertThatThrownBy(() -> RecordCodec.decodeFileHeader(withValidCrc(h -> h.putShort(10, (short) 1))))
                .isInstanceOf(StrataFormatException.class)
                .hasMessageContaining("flags");
    }

    private static byte[] withValidCrc(java.util.function.Consumer<ByteBuffer> patch) {
        ByteBuffer header = ByteBuffer.wrap(RecordCodec.encodeFileHeader(0, 0, 0));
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
