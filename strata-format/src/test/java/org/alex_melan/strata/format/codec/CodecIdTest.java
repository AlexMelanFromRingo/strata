package org.alex_melan.strata.format.codec;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.alex_melan.strata.format.StrataFormatException;
import org.junit.jupiter.api.Test;

class CodecIdTest {

    @Test
    void idsRoundTripAndUnknownIdsAreRejected() throws Exception {
        assertThat(CodecId.RAW.id()).isZero();
        assertThat(CodecId.ZSTD.id()).isEqualTo(1);
        assertThat(CodecId.DENSE.id()).isEqualTo(2);
        for (CodecId codec : CodecId.values()) {
            assertThat(CodecId.of(codec.id())).isEqualTo(codec);
        }
        for (int bad : new int[] {3, 255, -1}) {
            assertThatThrownBy(() -> CodecId.of(bad))
                    .isInstanceOf(StrataFormatException.class)
                    .hasMessageContaining(Integer.toString(bad));
        }
    }
}
