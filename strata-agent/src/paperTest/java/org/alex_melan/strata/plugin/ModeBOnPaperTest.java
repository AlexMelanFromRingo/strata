package org.alex_melan.strata.plugin;

import static org.assertj.core.api.Assertions.assertThat;

import com.mojang.serialization.Dynamic;
import io.papermc.paper.world.migration.WorldFolderMigration;
import java.io.IOException;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BiFunction;
import net.minecraft.SharedConstants;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.Tag;
import net.minecraft.server.Bootstrap;
import net.minecraft.util.datafix.DataFixers;
import net.minecraft.util.worldupdate.UpgradeProgress;
import net.minecraft.world.level.chunk.storage.RegionFileStorage;
import net.minecraft.world.level.storage.LevelStorageSource;
import org.alex_melan.strata.agent.AgentLink;
import org.alex_melan.strata.agent.AgentLink.Transformation;
import org.alex_melan.strata.format.guard.WorldGuard;
import org.alex_melan.strata.format.nbt.NbtIo;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Mode B on Paper's real classes, transformed by the real agent: this JVM runs with {@code -javaagent} (the
 * {@code agentTest} task of both adapter modules, each with its own Paper dev bundle).
 */
@org.junit.jupiter.api.Tag("agent")
class ModeBOnPaperTest {

    @TempDir
    Path server;

