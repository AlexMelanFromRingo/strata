package org.alex_melan.strata.format.anvil;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.Arrays;
import org.alex_melan.strata.format.StorageType;
import org.alex_melan.strata.format.StrataFormatException;
import org.alex_melan.strata.format.nbt.ArrayTags.IntArrayTag;
import org.alex_melan.strata.format.nbt.ArrayTags.LongArrayTag;
import org.alex_melan.strata.format.nbt.CompoundTag;
import org.alex_melan.strata.format.nbt.ListTag;
import org.alex_melan.strata.format.nbt.NbtIo;
import org.alex_melan.strata.format.nbt.NumericTags.ByteTag;
import org.alex_melan.strata.format.nbt.NumericTags.DoubleTag;
import org.alex_melan.strata.format.nbt.NumericTags.FloatTag;
import org.alex_melan.strata.format.nbt.NumericTags.IntTag;
import org.alex_melan.strata.format.nbt.NumericTags.LongTag;
import org.alex_melan.strata.format.nbt.NumericTags.ShortTag;
import org.alex_melan.strata.format.nbt.StringTag;
import org.alex_melan.strata.format.testutil.SampleNbt;
import org.junit.jupiter.api.Test;

/** The scan that finds a chunk's position without parsing its data into a tree. */
class ChunkIdentityTest {

    private static byte[] nbt(CompoundTag root) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        NbtIo.writeNamedRoot(new DataOutputStream(bytes), "", root);
        return bytes.toByteArray();
    }

    /** Every kind of tag, with entries of the right name in the wrong place or of the wrong type. */
    private static CompoundTag decoys() {
        CompoundTag nested = new CompoundTag().put("xPos", new IntTag(111)).put("zPos", new IntTag(111))
                .put("LastUpdate", new LongTag(111)).put("Position", new IntArrayTag(new int[] {111, 111}))
                .put("Level", new CompoundTag().put("xPos", new IntTag(222)).put("zPos", new IntTag(222)));
        return new CompoundTag()
                .put("byte", new ByteTag((byte) 1)).put("short", new ShortTag((short) 2))
                .put("float", new FloatTag(3)).put("double", new DoubleTag(4)).put("string", new StringTag("xPos"))
                .put("longs", new LongArrayTag(new long[300])).put("empty", new ListTag())
                .put("list", new ListTag().add(new ListTag().add(nested).add(nested)))
                .put("numbers", new ListTag().add(new ShortTag((short) 1)).add(new ShortTag((short) 2)))
                .put("strings", new ListTag().add(new StringTag("zPos")).add(new StringTag("")))
                .put("nested", nested);
    }

    @Test
    void chunkDataNamesItsPositionAtTheRoot() throws IOException {
        byte[] data = nbt(decoys().put("DataVersion", new IntTag(2842)).put("zPos", new IntTag(-7))
                .put("LastUpdate", new LongTag(1L << 40)).put("xPos", new IntTag(3)));

        assertThat(ChunkIdentity.of(StorageType.CHUNK, data)).isEqualTo(new ChunkIdentity(3, -7, 1L << 40));
        assertThat(ChunkIdentity.of(StorageType.ENTITIES, data)).isNull();
        assertThat(ChunkIdentity.of(StorageType.POI, data)).isNull();
    }

    @Test
    void olderChunkDataNamesItInsideLevel() throws IOException {
        CompoundTag level = decoys().put("xPos", new IntTag(3)).put("zPos", new IntTag(-7))
                .put("LastUpdate", new LongTag(5));
        for (CompoundTag root : new CompoundTag[] {
            decoys().put("Level", level).put("DataVersion", new IntTag(2841)), decoys().put("Level", level)}) {
            assertThat(ChunkIdentity.of(StorageType.CHUNK, nbt(root))).isEqualTo(new ChunkIdentity(3, -7, 5));
        }
    }

    @Test
    void entityDataNamesItAsPosition() throws IOException {
        byte[] data = nbt(decoys().put("DataVersion", new IntTag(4750))
                .put("Position", new IntArrayTag(new int[] {3, -7})));

        assertThat(ChunkIdentity.of(StorageType.ENTITIES, data)).isEqualTo(new ChunkIdentity(3, -7, 0));
    }

    @Test
    void dataWithoutAPositionIsNoIdentity() throws IOException {
        for (CompoundTag root : new CompoundTag[] {
            decoys().put("DataVersion", new IntTag(4750)),
            decoys().put("DataVersion", new IntTag(4750)).put("xPos", new IntTag(1)),
            decoys().put("DataVersion", new IntTag(4750)).put("xPos", new LongTag(1)).put("zPos", new IntTag(1)),
            decoys().put("xPos", new IntTag(1)).put("zPos", new IntTag(1)), // without a version: not in Level
            decoys().put("Position", new IntArrayTag(new int[] {1, 2, 3}))}) {
            assertThat(ChunkIdentity.of(StorageType.CHUNK, nbt(root))).isNull();
            assertThat(ChunkIdentity.of(StorageType.ENTITIES, nbt(root))).isNull();
        }
    }

    @Test
    void damagedDataIsAnErrorAndNothingElse() throws IOException {
        byte[] data = nbt(decoys().put("DataVersion", new IntTag(4750)));
        for (int length = 0; length < data.length; length++) {
            byte[] cut = Arrays.copyOf(data, length);
            assertThatThrownBy(() -> ChunkIdentity.of(StorageType.CHUNK, cut)).as("%d bytes", length)
                    .isInstanceOf(StrataFormatException.class);
        }
        java.util.Random random = new java.util.Random(1);
        for (int i = 0; i < 50_000; i++) {
            byte[] bad = data.clone();
            for (int n = 1 + random.nextInt(3); n > 0; n--) {
                bad[random.nextInt(bad.length)] = (byte) random.nextInt();
            }
            try {
                ChunkIdentity.of(StorageType.CHUNK, bad);
            } catch (StrataFormatException e) {
                // the only exception there is
            }
        }
        for (int seed = 0; seed < 20; seed++) {
            ChunkIdentity.of(StorageType.CHUNK, SampleNbt.chunkLike(seed));
        }
    }

    @Test
    void deepNestingIsAnError() throws IOException {
        byte[] deep = new byte[4 * 100_000];
        for (int i = 0; i < deep.length; i += 4) {
            deep[i] = 10; // compound, name of one letter
            deep[i + 2] = 1;
            deep[i + 3] = 'a';
        }
        assertThatThrownBy(() -> ChunkIdentity.of(StorageType.CHUNK, deep)).isInstanceOf(StrataFormatException.class);
        byte[] lists = new byte[3 + 1 + 3 + 5 * 100_000];
        lists[0] = 10;
        lists[3] = 9; // a list named "", of lists
        for (int i = 6; i + 5 <= lists.length; i += 5) {
            lists[i] = 9;
            lists[i + 4] = 1;
        }
        assertThatThrownBy(() -> ChunkIdentity.of(StorageType.CHUNK, lists)).isInstanceOf(StrataFormatException.class);
    }
}
