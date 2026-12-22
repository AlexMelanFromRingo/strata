package org.alex_melan.strata.format.nbt;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Optional;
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

class NbtModelTest {

    @Test
    void typeIdsMatchMinecraft() {
        assertThat(new ByteTag((byte) 0).typeId()).isEqualTo(1);
        assertThat(new ShortTag((short) 0).typeId()).isEqualTo(2);
        assertThat(new IntTag(0).typeId()).isEqualTo(3);
        assertThat(new LongTag(0).typeId()).isEqualTo(4);
        assertThat(new FloatTag(0).typeId()).isEqualTo(5);
        assertThat(new DoubleTag(0).typeId()).isEqualTo(6);
        assertThat(new ByteArrayTag(new byte[0]).typeId()).isEqualTo(7);
        assertThat(new StringTag("").typeId()).isEqualTo(8);
        assertThat(new ListTag().typeId()).isEqualTo(9);
        assertThat(new CompoundTag().typeId()).isEqualTo(10);
        assertThat(new IntArrayTag(new int[0]).typeId()).isEqualTo(11);
        assertThat(new LongArrayTag(new long[0]).typeId()).isEqualTo(12);
        assertThat(Tag.TYPE_END).isZero();
    }

    @Test
    void arrayTagsCopyDefensively() {
        byte[] bytes = {1, 2, 3};
        int[] ints = {1, 2, 3};
        long[] longs = {1, 2, 3};
        ByteArrayTag b = new ByteArrayTag(bytes);
        IntArrayTag i = new IntArrayTag(ints);
        LongArrayTag l = new LongArrayTag(longs);

        bytes[0] = 9;
        ints[0] = 9;
        longs[0] = 9;
        b.value()[1] = 9;
        i.value()[1] = 9;
        l.value()[1] = 9;

        assertThat(b.value()).containsExactly(1, 2, 3);
        assertThat(i.value()).containsExactly(1, 2, 3);
        assertThat(l.value()).containsExactly(1, 2, 3);
        assertThat(b.length()).isEqualTo(3);
        assertThat(i.length()).isEqualTo(3);
        assertThat(l.length()).isEqualTo(3);
    }

    @Test
    void scalarRecordsCompareByValueAndFloatingPointByRawBits() {
        assertThat(new IntTag(5)).isEqualTo(new IntTag(5)).hasSameHashCodeAs(new IntTag(5));
        assertThat(new IntTag(5)).isNotEqualTo(new LongTag(5));
        assertThat(new StringTag("a")).isEqualTo(new StringTag("a"));
        assertThat(new ByteArrayTag(new byte[] {1})).isEqualTo(new ByteArrayTag(new byte[] {1}));
        assertThat(new LongArrayTag(new long[] {1})).isNotEqualTo(new LongArrayTag(new long[] {2}));

        FloatTag nanA = new FloatTag(Float.intBitsToFloat(0x7fc00000));
        FloatTag nanB = new FloatTag(Float.intBitsToFloat(0x7fc00001));
        assertThat(nanA).isEqualTo(new FloatTag(Float.intBitsToFloat(0x7fc00000)));
        assertThat(nanA).isNotEqualTo(nanB);
        assertThat(new FloatTag(0.0f)).isNotEqualTo(new FloatTag(-0.0f));
        assertThat(new DoubleTag(0.0d)).isNotEqualTo(new DoubleTag(-0.0d));
    }

    @Test
    void compoundKeepsInsertionOrderAndLastPutWins() {
        CompoundTag c = new CompoundTag().put("b", new IntTag(1)).put("a", new IntTag(2)).put("b", new IntTag(3));

        assertThat(c.keys()).containsExactly("b", "a");
        assertThat(c.get("b")).isEqualTo(new IntTag(3));
        assertThat(c.size()).isEqualTo(2);
        assertThat(c.containsKey("a")).isTrue();
        assertThat(c.get("missing")).isNull();
        assertThat(c.remove("a")).isEqualTo(new IntTag(2));
        assertThat(c.remove("a")).isNull();
        assertThat(c.isEmpty()).isFalse();
    }

    @Test
    void compoundTypedAccessorsReturnEmptyForMissingOrWrongType() {
        CompoundTag inner = new CompoundTag().put("k", new IntTag(1));
        CompoundTag c = new CompoundTag().put("inner", inner).put("name", new StringTag("world")).put("n", new IntTag(4));

        assertThat(c.getCompound("inner")).containsSame(inner);
        assertThat(c.getString("name")).isEqualTo(Optional.of("world"));
        assertThat(c.getCompound("name")).isEmpty();
        assertThat(c.getString("inner")).isEmpty();
        assertThat(c.getString("n")).isEmpty();
        assertThat(c.getCompound("missing")).isEmpty();
        assertThat(c.getString("missing")).isEmpty();
    }

    @Test
    void compoundViewsAreUnmodifiable() {
        CompoundTag c = new CompoundTag().put("a", new IntTag(1));

        assertThatThrownBy(() -> c.keys().clear()).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> c.entries().clear()).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void compoundRejectsNulls() {
        CompoundTag c = new CompoundTag();

        assertThatThrownBy(() -> c.put(null, new IntTag(1))).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> c.put("a", null)).isInstanceOf(NullPointerException.class);
    }

    @Test
    void listAdoptsElementTypeFromFirstElementAndRejectsMixing() {
        ListTag l = new ListTag();
        assertThat(l.elementType()).isEqualTo(Tag.TYPE_END);

        l.add(new IntTag(1));
        assertThat(l.elementType()).isEqualTo(Tag.TYPE_INT);
        assertThatThrownBy(() -> l.add(new LongTag(2))).isInstanceOf(IllegalArgumentException.class);

        l.add(new IntTag(2));
        assertThat(l.size()).isEqualTo(2);
        assertThat(l.get(1)).isEqualTo(new IntTag(2));
        assertThat(l.elements()).containsExactly(new IntTag(1), new IntTag(2));
        assertThatThrownBy(() -> l.elements().clear()).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void emptyListCarriesItsDeclaredElementType() {
        ListTag l = new ListTag(Tag.TYPE_STRING);

        assertThat(l.isEmpty()).isTrue();
        assertThat(l.elementType()).isEqualTo(Tag.TYPE_STRING);
        assertThatThrownBy(() -> l.add(new IntTag(1))).isInstanceOf(IllegalArgumentException.class);
        assertThat(l.add(new StringTag("ok")).size()).isEqualTo(1);
    }

    @Test
    void listRejectsInvalidElementTypeIds() {
        assertThatThrownBy(() -> new ListTag(-1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ListTag(13)).isInstanceOf(IllegalArgumentException.class);
        for (int type = Tag.TYPE_END; type <= Tag.TYPE_LONG_ARRAY; type++) {
            assertThat(new ListTag(type).elementType()).isEqualTo(type);
        }
    }
}
