package org.alex_melan.strata.format.nbt;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.alex_melan.strata.format.nbt.ArrayTags.ByteArrayTag;
import org.alex_melan.strata.format.nbt.ArrayTags.IntArrayTag;
import org.alex_melan.strata.format.nbt.ArrayTags.LongArrayTag;
import org.alex_melan.strata.format.nbt.NumericTags.ByteTag;
import org.alex_melan.strata.format.nbt.NumericTags.DoubleTag;
import org.alex_melan.strata.format.nbt.NumericTags.FloatTag;
import org.alex_melan.strata.format.nbt.NumericTags.IntTag;
import org.alex_melan.strata.format.nbt.NumericTags.LongTag;
import org.alex_melan.strata.format.nbt.NumericTags.ShortTag;
import org.junit.jupiter.api.Test;

class NbtEqualityTest {

    @Test
    void semanticEqualsIgnoresKeyOrderOnly() {
        CompoundTag ab = new CompoundTag().put("a", new IntTag(1)).put("b", new StringTag("x"));
        CompoundTag ba = new CompoundTag().put("b", new StringTag("x")).put("a", new IntTag(1));
        assertThat(NbtEquality.semanticEquals(ab, ba)).isTrue();
        assertThat(NbtEquality.semanticEquals(ba, ab)).isTrue();

        // the type matters
        assertThat(NbtEquality.semanticEquals(new IntTag(1), new LongTag(1))).isFalse();
        assertThat(NbtEquality.semanticEquals(
                        new CompoundTag().put("a", new IntTag(1)), new CompoundTag().put("a", new LongTag(1))))
                .isFalse();

        // list order matters
        ListTag forward = new ListTag().add(new IntTag(1)).add(new IntTag(2));
        ListTag backward = new ListTag().add(new IntTag(2)).add(new IntTag(1));
        assertThat(NbtEquality.semanticEquals(forward, backward)).isFalse();
        assertThat(NbtEquality.semanticEquals(forward, new ListTag().add(new IntTag(1)).add(new IntTag(2))))
                .isTrue();

        // float NaN with different payload bits differs; the same payload is equal
        FloatTag nanA = new FloatTag(Float.intBitsToFloat(0x7fc00001));
        FloatTag nanB = new FloatTag(Float.intBitsToFloat(0x7fc00002));
        assertThat(NbtEquality.semanticEquals(nanA, nanB)).isFalse();
        assertThat(NbtEquality.semanticEquals(nanA, new FloatTag(Float.intBitsToFloat(0x7fc00001)))).isTrue();
    }

    @Test
    void floatingPointIsComparedByRawBits() {
        assertThat(NbtEquality.semanticEquals(new FloatTag(0.0f), new FloatTag(-0.0f))).isFalse();
        assertThat(NbtEquality.semanticEquals(new DoubleTag(0.0d), new DoubleTag(-0.0d))).isFalse();
        assertThat(NbtEquality.semanticEquals(
                        new DoubleTag(Double.longBitsToDouble(0x7ff8000000000001L)),
                        new DoubleTag(Double.longBitsToDouble(0x7ff8000000000002L))))
                .isFalse();
        assertThat(NbtEquality.semanticEquals(new DoubleTag(1.5d), new DoubleTag(1.5d))).isTrue();
        assertThat(NbtEquality.semanticEquals(new FloatTag(1.5f), new DoubleTag(1.5d))).isFalse();
    }

    @Test
    void everyScalarTypeComparesByValueAndType() {
        assertThat(NbtEquality.semanticEquals(new ByteTag((byte) 1), new ByteTag((byte) 1))).isTrue();
        assertThat(NbtEquality.semanticEquals(new ByteTag((byte) 1), new ByteTag((byte) 2))).isFalse();
        assertThat(NbtEquality.semanticEquals(new ByteTag((byte) 1), new ShortTag((short) 1))).isFalse();
        assertThat(NbtEquality.semanticEquals(new ShortTag((short) 1), new ShortTag((short) 1))).isTrue();
        assertThat(NbtEquality.semanticEquals(new LongTag(1), new LongTag(1))).isTrue();
        assertThat(NbtEquality.semanticEquals(new LongTag(1), new LongTag(2))).isFalse();
        assertThat(NbtEquality.semanticEquals(new StringTag("a"), new StringTag("a"))).isTrue();
        assertThat(NbtEquality.semanticEquals(new StringTag("a"), new StringTag("b"))).isFalse();
        assertThat(NbtEquality.semanticEquals(new StringTag("1"), new IntTag(1))).isFalse();
    }

