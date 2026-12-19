package org.alex_melan.strata.format.nbt;

import org.alex_melan.strata.format.nbt.ArrayTags.ByteArrayTag;
import org.alex_melan.strata.format.nbt.ArrayTags.IntArrayTag;
import org.alex_melan.strata.format.nbt.ArrayTags.LongArrayTag;
import org.alex_melan.strata.format.nbt.NumericTags.ByteTag;
import org.alex_melan.strata.format.nbt.NumericTags.DoubleTag;
import org.alex_melan.strata.format.nbt.NumericTags.FloatTag;
import org.alex_melan.strata.format.nbt.NumericTags.IntTag;
import org.alex_melan.strata.format.nbt.NumericTags.LongTag;
import org.alex_melan.strata.format.nbt.NumericTags.ShortTag;

/** Hand-built trees shared by the NBT tests. */
final class NbtSamples {

    private NbtSamples() {}

    /** A tree that contains every one of the 12 tag types at least once, plus awkward edge values. */
    static CompoundTag everyTagType() {
        CompoundTag nested = new CompoundTag()
                .put("inner", new IntTag(-7))
                .put("deeper", new CompoundTag().put("flag", new ByteTag((byte) 1)));

        ListTag listOfCompounds = new ListTag()
                .add(new CompoundTag().put("id", new StringTag("minecraft:stone")))
                .add(new CompoundTag().put("id", new StringTag("minecraft:dirt")).put("extra", new ShortTag((short) 3)));

        ListTag listOfLists = new ListTag().add(new ListTag().add(new IntTag(1)).add(new IntTag(2))).add(new ListTag());

        return new CompoundTag()
                .put("byte", new ByteTag((byte) -128))
                .put("short", new ShortTag(Short.MIN_VALUE))
                .put("int", new IntTag(Integer.MAX_VALUE))
                .put("long", new LongTag(Long.MIN_VALUE))
                .put("float", new FloatTag(Float.MIN_VALUE))
                .put("double", new DoubleTag(-0.0d))
                .put("nanFloat", new FloatTag(Float.intBitsToFloat(0x7fc01234)))
                .put("nanDouble", new DoubleTag(Double.longBitsToDouble(0x7ff8000000001234L)))
                .put("byteArray", new ByteArrayTag(new byte[] {0, 1, -1, 127, -128}))
                .put("emptyByteArray", new ByteArrayTag(new byte[0]))
                .put("string", new StringTag("h\u00e9llo \u4e16\u754c"))
                .put("modifiedUtf8", new StringTag("nul\u0000and\ud83d\ude00astral"))
                .put("emptyString", new StringTag(""))
                .put("listOfInts", new ListTag().add(new IntTag(3)).add(new IntTag(1)).add(new IntTag(2)))
                .put("emptyListOfEnd", new ListTag())
                .put("emptyListOfStrings", new ListTag(Tag.TYPE_STRING))
                .put("listOfCompounds", listOfCompounds)
                .put("listOfLists", listOfLists)
                .put("compound", nested)
                .put("emptyCompound", new CompoundTag())
                .put("intArray", new IntArrayTag(new int[] {Integer.MIN_VALUE, 0, 42}))
                .put("longArray", new LongArrayTag(new long[] {Long.MAX_VALUE, -1L, 0L}))
                .put("emptyLongArray", new LongArrayTag(new long[0]));
    }
}
