package org.alex_melan.strata.format.nbt;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.time.Duration;
import java.util.Arrays;
import org.alex_melan.strata.format.StrataFormatException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Reading must survive hostile or damaged input: only {@link StrataFormatException}, never OOM or a stack overflow. */
class NbtHardeningTest {

    private static final int END = 0;
    private static final int BYTE = 1;
    private static final int INT = 3;
    private static final int BYTE_ARRAY = 7;
    private static final int LIST = 9;
    private static final int COMPOUND = 10;
    private static final int INT_ARRAY = 11;
    private static final int LONG_ARRAY = 12;

    // ---- depth ---------------------------------------------------------------------------------------------------

    @Test
    void compoundNestingUpTo512LevelsIsAcceptedAndBeyondIsRejected() throws IOException {
        assertThat(NbtIo.MAX_DEPTH).isEqualTo(512);

        assertThatCode(() -> read(nestedCompoundBytes(512))).doesNotThrowAnyException();
        assertThatThrownBy(() -> read(nestedCompoundBytes(513)))
                .isInstanceOf(StrataFormatException.class)
                .hasMessageContaining("depth");
    }

    @Test
    void listNestingCountsTowardsTheSameLimit() {
        // root compound (depth 1) -> "l": list(depth 2) -> list(3) -> ... innermost is an empty list
        assertThatCode(() -> read(nestedListBytes(511))).doesNotThrowAnyException();
        assertThatThrownBy(() -> read(nestedListBytes(512)))
                .isInstanceOf(StrataFormatException.class)
                .hasMessageContaining("depth");
    }

    @Test
    void absurdNestingDoesNotOverflowTheStack() {
        assertThatThrownBy(() -> read(nestedCompoundBytes(200_000))).isInstanceOf(StrataFormatException.class);
        assertThatThrownBy(() -> read(nestedListBytes(200_000))).isInstanceOf(StrataFormatException.class);
    }

    // ---- lengths -------------------------------------------------------------------------------------------------

    @ParameterizedTest
    @ValueSource(ints = {BYTE_ARRAY, INT_ARRAY, LONG_ARRAY})
    void negativeArrayLengthIsRejected(int arrayType) {
        byte[] bytes = root(out -> {
            out.writeByte(arrayType);
            out.writeUTF("a");
            out.writeInt(-1);
        });

        assertThatThrownBy(() -> read(bytes))
                .isInstanceOf(StrataFormatException.class)
                .hasMessageContaining("negative");
    }

    @Test
    void negativeListLengthIsRejected() {
        byte[] bytes = root(out -> {
            out.writeByte(LIST);
            out.writeUTF("a");
            out.writeByte(INT);
            out.writeInt(-5);
        });

        assertThatThrownBy(() -> read(bytes)).isInstanceOf(StrataFormatException.class);
    }

    @ParameterizedTest
    @ValueSource(ints = {BYTE_ARRAY, INT_ARRAY, LONG_ARRAY})
    void hugeArrayLengthWithoutDataFailsWithoutAllocatingIt(int arrayType) {
        byte[] bytes = root(out -> {
            out.writeByte(arrayType);
            out.writeUTF("a");
            out.writeInt(Integer.MAX_VALUE);
            out.write(new byte[] {1, 2, 3, 4}); // far less than announced
        });

        assertThatThrownBy(() -> read(bytes)).isInstanceOf(StrataFormatException.class);
    }

    @ParameterizedTest
    @ValueSource(ints = {BYTE_ARRAY, INT_ARRAY, LONG_ARRAY})
    void arrayLengthThatFitsTheBudgetButNotTheInputFailsAsTruncated(int arrayType) {
        byte[] bytes = root(out -> {
            out.writeByte(arrayType);
            out.writeUTF("a");
            out.writeInt(1_000_000);
            out.write(new byte[100]);
        });

        assertThatThrownBy(() -> read(bytes))
                .isInstanceOf(StrataFormatException.class)
                .hasMessageContaining("truncated");
    }

    @Test
    void hugeListLengthWithoutDataFails() {
        byte[] bytes = root(out -> {
            out.writeByte(LIST);
            out.writeUTF("a");
            out.writeByte(INT);
            out.writeInt(Integer.MAX_VALUE);
            out.writeInt(1);
        });

        assertThatThrownBy(() -> read(bytes)).isInstanceOf(StrataFormatException.class);
    }

