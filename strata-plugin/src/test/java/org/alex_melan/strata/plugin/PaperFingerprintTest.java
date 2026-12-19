package org.alex_melan.strata.plugin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.classfile.ClassFile;
import java.lang.constant.ClassDesc;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

class PaperFingerprintTest {

    private static final String STORAGE = "net/minecraft/world/level/chunk/storage/";
    private static final String REGION_FILE = STORAGE + "RegionFile";
    private static final String REGION_FILE_STORAGE = STORAGE + "RegionFileStorage";

    @TempDir
    Path tmp;

    private static byte[] emptyClass(String internalName) {
        return ClassFile.of().build(ClassDesc.ofInternalName(internalName), cb -> cb.withFlags(ClassFile.ACC_PUBLIC));
    }

    /** A class with one field of the given type: its constant pool holds that type's descriptor. */
    private static byte[] classWithField(String internalName, String fieldType) {
        return ClassFile.of().build(ClassDesc.ofInternalName(internalName),
                cb -> cb.withFlags(ClassFile.ACC_PUBLIC)
                        .withField("f", fieldType.startsWith("[") ? ClassDesc.ofDescriptor(fieldType)
                                : ClassDesc.ofInternalName(fieldType), ClassFile.ACC_PUBLIC));
    }

    private Map<String, byte[]> baseJar() {
        Map<String, byte[]> classes = new LinkedHashMap<>();
        classes.put(REGION_FILE, classWithField(REGION_FILE, REGION_FILE_STORAGE));
        classes.put(REGION_FILE + "$ChunkBuffer", emptyClass(REGION_FILE + "$ChunkBuffer"));
        classes.put(REGION_FILE_STORAGE, classWithField(REGION_FILE_STORAGE, REGION_FILE));
        classes.put(STORAGE + "RegionFileVersion", emptyClass(STORAGE + "RegionFileVersion"));
        classes.put("ca/spottedleaf/moonrise/patches/chunk_system/io/MoonriseRegionFileIO",
                emptyClass("ca/spottedleaf/moonrise/patches/chunk_system/io/MoonriseRegionFileIO"));
        classes.put("ca/spottedleaf/moonrise/patches/chunk_system/storage/ChunkSystemRegionFile",
                emptyClass("ca/spottedleaf/moonrise/patches/chunk_system/storage/ChunkSystemRegionFile"));
        classes.put("net/minecraft/server/level/ServerLevel",
                classWithField("net/minecraft/server/level/ServerLevel", REGION_FILE_STORAGE));
        classes.put("net/minecraft/world/level/block/Block", emptyClass("net/minecraft/world/level/block/Block"));
        return classes;
    }

