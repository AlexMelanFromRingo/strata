package org.alex_melan.strata.format.codec.dense;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.util.List;
import org.alex_melan.strata.format.codec.dense.TestChunks.Notation;
import org.alex_melan.strata.format.nbt.CompoundTag;
import org.alex_melan.strata.format.nbt.NbtEquality;
import org.alex_melan.strata.format.nbt.NbtIo;
import org.alex_melan.strata.format.nbt.StringTag;
import org.alex_melan.strata.format.nbt.Tag;
import org.junit.jupiter.api.Test;

class StateTableTest {

    @Test
    void readsAndWritesEveryNotation() throws Exception {
        StateTable states = DenseModels.newest().states;
        for (String name : List.of(
                "minecraft:air", "minecraft:stone", "minecraft:oak_log[axis=y]", "minecraft:oak_log[axis=x]",
                "minecraft:oak_stairs[facing=west,half=top,shape=inner_left,waterlogged=true]")) {
            int state = states.indexOf(name);
            assertThat(state).as(name).isPositive();
            for (int form = 0; form < StateTable.FORMS; form++) {
                byte[] entry = states.entry(state, form);
                // A string starts with its length, a compound with the type of its first field.
                boolean string = states.plain(state, form);
                Tag tag = read(string ? Tag.TYPE_STRING : Tag.TYPE_COMPOUND, entry);
                assertThat(states.lookup(tag)).as("%s in form %d", name, form).isEqualTo(state);
                assertThat(states.spells(tag, state, form)).isTrue();
            }
        }
    }

    private static Tag read(int type, byte[] payload) throws Exception {
        byte[] wrapped = new byte[payload.length + 7];
        wrapped[0] = Tag.TYPE_COMPOUND;
        wrapped[3] = (byte) type;
        System.arraycopy(payload, 0, wrapped, 6, payload.length);
        return NbtIo.readNamedRoot(new DataInputStream(new ByteArrayInputStream(wrapped))).get("");
    }

    @Test
    void theShortNotationIsAStringForDefaultStatesOnly() throws Exception {
        StateTable states = DenseModels.newest().states;
        int upright = states.indexOf("minecraft:oak_log[axis=y]");
        int lying = states.indexOf("minecraft:oak_log[axis=x]");
        assertThat(states.plain(upright, StateTable.FORM_SHORT)).isTrue();
        assertThat(states.plain(lying, StateTable.FORM_SHORT)).isFalse();
        assertThat(states.plain(upright, StateTable.FORM_LONG)).isFalse();
        assertThat(states.lookup(new StringTag("minecraft:oak_log"))).isEqualTo(upright);
        assertThat(NbtEquality.semanticEquals(
                        read(Tag.TYPE_COMPOUND, states.entry(lying, StateTable.FORM_LONG)),
                        TestChunks.entry("minecraft:oak_log[axis=x]", Notation.LONG)))
                .isTrue();
    }

    @Test
    void whatItDoesNotKnowIsZero() throws Exception {
        StateTable states = DenseModels.newest().states;
        assertThat(states.lookup(new StringTag("somemod:block"))).isZero();
        assertThat(states.lookup(TestChunks.entry("minecraft:oak_log[axis=q]", Notation.CLASSIC))).isZero();
        assertThat(states.lookup(TestChunks.entry("minecraft:oak_stairs[facing=west]", Notation.CLASSIC))).isZero();
        assertThat(states.lookup(new CompoundTag())).isZero();
        assertThat(states.lookup(new CompoundTag().put("Name", new CompoundTag()))).isZero();
        assertThat(states.lookup(TestChunks.entry("minecraft:stone", Notation.CLASSIC) instanceof CompoundTag c
                        ? c.put("extra", new StringTag("x"))
                        : null))
                .isZero();
    }
}