    @Test
    void nonEmptyListOfEndTagsIsRejected() {
        byte[] bytes = root(out -> {
            out.writeByte(LIST);
            out.writeUTF("a");
            out.writeByte(END);
            out.writeInt(1);
        });

        assertThatThrownBy(() -> read(bytes)).isInstanceOf(StrataFormatException.class);
    }

    @Test
    void emptyListOfEndTagsIsFineAndKeepsItsType() throws IOException {
        byte[] bytes = root(out -> {
            out.writeByte(LIST);
            out.writeUTF("a");
            out.writeByte(END);
            out.writeInt(0);
        });

        assertThat(((ListTag) read(bytes).get("a")).elementType()).isEqualTo(Tag.TYPE_END);
    }

    // ---- type ids ------------------------------------------------------------------------------------------------

    @ParameterizedTest
    @ValueSource(ints = {13, 14, 127, 200})
    void unknownTagTypeInACompoundIsRejected(int type) {
        byte[] bytes = root(out -> {
            out.writeByte(type);
            out.writeUTF("a");
            out.writeInt(0);
        });

        assertThatThrownBy(() -> read(bytes))
                .isInstanceOf(StrataFormatException.class)
                .hasMessageContaining(String.valueOf(type));
    }

    @Test
    void unknownListElementTypeIsRejected() {
        byte[] bytes = root(out -> {
            out.writeByte(LIST);
            out.writeUTF("a");
            out.writeByte(13);
            out.writeInt(0);
        });

        assertThatThrownBy(() -> read(bytes)).isInstanceOf(StrataFormatException.class);
    }

    @ParameterizedTest
    @ValueSource(ints = {END, BYTE, LIST, INT_ARRAY, 99})
    void rootMustBeACompound(int type) {
        byte[] bytes = bytes(out -> {
            out.writeByte(type);
            out.writeUTF("");
            out.writeInt(0);
        });

        assertThatThrownBy(() -> read(bytes)).isInstanceOf(StrataFormatException.class);
    }

    // ---- truncation and malformed strings ------------------------------------------------------------------------

    @Test
    void everyTruncationOfAValidDocumentIsAFormatException() throws IOException {
        byte[] full = NbtIoTest.write("", NbtSamples.everyTagType());
        assertThat(read(full)).isNotNull();

        for (int len = 0; len < full.length; len++) {
            byte[] prefix = Arrays.copyOf(full, len);
            assertThatThrownBy(() -> read(prefix))
                    .as("prefix of %d/%d bytes", len, full.length)
                    .isInstanceOf(StrataFormatException.class);
        }
    }

    @Test
    void malformedModifiedUtf8IsAFormatException() {
        byte[] bytes = bytes(out -> {
            out.writeByte(COMPOUND);
            out.writeShort(1);
            out.writeByte(0xFF); // not a valid modified UTF-8 lead byte
        });

        assertThatThrownBy(() -> read(bytes)).isInstanceOf(StrataFormatException.class);
    }

    // ---- budget --------------------------------------------------------------------------------------------------

    @Test
    void sizeBudgetStopsAnArrayTooBigForIt() {
        byte[] bytes = root(out -> {
            out.writeByte(LONG_ARRAY);
            out.writeUTF("a");
            out.writeInt(1 << 28); // 2 GiB of longs
        });

        assertThatThrownBy(() -> NbtIo.readNamedRoot(stream(bytes), 1L << 20))
                .isInstanceOf(StrataFormatException.class)
                .hasMessageContaining("budget");
    }

    @Test
    void defaultBudgetRejectsAnArrayOfMaxLengthBeforeReadingIt() {
        byte[] bytes = root(out -> {
            out.writeByte(LONG_ARRAY);
            out.writeUTF("a");
            out.writeInt(Integer.MAX_VALUE); // 16 GiB
        });

        assertThatThrownBy(() -> read(bytes))
                .isInstanceOf(StrataFormatException.class)
                .hasMessageContaining("budget");
    }

    @Test
    void sizeBudgetCountsPerTagOverheadNotJustInputBytes() {
        // 300 000 empty compounds are 1 byte each on the wire but ~100 bytes each on the heap.
        byte[] bytes = root(out -> {
            out.writeByte(LIST);
            out.writeUTF("a");
            out.writeByte(COMPOUND);
            out.writeInt(300_000);
            out.write(new byte[300_000]); // each End byte closes one empty compound
        });

        assertThatThrownBy(() -> NbtIo.readNamedRoot(stream(bytes), 8L << 20))
                .isInstanceOf(StrataFormatException.class)
                .hasMessageContaining("budget");
        assertThatCode(() -> read(bytes)).doesNotThrowAnyException();
    }