    private Path jar(String name, Map<String, byte[]> classes) throws IOException {
        Path jar = tmp.resolve(name);
        try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(jar))) {
            out.putNextEntry(new ZipEntry("META-INF/MANIFEST.MF"));
            out.write("Manifest-Version: 1.0\n".getBytes(StandardCharsets.US_ASCII));
            out.closeEntry();
            for (Map.Entry<String, byte[]> e : classes.entrySet()) {
                out.putNextEntry(new ZipEntry(e.getKey() + ".class"));
                out.write(e.getValue());
                out.closeEntry();
            }
        }
        return jar;
    }

    @Test
    void sameClassesGiveTheSameFingerprintInAnyOrder() throws IOException {
        Map<String, byte[]> classes = baseJar();
        Map<String, byte[]> reversed = new LinkedHashMap<>();
        List<String> keys = new ArrayList<>(classes.keySet());
        Collections.reverse(keys);
        keys.forEach(k -> reversed.put(k, classes.get(k)));

        String a = PaperFingerprint.compute(jar("a.jar", classes));
        String b = PaperFingerprint.compute(jar("b.jar", reversed));

        assertThat(a).matches("[0-9a-f]{64}").isEqualTo(b);
    }

    @Test
    void aChangedIoClassChangesTheFingerprint() throws IOException {
        Map<String, byte[]> changed = baseJar();
        byte[] bytes = changed.get(REGION_FILE).clone();
        bytes[bytes.length - 1] ^= 1;
        changed.put(REGION_FILE, bytes);

        assertThat(PaperFingerprint.compute(jar("changed.jar", changed)))
                .isNotEqualTo(PaperFingerprint.compute(jar("base.jar", baseJar())));
    }

    @Test
    void aChangedNestedOrInterfaceClassChangesTheFingerprint() throws IOException {
        String base = PaperFingerprint.compute(jar("base.jar", baseJar()));
        Map<String, byte[]> nested = baseJar();
        nested.put(REGION_FILE + "$ChunkBuffer", classWithField(REGION_FILE + "$ChunkBuffer", "java/lang/String"));
        Map<String, byte[]> iface = baseJar();
        String chunkSystem = "ca/spottedleaf/moonrise/patches/chunk_system/storage/ChunkSystemRegionFile";
        iface.put(chunkSystem, classWithField(chunkSystem, "java/lang/String"));

        assertThat(PaperFingerprint.compute(jar("nested.jar", nested))).isNotEqualTo(base);
        assertThat(PaperFingerprint.compute(jar("iface.jar", iface))).isNotEqualTo(base);
    }

    @Test
    void aNewClassReferringToRegionFilesChangesTheFingerprint() throws IOException {
        String base = PaperFingerprint.compute(jar("base.jar", baseJar()));
        Map<String, byte[]> withReader = baseJar();
        withReader.put("io/papermc/paper/NewRegionReader", classWithField("io/papermc/paper/NewRegionReader", REGION_FILE));
        Map<String, byte[]> withStorageArray = baseJar();
        withStorageArray.put("io/papermc/paper/Other",
                classWithField("io/papermc/paper/Other", "[L" + REGION_FILE_STORAGE + ";"));

        assertThat(PaperFingerprint.compute(jar("reader.jar", withReader))).isNotEqualTo(base);
        assertThat(PaperFingerprint.compute(jar("array.jar", withStorageArray))).isNotEqualTo(base);
    }

    @Test
    void unrelatedChangesKeepTheFingerprint() throws IOException {
        String base = PaperFingerprint.compute(jar("base.jar", baseJar()));
        Map<String, byte[]> changed = baseJar();
        changed.put("net/minecraft/world/level/block/Block",
                classWithField("net/minecraft/world/level/block/Block", "java/lang/String"));
        changed.put("net/minecraft/world/level/block/NewBlock", emptyClass("net/minecraft/world/level/block/NewBlock"));
        // A known referrer that changes inside is an accepted blind spot of the fingerprint (spec 6.2).
        changed.put("net/minecraft/server/level/ServerLevel", classWithField("net/minecraft/server/level/ServerLevel",
                REGION_FILE));

        assertThat(PaperFingerprint.compute(jar("unrelated.jar", changed))).isEqualTo(base);
    }

    @Test
    void aJarWithoutRegionFilesIsNotAPaperServer() throws IOException {
        Path jar = jar("other.jar", Map.of("a/B", emptyClass("a/B")));

        assertThatThrownBy(() -> PaperFingerprint.compute(jar))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("RegionFile");
    }

    @Test
    void aMalformedClassIsAnError() throws IOException {
        Map<String, byte[]> classes = baseJar();
        classes.put("x/Broken", new byte[] {(byte) 0xCA, (byte) 0xFE, (byte) 0xBA, (byte) 0xBE, 0, 0, 0, 69, 0, 5, 99});

        assertThatThrownBy(() -> PaperFingerprint.compute(jar("broken.jar", classes)))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("x/Broken");
    }

    @Test
    void locatesTheJarThatHoldsRegionFile() throws IOException {
        Path dir = Files.createDirectories(tmp.resolve("with space"));
        Path jar = jar("server.jar", baseJar());
        Path moved = Files.move(jar, dir.resolve("paper server.jar"));
        try (URLClassLoader loader = new URLClassLoader(new URL[] {moved.toUri().toURL()}, null)) {
            assertThat(PaperFingerprint.locateServerJar(loader)).contains(moved);
        }
    }

    @Test
    void classesFromADirectoryHaveNoJar() throws IOException {
        Path classes = tmp.resolve("classes");
        Files.createDirectories(classes.resolve(STORAGE));
        Files.write(classes.resolve(REGION_FILE + ".class"), emptyClass(REGION_FILE));
        try (URLClassLoader dirLoader = new URLClassLoader(new URL[] {classes.toUri().toURL()}, null);
                URLClassLoader empty = new URLClassLoader(new URL[0], null)) {
            assertThat(PaperFingerprint.locateServerJar(dirLoader)).isEmpty();
            assertThat(PaperFingerprint.locateServerJar(empty)).isEmpty();
        }
    }

    @Test
    void testedFingerprintsAreBundled() {
        Map<String, String> tested = PaperFingerprint.loadTested();

        assertThat(tested).containsOnlyKeys("26.1.2", "26.3");
        assertThat(tested.values()).allSatisfy(v -> assertThat(v).matches("[0-9a-f]{64}"));
        assertThat(tested.get("26.1.2")).isNotEqualTo(tested.get("26.3"));
    }

    // --- Opt-in: real Paper server jars ---------------------------------------------------------------------------

    private static List<Path> paperJars() {
        List<Path> jars = new ArrayList<>();
        for (String part : System.getProperty("strata.it.paperJars").split(Pattern.quote(File.pathSeparator))) {
            if (!part.isBlank()) {
                jars.add(Path.of(part.trim()));
            }
        }
        return jars;
    }

    /** The Minecraft version of a Paper server jar, from its version.json. */
    private static String minecraftVersion(Path jar) throws IOException {
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            ZipEntry entry = zip.getEntry("version.json");
            assertThat(entry).as("version.json in " + jar).isNotNull();
            try (InputStream in = zip.getInputStream(entry)) {
                Matcher m = Pattern.compile("\"id\"\\s*:\\s*\"([^\"]+)\"")
                        .matcher(new String(in.readAllBytes(), StandardCharsets.UTF_8));
                assertThat(m.find()).isTrue();
                return m.group(1);
            }
        }
    }

    /** A copy of a jar with the given class files replaced or added (zipfs copies the other entries as they are). */
    private Path copyWith(Path jar, String name, Map<String, byte[]> replace) throws IOException {
        Path copy = Files.copy(jar, tmp.resolve(name));
        try (FileSystem zip = FileSystems.newFileSystem(copy)) {
            for (Map.Entry<String, byte[]> e : replace.entrySet()) {
                Path entry = zip.getPath(e.getKey() + ".class");
                Files.createDirectories(entry.getParent());
                Files.write(entry, e.getValue());
            }
        }
        return copy;
    }

    private static byte[] classBytes(Path jar, String internalName) throws IOException {
        try (ZipFile zip = new ZipFile(jar.toFile());
                InputStream in = zip.getInputStream(zip.getEntry(internalName + ".class"))) {
            return in.readAllBytes();
        }
    }

    @Test
    @EnabledIfSystemProperty(named = "strata.it.paperJars", matches = ".*\\S.*")
    void realPaperJarsMatchTheBundledFingerprints() throws IOException {
        Map<String, String> tested = PaperFingerprint.loadTested();
        for (Path jar : paperJars()) {
            String version = minecraftVersion(jar);
            assertThat(PaperFingerprint.compute(jar)).as(jar.toString()).isEqualTo(tested.get(version));
        }
    }

    @Test
    @EnabledIfSystemProperty(named = "strata.it.paperJars", matches = ".*\\S.*")
    void realPaperJarFingerprintSeesChanges() throws IOException {
        Path jar = paperJars().get(0);
        String original = PaperFingerprint.compute(jar);

        byte[] regionFile = classBytes(jar, REGION_FILE).clone();
        regionFile[regionFile.length - 1] ^= 1; // the class attributes: the constant pool stays intact
        Path oneByte = copyWith(jar, "one-byte.jar", Map.of(REGION_FILE, regionFile));
        Path referrer = copyWith(jar, "referrer.jar",
                Map.of("org/example/Sneaky", classWithField("org/example/Sneaky", REGION_FILE)));

        assertThat(PaperFingerprint.compute(oneByte)).isNotEqualTo(original);
        assertThat(PaperFingerprint.compute(referrer)).isNotEqualTo(original);
    }

    @Test
    void mainPrintsTheFingerprint() throws IOException {
        Path jar = jar("server.jar", baseJar());
        java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
        java.io.PrintStream old = System.out;
        try (java.io.PrintStream capture = new java.io.PrintStream(bytes, true, StandardCharsets.UTF_8)) {
            System.setOut(capture);
            PaperFingerprint.main(new String[] {jar.toString()});
        } finally {
            System.setOut(old);
        }
        assertThat(bytes.toString(StandardCharsets.UTF_8)).contains(PaperFingerprint.compute(jar));
    }
}
