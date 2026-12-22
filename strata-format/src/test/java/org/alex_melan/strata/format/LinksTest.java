package org.alex_melan.strata.format;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.alex_melan.strata.format.testutil.TestFiles;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LinksTest {

    @Test
    void filesAndFoldersAreNoLinks(@TempDir Path dir) throws IOException {
        for (Path path : new Path[] {dir, Files.writeString(dir.resolve("file"), "x"), dir.resolve("missing")}) {
            assertThat(Links.isLink(path)).as(path.toString()).isFalse();
            assertThat(Links.isBroken(path)).as(path.toString()).isFalse();
        }
    }

    /** On Windows, where the user may not create symbolic links, these are junctions. */
    @Test
    void aLinkIsBrokenWhenItsTargetIsGone(@TempDir Path dir) throws IOException {
        Path target = Files.createDirectory(dir.resolve("target"));
        Path link = TestFiles.link(dir.resolve("link"), target);
        assertThat(Links.isLink(link)).isTrue();
        assertThat(Links.isBroken(link)).isFalse();

        Files.delete(target);
        assertThat(Links.isLink(link)).isTrue();
        assertThat(Links.isBroken(link)).isTrue();
    }
}