    @Test
    void aBudgetThatFitsTheDocumentLetsItThrough() throws IOException {
        byte[] full = NbtIoTest.write("", NbtSamples.everyTagType());

        CompoundTag parsed = NbtIo.readNamedRoot(stream(full), 1L << 20);

        assertThat(NbtEquality.semanticEquals(parsed, NbtSamples.everyTagType())).isTrue();
        assertThatThrownBy(() -> NbtIo.readNamedRoot(stream(full), 100)).isInstanceOf(StrataFormatException.class);
        assertThatThrownBy(() -> NbtIo.readNamedRoot(stream(full), -1)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void largeRealisticArraysStillReadFine() throws IOException {
        long[] longs = new long[300_000];
        int[] ints = new int[500_000];
        byte[] raw = new byte[1_000_000];
        for (int i = 0; i < longs.length; i++) {
            longs[i] = i * 0x9E3779B97F4A7C15L;
        }
        for (int i = 0; i < ints.length; i++) {
            ints[i] = i * 31 - 7;
        }
        for (int i = 0; i < raw.length; i++) {
            raw[i] = (byte) (i * 7);
        }
        CompoundTag root = new CompoundTag()
                .put("l", new ArrayTags.LongArrayTag(longs))
                .put("i", new ArrayTags.IntArrayTag(ints))
                .put("b", new ArrayTags.ByteArrayTag(raw));

        CompoundTag copy = NbtIoTest.reparse(NbtIoTest.write("", root));

        assertThat(((ArrayTags.LongArrayTag) copy.get("l")).value()).isEqualTo(longs);
        assertThat(((ArrayTags.IntArrayTag) copy.get("i")).value()).isEqualTo(ints);
        assertThat(((ArrayTags.ByteArrayTag) copy.get("b")).value()).isEqualTo(raw);
    }

    @Test
    void hostileInputsFailQuickly() {
        byte[] amplification = root(out -> {
            out.writeByte(LIST);
            out.writeUTF("a");
            out.writeByte(LIST);
            out.writeInt(Integer.MAX_VALUE);
        });

        org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
            assertThatThrownBy(() -> read(amplification)).isInstanceOf(StrataFormatException.class);
        });
    }

    // ---- helpers -------------------------------------------------------------------------------------------------

    @FunctionalInterface
    private interface Body {
        void write(DataOutputStream out) throws IOException;
    }

    private static CompoundTag read(byte[] bytes) throws IOException {
        return NbtIo.readNamedRoot(stream(bytes));
    }

    private static DataInputStream stream(byte[] bytes) {
        return new DataInputStream(new ByteArrayInputStream(bytes));
    }

    private static byte[] bytes(Body body) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            body.write(out);
        } catch (IOException e) {
            throw new AssertionError(e);
        }
        return bytes.toByteArray();
    }

    /** A root compound ("") whose content is {@code body}, closed with an End byte. */
    private static byte[] root(Body body) {
        return bytes(out -> {
            out.writeByte(COMPOUND);
            out.writeUTF("");
            body.write(out);
            out.writeByte(END);
        });
    }

    /** {@code levels} nested compounds, the root counts as level 1. */
    private static byte[] nestedCompoundBytes(int levels) {
        return bytes(out -> {
            out.writeByte(COMPOUND);
            out.writeUTF("");
            for (int i = 1; i < levels; i++) {
                out.writeByte(COMPOUND);
                out.writeUTF("a");
            }
            for (int i = 0; i < levels; i++) {
                out.writeByte(END);
            }
        });
    }

    /** A root compound holding {@code lists} lists nested in each other; the innermost is empty. */
    private static byte[] nestedListBytes(int lists) {
        return bytes(out -> {
            out.writeByte(COMPOUND);
            out.writeUTF("");
            out.writeByte(LIST);
            out.writeUTF("l");
            for (int i = 1; i < lists; i++) {
                out.writeByte(LIST); // element type of this list: list
                out.writeInt(1);
                // the single element is the next list, which starts with its own element type
            }
            out.writeByte(END); // innermost list: element type End ...
            out.writeInt(0); // ... and no elements
            out.writeByte(END); // closes the root compound
        });
    }
}
