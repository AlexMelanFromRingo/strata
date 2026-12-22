package org.alex_melan.strata.live;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/** The harness's own rules that need no server: where it may accept Mojang's EULA. Runs in {@code build}. */
class PaperServerTest {

    @Test
    void theEulaIsAcceptedOnlyBelowRunAndCorpus() {
        Path run = Path.of("/repo/run");

        assertThat(PaperServer.mayAcceptEula(Path.of("/repo/run/live/26.3/pregen"), run)).isTrue();
        assertThat(PaperServer.mayAcceptEula(Path.of("/repo/run/t14/mspt/server-strata"), run)).isTrue();
        assertThat(PaperServer.mayAcceptEula(Path.of("/repo/corpus/generated/gen-26.3-12345"), run)).isTrue();
        assertThat(PaperServer.mayAcceptEula(Path.of("/repo"), run)).isFalse();
        assertThat(PaperServer.mayAcceptEula(Path.of("/repo/docs"), run)).isFalse();
        assertThat(PaperServer.mayAcceptEula(Path.of("/repo/runaway"), run)).isFalse();
        assertThat(PaperServer.mayAcceptEula(Path.of("/srv/minecraft"), run)).isFalse();
        assertThat(PaperServer.mayAcceptEula(Path.of("/repo/run/../docs"), run)).as("normalized").isFalse();
    }
}
