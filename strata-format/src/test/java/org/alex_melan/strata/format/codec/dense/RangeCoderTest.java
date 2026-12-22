package org.alex_melan.strata.format.codec.dense;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Random;
import org.junit.jupiter.api.Test;

class RangeCoderTest {

    @Test
    void givesBackEveryBitAtAnyProbability() {
        Random rnd = new Random(1);
        for (int round = 0; round < 200; round++) {
            int n = rnd.nextInt(3000);
            int[] bits = new int[n];
            int[] odds = new int[n];
            RangeCoder encoder = RangeCoder.encoder();
            for (int i = 0; i < n; i++) {
                odds[i] = switch (round % 4) {
                    case 0 -> 1 + rnd.nextInt(RangeCoder.ONE - 1);
                    case 1 -> 1;
                    case 2 -> RangeCoder.ONE - 1;
                    default -> rnd.nextBoolean() ? Logistic.MIN_P : RangeCoder.ONE - Logistic.MIN_P;
                };
                bits[i] = round % 8 < 4 ? rnd.nextInt(2) : rnd.nextInt(RangeCoder.ONE) < odds[i] ? 1 : 0;
                assertThat(encoder.code(bits[i], odds[i])).isEqualTo(bits[i]);
            }
            byte[] code = encoder.finish();
            byte[] padded = new byte[code.length + 7];
            System.arraycopy(code, 0, padded, 3, code.length);
            RangeCoder decoder = RangeCoder.decoder(padded, 3, code.length);
            for (int i = 0; i < n; i++) {
                assertThat(decoder.code(0, odds[i])).as("bit %d of %d", i, n).isEqualTo(bits[i]);
            }
        }
    }

    @Test
    void costsWhatTheProbabilitiesSay() {
        Random rnd = new Random(2);
        RangeCoder encoder = RangeCoder.encoder();
        double bits = 0;
        for (int i = 0; i < 100_000; i++) {
            int p = Logistic.squash(rnd.nextInt(4000) - 2000);
            int bit = rnd.nextInt(RangeCoder.ONE) < p ? 1 : 0;
            encoder.code(bit, p);
            bits -= Math.log((bit == 1 ? p : RangeCoder.ONE - p) / (double) RangeCoder.ONE) / Math.log(2);
        }
        assertThat(encoder.finish().length * 8.0).isBetween(bits - 8, bits * 1.0001 + 16);
    }

    @Test
    void likelySequencesTakeAlmostNoBytes() {
        RangeCoder encoder = RangeCoder.encoder();
        for (int i = 0; i < 1000; i++) {
            encoder.code(1, RangeCoder.ONE - Logistic.MIN_P);
        }
        assertThat(encoder.finish().length).isLessThanOrEqualTo(1);
    }
}
