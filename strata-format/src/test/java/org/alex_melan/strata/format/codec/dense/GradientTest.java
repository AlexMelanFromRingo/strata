package org.alex_melan.strata.format.codec.dense;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** Compares with rows of blocks (x = 0 to 15 at z = 0 of a chunk) from worlds that Paper 26.3 generated. */
class GradientTest {

    @Test
    void reproducesTheBedrockAndDeepslateOfTheOverworld() {
        Gradient noise = new Gradient(Gradient.OVERWORLD, 12345);
        String[] bedrock = {
            "########.#####.#", // y = -63
            ".#.#######.###.#", // y = -62
            ".#..#.#.....##.#", // y = -61
            "...............#", // y = -60
        };
        String[] deepslate = {
            "###.############", // y = 1
            "..#.###.#.######", // y = 2
            "..#.#.#.#..####.", // y = 3
            "...##.....##..#.", // y = 4
            "...##.....##..#.", // y = 5
            "....#.....##..#.", // y = 6
            "...##...........", // y = 7
        };
        for (int x = 0; x < 16; x++) {
            assertThat(noise.bedrock(-27 * 16 + x, -64, 0, -64)).isTrue();
            for (int i = 0; i < bedrock.length; i++) {
                assertThat(noise.bedrockLayer(-63 + i, -64)).isTrue();
                assertThat(noise.bedrock(-27 * 16 + x, -63 + i, 0, -64))
                        .as("bedrock at x=%d, y=%d", x, -63 + i)
                        .isEqualTo(bedrock[i].charAt(x) == '#');
            }
            for (int i = 0; i < deepslate.length; i++) {
                assertThat(noise.deepslateLayer(1 + i)).isTrue();
                assertThat(noise.deepslate(-27 * 16 + x, 1 + i, 0))
                        .as("deepslate at x=%d, y=%d", x, 1 + i)
                        .isEqualTo(deepslate[i].charAt(x) == '#');
            }
        }
        assertThat(noise.bedrockLayer(-59, -64)).isFalse();
        assertThat(noise.bedrockLayer(125, -64)).isFalse();
        assertThat(noise.deepslateLayer(0)).isFalse();
        assertThat(noise.deepslateLayer(8)).isFalse();
    }

    @Test
    void reproducesTheFloorAndTheRoofOfTheNether() {
        Gradient noise = new Gradient(Gradient.NETHER, 8675309);
        String[] floor = {
            "#######..#######", // y = 1
            "###..#..###.###.", // y = 2
            "###...#..#.#..#.", // y = 3
            "..#.....#.......", // y = 4
        };
        String[] roof = {
            "...#............", // y = 123
            "..#......#..#.#.", // y = 124
            ".#...##.####.##.", // y = 125
            "#######.#.#####.", // y = 126
            "################", // y = 127
        };
        for (int x = 0; x < 16; x++) {
            for (int i = 0; i < floor.length; i++) {
                assertThat(noise.bedrock(-32 * 16 + x, 1 + i, 0, 0))
                        .as("floor at x=%d, y=%d", x, 1 + i)
                        .isEqualTo(floor[i].charAt(x) == '#');
            }
            for (int i = 0; i < roof.length; i++) {
                assertThat(noise.bedrockLayer(123 + i, 0)).isTrue();
                assertThat(noise.bedrock(-32 * 16 + x, 123 + i, 0, 0))
                        .as("roof at x=%d, y=%d", x, 123 + i)
                        .isEqualTo(roof[i].charAt(x) == '#');
            }
        }
        assertThat(noise.deepslateLayer(5)).isFalse();
    }

    @Test
    void noneOfThemPredictsNothing() {
        Gradient noise = new Gradient(Gradient.NONE, 0);
        for (int y = -64; y < 320; y++) {
            assertThat(noise.bedrockLayer(y, -64)).isFalse();
            assertThat(noise.deepslateLayer(y)).isFalse();
        }
    }
}
