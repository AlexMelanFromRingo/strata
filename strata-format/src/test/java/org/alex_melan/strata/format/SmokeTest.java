package org.alex_melan.strata.format;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.luben.zstd.Zstd;
import org.junit.jupiter.api.Test;

class SmokeTest {

    @Test
    void zstdNativeLoads() {
        byte[] original = {1, 2, 3};

        byte[] roundTripped = Zstd.decompress(Zstd.compress(original), original.length);

        assertThat(roundTripped).containsExactly(1, 2, 3);
    }
}
