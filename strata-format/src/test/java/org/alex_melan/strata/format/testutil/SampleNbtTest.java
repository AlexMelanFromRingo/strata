package org.alex_melan.strata.format.testutil;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import org.alex_melan.strata.format.StorageType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** The helpers are shared by later tasks, so pin their contract: deterministic, seed-sensitive, well-formed NBT. */
class SampleNbtTest {

    @ParameterizedTest
    @EnumSource(StorageType.class)
    void sameSeedSameBytesDifferentSeedDifferentBytes(StorageType type) {
        assertThat(SampleNbt.forType(type, 5)).isEqualTo(SampleNbt.forType(type, 5));
        assertThat(SampleNbt.forType(type, 5)).isNotEqualTo(SampleNbt.forType(type, 6));
    }

    @ParameterizedTest
    @EnumSource(StorageType.class)
    void outputIsWellFormedNbtThatConsumesEveryByte(StorageType type) throws IOException {
        for (int seed = 0; seed < 20; seed++) {
            byte[] bytes = SampleNbt.forType(type, seed);
            ByteArrayInputStream in = new ByteArrayInputStream(bytes);

            assertThat(skipNamedTag(new DataInputStream(in))).isEqualTo(10); // root is a compound
            assertThat(in.available()).as("%s seed %d trailing bytes", type, seed).isZero();
        }
    }

    @Test
    void chunkLikeIsAboutFourteenKiB() {
        assertThat(SampleNbt.chunkLike(42).length).isBetween(12 * 1024, 16 * 1024);
    }

    /** Reads one named tag and returns its type id; throws on malformed or truncated NBT. */
    private static int skipNamedTag(DataInputStream in) throws IOException {
        int type = in.readUnsignedByte();
        in.readUTF();
        skipPayload(in, type);
        return type;
    }

    private static void skipPayload(DataInputStream in, int type) throws IOException {
        switch (type) {
            case 1 -> in.skipNBytes(1);
            case 2 -> in.skipNBytes(2);
            case 3, 5 -> in.skipNBytes(4);
            case 4, 6 -> in.skipNBytes(8);
            case 7 -> in.skipNBytes(in.readInt());
            case 8 -> in.readUTF();
            case 9 -> {
                int elementType = in.readUnsignedByte();
                int length = in.readInt();
                for (int i = 0; i < length; i++) {
                    skipPayload(in, elementType);
                }
            }
            case 10 -> {
                for (int child = in.readUnsignedByte(); child != 0; child = in.readUnsignedByte()) {
                    in.readUTF();
                    skipPayload(in, child);
                }
            }
            case 11 -> in.skipNBytes(4L * in.readInt());
            case 12 -> in.skipNBytes(8L * in.readInt());
            default -> throw new IOException("bad tag type " + type);
        }
    }
}
