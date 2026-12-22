package org.alex_melan.strata.plugin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The search for dimension folders below {@code dimensions/}, and links in a world folder that lead nowhere. */
class DimensionFoldersTest {

    @TempDir
    Path tmp;

    private Path dimensions() {
        return tmp.resolve("world/dimensions");
    }

    private Path folder(String path) throws IOException {
        return Files.createDirectories(dimensions().resolve(path));
    }

    @Test
    void everyFolderWithAStorageFolderIsADimensionAtAnyDepth() throws IOException {
        folder("foo/bar/baz/poi");
        folder("minecraft/overworld/region");
        folder("minecraft/overworld/entities");
        folder("minecraft/empty/data");

        assertThat(DimensionFolders.find(dimensions())).containsExactly(
                dimensions().resolve("foo/bar/baz"), dimensions().resolve("minecraft/overworld"));
    }

    @Test
    void aDimensionNamedLikeAStorageFolderIsFoundAndItsParentIsNoDimension() throws IOException {
        // R37: the dimensions ns:poi and ns:region/deep; dimensions/ns itself is only their namespace
        folder("ns/poi/region");
        folder("ns/region/deep/entities");

        assertThat(DimensionFolders.find(dimensions())).containsExactly(
                dimensions().resolve("ns/poi"), dimensions().resolve("ns/region/deep"));
    }

    @Test
    void regionFilesDirectlyInANamespaceStillCount() throws IOException {
        // no dimension Minecraft could name, but files Strata must not overlook
        Files.write(folder("ns/region").resolve("r.0.0.strata"), new byte[8]);

        assertThat(DimensionFolders.find(dimensions())).containsExactly(dimensions().resolve("ns"));
    }

    @Test
    void anUnreadableFolderInsideAStorageFolderIsSkippedUnlessItMayBeAStorageFolder() throws IOException {
        Path sub = folder("minecraft/overworld/region/sub");
        Path region = folder("ns/poi/region");
        try {
            Assumptions.assumeTrue(PluginGlueTest.lockOut(sub), "permissions do not apply here");
            assertThat(DimensionFolders.find(dimensions())).containsExactly(
                    dimensions().resolve("minecraft/overworld"), dimensions().resolve("ns/poi"));

            PluginGlueTest.lockOut(region); // the region files of ns:poi may be in there
            assertThatThrownBy(() -> DimensionFolders.find(dimensions())).isInstanceOf(IOException.class)
                    .hasMessageContaining("ns/poi/region");
        } finally {
            PluginGlueTest.unlock(sub);
            PluginGlueTest.unlock(region);
        }
    }

    @Test
    void linksAreFollowedAndALinkBackUpIsSkipped() throws IOException {
        Path disk = Files.createDirectories(tmp.resolve("disk/the_end/region"));
        Path minecraft = folder("minecraft");
        Files.createSymbolicLink(minecraft.resolve("the_end"), disk.getParent());
        Files.createSymbolicLink(minecraft.resolve("loop"), dimensions());
        Files.createSymbolicLink(folder("minecraft/overworld/region").resolve("up"), dimensions());

        assertThat(DimensionFolders.find(dimensions())).containsExactly(
                minecraft.resolve("overworld"), minecraft.resolve("the_end"));
    }

    @Test
    void aLinkThatLeadsNowhereIsNotAMissingDimension() throws IOException {
        // the disk with the nether is not mounted: whether there is Strata data cannot be told
        Files.createSymbolicLink(folder("minecraft").resolve("the_nether"), tmp.resolve("disk/the_nether"));

        assertThatThrownBy(() -> DimensionFolders.find(dimensions())).isInstanceOf(IOException.class)
                .hasMessageContaining("the_nether").hasMessageContaining("leads nowhere");
        assertThatThrownBy(() -> DimensionFolders.requireNoBrokenLink(tmp.resolve("world")))
                .isInstanceOf(IOException.class).hasMessageContaining("the_nether");
    }

    @Test
    void brokenLinksToStorageFoldersAreSeenWhereverStrataWrites() throws IOException {
        Path world = Files.createDirectories(tmp.resolve("world"));
        DimensionFolders.requireNoBrokenLink(world); // nothing there: nothing is broken
        Path gone = tmp.resolve("gone");
        for (String link : new String[] {"region", "poi", "DIM-1", "DIM1", "dimensions"}) {
            Files.createSymbolicLink(world.resolve(link), gone);
            assertThatThrownBy(() -> DimensionFolders.requireNoBrokenLink(world)).as(link)
                    .isInstanceOf(IOException.class).hasMessageContaining(link);
            Files.delete(world.resolve(link));
        }
        Files.createSymbolicLink(Files.createDirectories(world.resolve("DIM1")).resolve("entities"), gone);
        assertThatThrownBy(() -> DimensionFolders.requireNoBrokenLink(world)).isInstanceOf(IOException.class)
                .hasMessageContaining("entities");
        Files.delete(world.resolve("DIM1/entities"));

        // a link that no server reads region files through does not matter
        Files.createSymbolicLink(world.resolve("backups"), gone);
        Files.createSymbolicLink(folder("minecraft/overworld/region").resolve("old-copy"), gone);
        DimensionFolders.requireNoBrokenLink(world);
    }

    @Test
    void aMissingFolderHasNoDimensions() throws IOException {
        assertThat(DimensionFolders.find(dimensions())).isEmpty();
    }
}
