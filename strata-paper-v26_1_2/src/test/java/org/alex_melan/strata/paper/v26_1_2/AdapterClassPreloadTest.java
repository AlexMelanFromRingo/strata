package org.alex_melan.strata.paper.v26_1_2;

import static org.alex_melan.strata.paper.v26_1_2.TestWorld.sampleChunkTag;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ca.spottedleaf.moonrise.patches.chunk_system.io.MoonriseRegionFileIO.RegionDataController.ReadData;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.stream.Stream;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.storage.RegionFile;
import net.minecraft.world.level.chunk.storage.RegionFileStorage;
import net.minecraft.world.level.chunk.storage.RegionFileVersion;
import org.alex_melan.strata.format.StorageType;
import org.alex_melan.strata.plugin.Compatibility;
import org.alex_melan.strata.plugin.Mode;
import org.alex_melan.strata.plugin.PaperVersionGate;
import org.alex_melan.strata.plugin.WorldBackend;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Paper closes the plugin's class loader before the final save, so every adapter class that region I/O can need must
 * already be loaded by then. The plugin's {@code ClassPreloader} loads every class of the plugin jar under the adapter's
 * package (derived from the adapter class name, as {@code StrataPlugin} does). These tests prove that this covers the
 * adapter completely: the adapter is loaded from a jar by its own loader, preloaded, the loader is closed (and its
 * parent refuses adapter classes), and then everything Paper does with a region storage still works.
 */
class AdapterClassPreloadTest {

    @TempDir
    Path tmp;

    @BeforeAll
    static void bootstrap() {
        TestWorld.bootstrap();
    }

    @Test
    void adapterIsTheOneThePluginLoadsFor26_1_2() {
        PaperVersionGate.Decision decision = PaperVersionGate.decide("26.1.2", OptionalInt.of(74),
                Compatibility.FINGERPRINT, false, Optional::empty, Map.of());
        assertThat(decision.adapterClass()).isEqualTo(Adapter.class.getName());
    }

    @Test
    void adapterUsesNoLambdas() throws IOException {
        // A lambda's class is spun at its first use; keep adapter code to classes that exist in the jar.
        for (Path file : adapterClassFiles()) {
            String constants = new String(Files.readAllBytes(file), StandardCharsets.ISO_8859_1);
            assertThat(constants).as(file.getFileName().toString()).doesNotContain("java/lang/invoke/LambdaMetafactory");
        }
    }

    @Test
    void everyAdapterClassIsPreloadedAndSufficesAfterTheLoaderCloses() throws Exception {
        String adapterClass = Adapter.class.getName();
        // StrataPlugin.prepareForShutdown: the adapter's package, from the class name the version gate chose
        String adapterPackage = adapterClass.substring(0, adapterClass.lastIndexOf('.') + 1).replace('.', '/');
        Path jar = tmp.resolve("strata.jar");
        List<String> classes = writeJar(jar, adapterPackage);
        assertThat(classes).contains(adapterPackage + "Adapter.class", adapterPackage + "StrataRegionCache.class",
                adapterPackage + "StrataRegionFile.class", adapterPackage + "StrataRegionFileVersion.class");
        assertThat(classes).anyMatch(name -> name.contains("$")); // nested classes (the proxy's handler) are included

        URLClassLoader loader = new URLClassLoader(new URL[] {jar.toUri().toURL()},
                new HidingLoader(getClass().getClassLoader(), Adapter.class.getPackageName() + "."));
        int preloaded = preload(jar, loader, List.of("org/alex_melan/strata/plugin/", "org/alex_melan/strata/format/",
                "com/github/luben/zstd/", adapterPackage));
        assertThat(preloaded).as("every class of the adapter loads on Paper 26.1.2").isEqualTo(classes.size());
        Class<?> adapterType = Class.forName(adapterClass, false, loader);
        assertThat(adapterType.getClassLoader()).isSameAs(loader);
        loader.close(); // as Paper does when it disables the plugin
        assertThatThrownBy(() -> Class.forName(adapterPackage.replace('/', '.') + "NotPreloaded", false, loader))
                .isInstanceOf(ClassNotFoundException.class);

        TestWorld world = new TestWorld(tmp.resolve("world"), Mode.LAZY);
        RegionFileStorage storage = world.storage("region", "chunk", false);
        Object adapter = adapterType.getDeclaredConstructor().newInstance();
        Method install = adapterType.getDeclaredMethod("install", RegionFileStorage.class, StorageType.class,
                WorldBackend.class);
        install.setAccessible(true);
        try {
            install.invoke(adapter, storage, StorageType.CHUNK, world.world);
        } catch (InvocationTargetException e) {
            throw new AssertionError(e.getCause());
        }
        assertThat(storage.regionCache.getClass().getClassLoader()).isSameAs(loader);

        exercise(storage, world, loader);
    }