    @Test
    void arraysAreComparedBytewiseAndByType() {
        assertThat(NbtEquality.semanticEquals(new ByteArrayTag(new byte[] {1, 2}), new ByteArrayTag(new byte[] {1, 2})))
                .isTrue();
        assertThat(NbtEquality.semanticEquals(new ByteArrayTag(new byte[] {1, 2}), new ByteArrayTag(new byte[] {2, 1})))
                .isFalse();
        assertThat(NbtEquality.semanticEquals(new ByteArrayTag(new byte[] {1}), new ByteArrayTag(new byte[] {1, 0})))
                .isFalse();
        assertThat(NbtEquality.semanticEquals(new IntArrayTag(new int[] {1}), new IntArrayTag(new int[] {1}))).isTrue();
        assertThat(NbtEquality.semanticEquals(new IntArrayTag(new int[] {1}), new LongArrayTag(new long[] {1})))
                .isFalse();
        assertThat(NbtEquality.semanticEquals(new LongArrayTag(new long[] {1, 2}), new LongArrayTag(new long[] {1, 3})))
                .isFalse();
        assertThat(NbtEquality.semanticEquals(new ByteArrayTag(new byte[] {1}), new IntArrayTag(new int[] {1})))
                .isFalse();
    }

    @Test
    void keyOrderIsIgnoredAtEveryNestingLevelIncludingInsideLists() {
        CompoundTag left = new CompoundTag()
                .put("list", new ListTag()
                        .add(new CompoundTag().put("x", new IntTag(1)).put("y", new IntTag(2)))
                        .add(new CompoundTag().put("p", new IntTag(3))))
                .put("sub", new CompoundTag().put("m", new IntTag(1)).put("n", new IntTag(2)));
        CompoundTag right = new CompoundTag()
                .put("sub", new CompoundTag().put("n", new IntTag(2)).put("m", new IntTag(1)))
                .put("list", new ListTag()
                        .add(new CompoundTag().put("y", new IntTag(2)).put("x", new IntTag(1)))
                        .add(new CompoundTag().put("p", new IntTag(3))));

        assertThat(NbtEquality.semanticEquals(left, right)).isTrue();
    }

    @Test
    void missingExtraAndDifferentKeysAreDifferences() {
        CompoundTag one = new CompoundTag().put("a", new IntTag(1));
        CompoundTag two = new CompoundTag().put("a", new IntTag(1)).put("b", new IntTag(2));
        CompoundTag renamed = new CompoundTag().put("c", new IntTag(1));

        assertThat(NbtEquality.semanticEquals(one, two)).isFalse();
        assertThat(NbtEquality.semanticEquals(two, one)).isFalse();
        assertThat(NbtEquality.semanticEquals(one, renamed)).isFalse();
        assertThat(NbtEquality.semanticEquals(new CompoundTag(), new CompoundTag())).isTrue();
    }

    @Test
    void emptyListsDifferByElementTypeAndListLengthMatters() {
        assertThat(NbtEquality.semanticEquals(new ListTag(), new ListTag())).isTrue();
        assertThat(NbtEquality.semanticEquals(new ListTag(Tag.TYPE_INT), new ListTag(Tag.TYPE_INT))).isTrue();
        assertThat(NbtEquality.semanticEquals(new ListTag(Tag.TYPE_INT), new ListTag())).isFalse();
        assertThat(NbtEquality.semanticEquals(new ListTag(Tag.TYPE_INT), new ListTag(Tag.TYPE_LONG))).isFalse();
        assertThat(NbtEquality.semanticEquals(new ListTag().add(new IntTag(1)), new ListTag().add(new IntTag(1)).add(new IntTag(1))))
                .isFalse();
    }

    @Test
    void differentTagKindsAreNeverEqual() {
        assertThat(NbtEquality.semanticEquals(new CompoundTag(), new ListTag())).isFalse();
        assertThat(NbtEquality.semanticEquals(new ListTag(), new ByteArrayTag(new byte[0]))).isFalse();
        assertThat(NbtEquality.semanticEquals(new CompoundTag(), new StringTag(""))).isFalse();
    }

    @Test
    void identicalInstanceIsEqualAndNullsAreHandled() {
        CompoundTag c = NbtSamples.everyTagType();

        assertThat(NbtEquality.semanticEquals(c, c)).isTrue();
        assertThat(NbtEquality.semanticEquals(c, NbtSamples.everyTagType())).isTrue();
        assertThat(NbtEquality.semanticEquals(null, null)).isTrue();
        assertThat(NbtEquality.semanticEquals(c, null)).isFalse();
        assertThat(NbtEquality.semanticEquals(null, c)).isFalse();
    }

    @Test
    void treesDeeperThanTheNbtLimitAreRefusedInsteadOfOverflowingTheStack() {
        CompoundTag deep = NbtIoTest.nestedCompounds(NbtIo.MAX_DEPTH + 1);
        CompoundTag other = NbtIoTest.nestedCompounds(NbtIo.MAX_DEPTH + 1);

        assertThatThrownBy(() -> NbtEquality.semanticEquals(deep, other)).isInstanceOf(IllegalArgumentException.class);
        assertThat(NbtEquality.semanticEquals(NbtIoTest.nestedCompounds(NbtIo.MAX_DEPTH), NbtIoTest.nestedCompounds(NbtIo.MAX_DEPTH)))
                .isTrue();
    }
}
