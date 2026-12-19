package org.alex_melan.strata.format.anvil;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Optional;
import org.junit.jupiter.api.Test;

class RegionFileNamesTest {

    @Test
    void parsesRegionFileNames() {
        assertThat(RegionFileNames.parse("r.0.0.mca", "mca")).contains(new RegionCoords(0, 0));
        assertThat(RegionFileNames.parse("r.-3.17.mca", "mca")).contains(new RegionCoords(-3, 17));
        assertThat(RegionFileNames.parse("r.-1.-1.strata", "strata")).contains(new RegionCoords(-1, -1));
        assertThat(RegionFileNames.parse("r.2147483647.-2147483648.mca", "mca"))
                .contains(new RegionCoords(Integer.MAX_VALUE, Integer.MIN_VALUE));
    }

    @Test
    void extensionMayBeGivenWithItsDot() {
        assertThat(RegionFileNames.parse("r.4.5.mca", ".mca")).contains(new RegionCoords(4, 5));
        assertThat(RegionFileNames.name(4, 5, ".mca")).isEqualTo("r.4.5.mca");
    }

    @Test
    void rejectsEverythingElse() {
        for (String bad : new String[] {
            "r.0.0.mca.tmp", "r.0.mca", "r.0.0.0.mca", "r.a.0.mca", "r..0.mca", "r.0..mca", "R.0.0.mca", "c.0.0.mca",
            "r.0.0.MCA", "r.0.0.mcc", "x/r.0.0.mca", "r.01.0.mca", "r.-0.0.mca", "r.+1.0.mca", "r.2147483648.0.mca",
            "r. 1.0.mca", "r.1.0.mca\n", "", "mca"
        }) {
            assertThat(RegionFileNames.parse(bad, "mca")).as(bad).isEqualTo(Optional.empty());
        }
    }

    @Test
    void namesRoundTrip() {
        assertThat(RegionFileNames.name(-3, 17, "mca")).isEqualTo("r.-3.17.mca");
        for (int[] c : new int[][] {{0, 0}, {-1, 5}, {99, -99}, {Integer.MIN_VALUE, Integer.MAX_VALUE}}) {
            String name = RegionFileNames.name(c[0], c[1], "mca");
            assertThat(RegionFileNames.parse(name, "mca")).contains(new RegionCoords(c[0], c[1]));
        }
    }
}
