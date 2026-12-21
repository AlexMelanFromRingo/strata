package org.alex_melan.strata.paper.v26_3;

import static org.alex_melan.strata.paper.v26_3.TestWorld.regionCache;
import static org.alex_melan.strata.paper.v26_3.TestWorld.sampleChunkTag;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ca.spottedleaf.moonrise.patches.chunk_system.io.MoonriseRegionFileIO.RegionDataController.ReadData;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.URISyntaxException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.TreeMap;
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
 * adapter completely: the adapter's classes (read from wherever the test loaded them, a directory or a jar) are put in a
 * jar loaded by its own loader, preloaded, the loader is closed (and its parent refuses adapter classes), and then
 * everything Paper does with a region storage still works.
 */
class AdapterClassPreloadTest {

    @TempDir
    Path tmp;

    @BeforeAll
    static void bootstrap() {
        TestWorld.bootstrap();
    }

    @Test
    void adapterIsTheOneThePluginLoadsFor26_3() {
        PaperVersionGate.Decision decision = PaperVersionGate.decide("26.3", OptionalInt.of(277),
                Compatibility.FINGERPRINT, false, Optional::empty, Map.of());
        assertThat(decision.allowed()).isTrue();
        assertThat(decision.adapterClass()).isEqualTo(Adapter.class.getName());
    }

    @Test
    void adapterUsesNoLambdas() throws Exception {
        // A lambda's class is spun at its first use; keep adapter code to classes that exist in the jar.
        Map<String, byte[]> classes = adapterClassFiles();
        assertThat(classes).isNotEmpty();
        classes.forEach((name, bytes) -> assertThat(new String(bytes, StandardCharsets.ISO_8859_1)).as(name)
                .doesNotContain("java/lang/invoke/LambdaMetafactory"));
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
        assertThat(preloaded).as("every class of the adapter loads on Paper 26.3").isEqualTo(classes.size());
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
        assertThat(regionCache(storage).getClass().getClassLoader()).isSameAs(loader);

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

        RegionFile region = storage.moonrise$getRegionFileIfExists(3, -7);
        assertThat(region.getClass().getClassLoader()).isSameAs(adapterLoader);
        assertThat(region.moonrise$tryRecalcHeader(0)).isFalse();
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
        // The output wrapper's failure path: an overflowing chunk buffer (simulated) fails the save with an IOException
        OutputStream overflowing = version.wrap(new ByteArrayOutputStream() {
            @Override
            public void write(byte[] b, int off, int len) {
                throw new RegionFileStorage.RegionFileSizeException("Region file too large");
            }
        });
        overflowing.write(TestWorld.nbtBytes(tag));
        assertThatThrownBy(overflowing::close).isInstanceOf(IOException.class);

        // Error paths: a buffer Strata did not encode, then a region file used after it was closed
        ByteBuffer foreign = ByteBuffer.allocate(8).putInt(4).put((byte) 2).flip();
        Method write = region.getClass().getDeclaredMethod("write", ChunkPos.class, ByteBuffer.class);
        write.setAccessible(true);
        assertThatThrownBy(() -> invoke(write, region, new ChunkPos(3, -7), foreign)).isInstanceOf(IOException.class);
        synchronized (storage) {
            regionCache(storage).remove(ChunkPos.pack(0, -1));
        }
        region.close();
        // After close, reads go through a temporary reference to the bridge; writes are refused
        assertThat(region.getChunkDataInputStream(new ChunkPos(3, -7))).isNull(); // deleted above
        assertThat(region.hasChunk(new ChunkPos(3, -7))).isFalse();
        assertThat(region.doesChunkExist(new ChunkPos(3, -7))).isFalse();
        assertThatThrownBy(region::flush).isInstanceOf(IOException.class).hasMessageContaining("region closed");
        assertThatThrownBy(() -> region.clear(new ChunkPos(3, -7))).isInstanceOf(IOException.class)
                .hasMessageContaining("region closed");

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

    /**
     * The adapter's compiled classes (entry name to bytes), read from where this test loaded {@link Adapter} from:
     * Gradle's classes directory, or a jar if the build puts one on the test classpath instead.
     */
    private static Map<String, byte[]> adapterClassFiles() throws IOException, URISyntaxException {
        Path location = Path.of(Adapter.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        String pkg = Adapter.class.getPackageName().replace('.', '/') + "/";
        if (Files.isDirectory(location)) {
            return classFiles(location, pkg);
        }
        try (FileSystem jar = FileSystems.newFileSystem(location)) {
            return classFiles(jar.getPath("/"), pkg);
        }
    }

    private static Map<String, byte[]> classFiles(Path base, String pkg) throws IOException {
        Map<String, byte[]> classes = new TreeMap<>();
        try (Stream<Path> files = Files.walk(base.resolve(pkg))) {
            for (Path file : files.filter(p -> p.toString().endsWith(".class")).toList()) {
                String name = base.relativize(file).toString().replace('\\', '/');
                classes.put(name, Files.readAllBytes(file));
            }
        }
        return classes;
    }

    /** A jar like the plugin's shadow jar, as far as the adapter is concerned: its compiled classes. */
    private static List<String> writeJar(Path jar, String adapterPackage) throws Exception {
        Map<String, byte[]> classes = adapterClassFiles();
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar))) {
            for (Map.Entry<String, byte[]> entry : classes.entrySet()) {
                assertThat(entry.getKey()).startsWith(adapterPackage);
                out.putNextEntry(new JarEntry(entry.getKey()));
                out.write(entry.getValue());
                out.closeEntry();
            }
        }
        return List.copyOf(classes.keySet());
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