    private Path world;
    private final List<String> severe = new ArrayList<>();
    private final GuardLog log = new GuardLog() {
        @Override
        public void info(String message) {}

        @Override
        public void warning(String message) {
            severe.add(message);
        }

        @Override
        public void severe(String message) {
            severe.add(message);
        }
    };

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        WorldFolderMigration.didInitialLoad = true; // else a file fix waits 30 s for the administrator
    }

    @BeforeEach
    void world() throws IOException {
        world = Files.createDirectories(server.resolve("world"));
    }

    @AfterEach
    void noHooks() {
        AgentLink agent = agent();
        for (Transformation transformation : Transformation.values()) {
            agent.unhook(transformation);
        }
    }

    private static AgentLink agent() {
        return AgentLink.find().orElseThrow(() -> new AssertionError("the agent does not run in this JVM"));
    }

    private LevelDatHooks hooks() {
        return LevelDatHooks.install(agent(), LevelStorageSource.class.getClassLoader(), log).orElseThrow();
    }

    /** A {@code Data} compound as this Paper version writes it, of the given data version. */
    private static CompoundTag data(int dataVersion, long time) {
        CompoundTag version = new CompoundTag();
        version.putString("Name", SharedConstants.getCurrentVersion().name());
        version.putInt("Id", dataVersion);
        version.putString("Series", "main");
        version.putBoolean("Snapshot", false);
        CompoundTag data = new CompoundTag();
        data.put("Version", version);
        data.putInt("version", 19133);
        data.putInt("DataVersion", dataVersion);
        data.putString("LevelName", "world");
        data.putLong("LastPlayed", time);
        return data;
    }

    private static int current() {
        return SharedConstants.getCurrentVersion().dataVersion().version();
    }

    private static Dynamic<Tag> dynamic(CompoundTag data) {
        return new Dynamic<>(NbtOps.INSTANCE, data);
    }

    private LevelStorageSource.LevelStorageAccess open() throws IOException {
        return LevelStorageSource.createDefault(server).createAccess("world");
    }

    private String seriesOnDisk(String file) throws IOException {
        return NbtIo.readGzip(world.resolve(file)).getCompound("Data").orElseThrow().getCompound("Version")
                .orElseThrow().getString("Series").orElseThrow();
    }

    private static String series(Dynamic<?> data) {
        return data.get("Version").get("Series").asString("(none)");
    }

    /** What the server decides on ({@code Main}, {@code WorldMigrationSupport}): does it open this world? */
    private static boolean opens(LevelStorageSource.LevelStorageAccess access) throws IOException {
        return access.fixAndGetSummaryFromTag(access.getUnfixedDataTagWithFallback()).isCompatible();
    }

    // ---- the transformations -------------------------------------------------------------------------------------

    @Test
    void theAgentKnowsAllFourPlacesInThisPaperVersion() {
        AgentLink agent = agent();
        for (Transformation transformation : Transformation.values()) {
            assertThat(agent.ensure(transformation, LevelStorageSource.class.getClassLoader()))
                    .as(transformation + ": " + agent.problem(transformation)).isTrue();
        }
    }

    @Test
    void theRegionCacheIsNotFinalAnyMore() throws Exception {
        assertThat(Modifier.isFinal(RegionFileStorage.class.getDeclaredField("regionCache").getModifiers()))
                .isFalse();
        assertThat(AgentMode.regionCacheIsReplaceable()).isTrue();
        assertThat(AgentMode.describe(hooks())).isEqualTo("Paper integration: mode B (Strata agent): region cache made"
                + " replaceable, level.dat written protected by the server itself");
    }

    @Test
    void withoutThePluginPaperReadsAndWritesAsBefore() throws IOException {
        try (LevelStorageSource.LevelStorageAccess access = open()) {
            access.saveLevelData(dynamic(data(current(), 1)));

            assertThat(seriesOnDisk("level.dat")).isEqualTo("main");
            assertThat(opens(access)).isTrue();

            WorldGuard.arm(world);
            assertThat(opens(access)).as("a protected world is refused").isFalse();
        }
    }

    @Test
    void aHookThatFailsDoesNotCostASave() throws IOException {
        agent().hook(Transformation.LEVEL_WRITE, (where, value) -> {
            throw new NoClassDefFoundError("the plugin's class loader is closed");
        });
        agent().hook(Transformation.LEVEL_READ, (where, value) -> {
            throw new IllegalStateException("a bug in the plugin");
        });
        java.io.PrintStream err = System.err;
        java.io.ByteArrayOutputStream printed = new java.io.ByteArrayOutputStream();
        System.setErr(new java.io.PrintStream(printed, true));
        try (LevelStorageSource.LevelStorageAccess access = open()) {
            access.saveLevelData(dynamic(data(current(), 1)));

            assertThat(seriesOnDisk("level.dat")).isEqualTo("main");
            assertThat(opens(access)).isTrue();
        } finally {
            System.setErr(err);
        }
        assertThat(printed.toString()).contains("the plugin's class loader is closed", "a bug in the plugin");
    }

    // ---- the guard -----------------------------------------------------------------------------------------------

    @Test
    void aGuardedWorldIsWrittenArmedFromItsFirstSaveOn() throws IOException {
        LevelDatHooks hooks = hooks();
        hooks.guard(world);
        CompoundTag data = data(current(), 1);
        try (LevelStorageSource.LevelStorageAccess access = open()) {
            access.saveLevelData(dynamic(data));
            assertThat(seriesOnDisk("level.dat")).isEqualTo("strata");
            assertThat(WorldGuard.originalSeries(world)).isEqualTo("main");

            access.saveLevelData(dynamic(data(current(), 2)));
            assertThat(seriesOnDisk("level.dat")).isEqualTo("strata");
            assertThat(seriesOnDisk("level.dat_old")).isEqualTo("strata");
        }
        assertThat(series(dynamic(data))).as("the tag the server keeps using").isEqualTo("main");
        assertThat(severe).isEmpty();

        WorldGuard.disarm(world);
        CompoundTag root = net.minecraft.nbt.NbtIo.readCompressed(world.resolve("level.dat"),
                NbtAccounter.unlimitedHeap());
        assertThat(root.getCompoundOrEmpty("Data")).as("nothing else is changed").isEqualTo(data(current(), 2));
    }

    @Test
    void onlyAnOpenedWorldIsReadWithItsOriginalSeries() throws IOException {
        LevelDatHooks hooks = hooks();
        try (LevelStorageSource.LevelStorageAccess access = open()) {
            hooks.guard(world);
            access.saveLevelData(dynamic(data(current(), 1)));
            access.saveLevelData(dynamic(data(current(), 2)));
            assertThat(opens(access)).as("guarded, but the plugin has not opened it").isFalse();

            hooks.open(world);
            assertThat(opens(access)).isTrue();
            assertThat(series(access.getUnfixedDataTag(false))).isEqualTo("main");
            assertThat(series(access.getUnfixedDataTag(true))).as("level.dat_old").isEqualTo("main");
            assertThat(seriesOnDisk("level.dat")).isEqualTo("strata");

            // Paper falls back to level.dat_old and puts it in the place of a damaged level.dat
            Files.write(world.resolve("level.dat"), new byte[] {1, 2, 3});
            assertThat(opens(access)).isTrue();
            assertThat(seriesOnDisk("level.dat")).isEqualTo("strata");
        }
        assertThat(severe).isEmpty();
    }

    @Test
    void anotherWorldOfTheSameServerIsLeftAlone() throws IOException {
        LevelDatHooks hooks = hooks();
        hooks.guard(server.resolve("other"));
        hooks.open(server.resolve("other"));
        try (LevelStorageSource.LevelStorageAccess access = open()) {
            access.saveLevelData(dynamic(data(current(), 1)));

            assertThat(seriesOnDisk("level.dat")).isEqualTo("main");
            assertThat(world.resolve("strata")).doesNotExist();

            WorldGuard.arm(world);
            assertThat(opens(access)).isFalse();
        }
    }

    @Test
    void withoutARecordTheWorldStaysClosed() throws IOException {
        LevelDatHooks hooks = hooks();
        hooks.guard(world);
        hooks.open(world);
        try (LevelStorageSource.LevelStorageAccess access = open()) {
            access.saveLevelData(dynamic(data(current(), 1)));
            Files.delete(world.resolve(WorldGuard.RECORD));

            assertThat(opens(access)).isFalse();
        }
        assertThat(severe).singleElement().asString().contains("guard.properties").contains("refuse to open");
    }

    @Test
    void whatCannotBeProtectedIsSavedAllTheSameAndReportedOnce() throws IOException {
        LevelDatHooks hooks = hooks();
        hooks.guard(world);
        Files.write(world.resolve("strata"), new byte[1]); // no folder: the original series cannot be recorded
        try (LevelStorageSource.LevelStorageAccess access = open()) {
            access.saveLevelData(dynamic(data(current(), 1)));
            access.saveLevelData(dynamic(data(current(), 2)));

            assertThat(seriesOnDisk("level.dat")).isEqualTo("main");
            assertThat(severe).singleElement().asString().contains("without the protection");

            Files.delete(world.resolve("strata"));
            access.saveLevelData(dynamic(data(current(), 3)));
            assertThat(seriesOnDisk("level.dat")).isEqualTo("strata");
        }
    }

    // ---- the upgrade of a world to a newer Minecraft --------------------------------------------------------------

    /** The newest data version whose worlds this Paper version upgrades by rebuilding their folder. */
    private static int beforeTheLastFileFix() {
        int version = current();
        while (!DataFixers.getFileFixer().requiresFileFixing(version)) {
            version--;
        }
        return version;
    }

    private Dynamic<?> upgrade(LevelStorageSource.LevelStorageAccess access) throws Exception {
        return DataFixers.getFileFixer().fix(access, access.getUnfixedDataTagWithFallback(), new UpgradeProgress());
    }

    @Test
    void anUpgradedWorldFolderIsArmedBeforeItReplacesTheWorld() throws Exception {
        LevelDatHooks hooks = hooks();
        hooks.guard(world);
        hooks.open(world);
        Path region = Files.createDirectories(world.resolve("dimensions/minecraft/overworld/region"));
        Files.write(region.resolve("r.0.0.strata"), new byte[] {7});
        List<String> seen = new ArrayList<>();
        BiFunction<Object, Object, Object> spy = (worldFolder, newWorld) -> {
            Object result = hooks.replacing(worldFolder, newWorld);
            seen.add(Path.of(newWorld.toString()).getFileName() + " " + armed((Path) newWorld));
            return result;
        };
        agent().hook(Transformation.LEVEL_REPLACE, spy);
        try (LevelStorageSource.LevelStorageAccess access = open()) {
            access.saveLevelData(dynamic(data(beforeTheLastFileFix(), 1)));
            assertThat(seriesOnDisk("level.dat")).isEqualTo("strata");

            Dynamic<?> upgraded = upgrade(access);

            assertThat(series(upgraded)).isEqualTo("main");
            assertThat(opens(access)).isTrue();
        }
        assertThat(seen).containsExactly("new_world true");
        assertThat(seriesOnDisk("level.dat")).isEqualTo("strata");
        assertThat(WorldGuard.originalSeries(world)).isEqualTo("main");
        assertThat(region.resolve("r.0.0.strata")).hasBinaryContent(new byte[] {7});
        assertThat(severe).isEmpty();
    }

    @Test
    void withoutTheHookAnUpgradeWouldLeaveTheWorldUnarmed() throws Exception { // why that hook exists
        LevelDatHooks hooks = hooks();
        hooks.guard(world);
        hooks.open(world);
        agent().unhook(Transformation.LEVEL_REPLACE);
        try (LevelStorageSource.LevelStorageAccess access = open()) {
            access.saveLevelData(dynamic(data(beforeTheLastFileFix(), 1)));

            upgrade(access);
        }
        assertThat(seriesOnDisk("level.dat")).isEqualTo("main");
    }

    private static boolean armed(Path folder) {
        try {
            return WorldGuard.isArmed(folder);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }
}