    /** Everything Paper does with a region storage, including the error paths of the adapter. */
    private static void exercise(RegionFileStorage storage, TestWorld world, ClassLoader adapterLoader)
            throws Exception {
        CompoundTag tag = sampleChunkTag(3, -7);
        storage.moonrise$finishWrite(3, -7, storage.moonrise$startWrite(3, -7, tag));
        ReadData rd = storage.moonrise$readData(3, -7);
        assertThat(storage.moonrise$finishRead(3, -7, rd)).isEqualTo(tag);
        ChunkPos legacy = new ChunkPos(70, 70);
        storage.write(legacy, sampleChunkTag(70, 70));
        assertThat(storage.read(legacy)).isEqualTo(sampleChunkTag(70, 70));
        storage.write(legacy, null);
        assertThat(storage.read(legacy)).isNull();
        storage.moonrise$finishWrite(3, -7, storage.moonrise$startWrite(3, -7, null));
        assertThat(storage.moonrise$readData(3, -7).result()).isEqualTo(ReadData.ReadResult.NO_DATA);
        storage.flush();

        RegionFile region = storage.getRegionFile(new ChunkPos(3, -7));
        assertThat(region.getClass().getClassLoader()).isSameAs(adapterLoader);
        // The stream wrappers are proxies of Paper's private StreamWrapper: their class lives in Paper's loader
        // (created at install), their handler is an adapter class (in the jar, so preloaded).
        RegionFileVersion version = (RegionFileVersion) field(RegionFile.class, "version").get(region);
        for (String wrapper : new String[] {"inputWrapper", "outputWrapper"}) {
            Object w = field(RegionFileVersion.class, wrapper).get(version);
            assertThat(Proxy.isProxyClass(w.getClass())).isTrue();
            assertThat(w.getClass().getClassLoader()).isSameAs(RegionFileVersion.class.getClassLoader());
            assertThat(Proxy.getInvocationHandler(w).getClass().getClassLoader()).isSameAs(adapterLoader);
            assertThat(w.toString()).contains("Strata");
        }
        OutputStream sink = new java.io.ByteArrayOutputStream();
        assertThat(version.wrap(sink)).isNotSameAs(sink);

        // Error paths: a buffer Strata did not encode, then a region file used after it was closed
        java.nio.ByteBuffer foreign = java.nio.ByteBuffer.allocate(8).putInt(4).put((byte) 2).flip();
        Method write = region.getClass().getDeclaredMethod("write", ChunkPos.class, java.nio.ByteBuffer.class);
        write.setAccessible(true);
        assertThatThrownBy(() -> invoke(write, region, new ChunkPos(3, -7), foreign)).isInstanceOf(IOException.class);
        synchronized (storage) {
            storage.regionCache.remove(ChunkPos.pack(0, -1));
        }
        region.close();
        // After close, reads go through a temporary reference to the bridge; writes are refused
        assertThat(region.getChunkDataInputStream(new ChunkPos(3, -7))).isNull(); // deleted above
        assertThat(region.hasChunk(new ChunkPos(3, -7))).isFalse();
        assertThatThrownBy(region::flush).isInstanceOf(IOException.class).hasMessageContaining("region closed");

        storage.close();
        assertThat(world.world.openRegions()).isZero();
    }

    private static Object invoke(Method method, Object target, Object... args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }

    private static Field field(Class<?> owner, String name) throws NoSuchFieldException {
        Field f = owner.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    /** The plugin's ClassPreloader (package-private in strata-plugin), exactly as the plugin calls it. */
    private static int preload(Path jar, ClassLoader loader, List<String> packages) throws Exception {
        Class<?> preloader = Class.forName("org.alex_melan.strata.plugin.ClassPreloader");
        Method preload = preloader.getDeclaredMethod("preload", Path.class, ClassLoader.class, List.class);
        preload.setAccessible(true);
        return (Integer) preload.invoke(null, jar, loader, packages);
    }

    private static Path adapterClassesDir() throws Exception {
        return Path.of(Adapter.class.getProtectionDomain().getCodeSource().getLocation().toURI());
    }

    private static List<Path> adapterClassFiles() throws IOException {
        Path base;
        try {
            base = adapterClassesDir();
        } catch (Exception e) {
            throw new IOException(e);
        }
        Path pkg = base.resolve(Adapter.class.getPackageName().replace('.', '/'));
        try (Stream<Path> files = Files.walk(pkg)) {
            return files.filter(p -> p.toString().endsWith(".class")).sorted().toList();
        }
    }

    /** A jar like the plugin's shadow jar, as far as the adapter is concerned: its compiled classes. */
    private static List<String> writeJar(Path jar, String adapterPackage) throws Exception {
        Path base = adapterClassesDir();
        List<String> names = new ArrayList<>();
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar))) {
            for (Path file : adapterClassFiles()) {
                String name = base.relativize(file).toString().replace('\\', '/');
                assertThat(name).startsWith(adapterPackage);
                out.putNextEntry(new JarEntry(name));
                out.write(Files.readAllBytes(file));
                out.closeEntry();
                names.add(name);
            }
        }
        return names;
    }

    /** Delegates to the test's loader but refuses the adapter's package, so that only the jar can define it. */
    private static final class HidingLoader extends ClassLoader {
        private final String hidden;

        HidingLoader(ClassLoader parent, String hidden) {
            super(parent);
            this.hidden = hidden;
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (name.startsWith(hidden)) {
                throw new ClassNotFoundException(name);
            }
            return super.loadClass(name, resolve);
        }
    }
}
