package org.alex_melan.strata.plugin;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Enumeration;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.jar.Attributes;
import java.util.jar.JarFile;
import java.util.jar.Manifest;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * The fingerprint of a Paper server jar's region I/O (spec 6.2, item 2): two builds of the same Minecraft version with
 * the same fingerprint read and write regions through the same code, so an adapter tested on one works on the other.
 *
 * <h2>Algorithm (version 1)</h2>
 *
 * <p>Over every {@code .class} entry of the jar outside {@code META-INF/}, with class names in internal form
 * ({@code net/minecraft/world/level/chunk/storage/RegionFile}):
 *
 * <ol>
 *   <li><b>Core lines</b> {@code <className> <sha256 of the class file, hex>}, sorted, for the region I/O core: the
 *       classes {@link #CORE_CLASSES} and their nested classes ({@code Name$...}), and the {@code ChunkSystem*}
 *       interfaces (and their nested classes) directly in the Moonrise packages {@link #CORE_INTERFACE_PACKAGES};
 *   <li><b>Referrers</b>: the sorted names of all classes whose constant pool refers to {@code RegionFile} or
 *       {@code RegionFileStorage}: a {@code CONSTANT_Utf8} that is exactly that internal name, or that contains
 *       {@code L<name>;} or {@code L<name><} (a descriptor or signature). A new way of reading regions that bypasses
 *       Strata shows up here.
 * </ol>
 *
 * <p>The fingerprint is the lowercase hex SHA-256 of the UTF-8 text {@code "strata-paper-fingerprint-v1\n[core]\n"},
 * one core line per line, {@code "[referrers]\n"}, one referrer per line. A change inside an already known referrer
 * (for example {@code ServerLevel}) is not seen: an accepted risk (spec 6.2).
 *
 * <p>Fingerprints of the tested builds are in the resource {@value #RESOURCE}; {@link #main} computes them.
 */
public final class PaperFingerprint {

    /** The fingerprints of the tested builds: {@code <minecraft version>=<hex>}. */
    static final String RESOURCE = "/org/alex_melan/strata/paper-fingerprints.properties";

    static final String REGION_FILE = "net/minecraft/world/level/chunk/storage/RegionFile";
    static final String REGION_FILE_STORAGE = "net/minecraft/world/level/chunk/storage/RegionFileStorage";

    /** Region I/O classes hashed byte for byte, each with its nested classes. */
    static final List<String> CORE_CLASSES = List.of(
            REGION_FILE,
            REGION_FILE_STORAGE,
            "net/minecraft/world/level/chunk/storage/RegionFileVersion",
            "net/minecraft/world/level/chunk/storage/SimpleRegionStorage",
            "net/minecraft/world/level/chunk/storage/SectionStorage",
            "net/minecraft/world/level/chunk/storage/IOWorker",
            "ca/spottedleaf/moonrise/patches/chunk_system/io/MoonriseRegionFileIO",
            "ca/spottedleaf/moonrise/patches/chunk_system/io/datacontroller/ChunkDataController",
            "ca/spottedleaf/moonrise/patches/chunk_system/io/datacontroller/EntityDataController",
            "ca/spottedleaf/moonrise/patches/chunk_system/io/datacontroller/PoiDataController");

    /** Packages whose {@code ChunkSystem*} interfaces (Moonrise's region I/O contracts) are hashed too. */
    static final List<String> CORE_INTERFACE_PACKAGES = List.of(
            "ca/spottedleaf/moonrise/patches/chunk_system/io/",
            "ca/spottedleaf/moonrise/patches/chunk_system/storage/",
            "ca/spottedleaf/moonrise/patches/chunk_system/level/storage/");

    private static final String HEADER = "strata-paper-fingerprint-v1\n";
    private static final List<String> REFERRED = List.of(REGION_FILE, REGION_FILE_STORAGE);
    private static final String CLASS_SUFFIX = ".class";

    private PaperFingerprint() {}

    /**
     * Computes the fingerprint of a Paper server jar (the patched jar Paper runs, e.g.
     * {@code versions/26.3/paper-26.3.jar}, not the Paperclip launcher).
     *
     * @throws IOException if the jar cannot be read, a class file is malformed, or the jar has no region I/O classes
     */
    public static String compute(Path serverJar) throws IOException {
        TreeMap<String, String> core = new TreeMap<>();
        TreeSet<String> referrers = new TreeSet<>();
        try (ZipFile zip = new ZipFile(serverJar.toFile())) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                String name = entry.getName();
                if (entry.isDirectory() || !name.endsWith(CLASS_SUFFIX) || name.startsWith("META-INF/")) {
                    continue;
                }
                String className = name.substring(0, name.length() - CLASS_SUFFIX.length());
                byte[] bytes;
                try (InputStream in = zip.getInputStream(entry)) {
                    bytes = in.readAllBytes();
                }
                if (isCore(className)) {
                    core.put(className, HexFormat.of().formatHex(sha256(bytes)));
                }
                boolean refers;
                try {
                    refers = refersToRegionFiles(bytes);
                } catch (IOException | RuntimeException e) {
                    throw new IOException("malformed class file " + className + " in " + serverJar + ": "
                            + e.getMessage(), e);
                }
                if (refers) {
                    referrers.add(className);
                }
            }
        }
        for (String required : REFERRED) {
            if (!core.containsKey(required)) {
                throw new IOException(serverJar + " is not a Paper server jar: it has no " + required + CLASS_SUFFIX);
            }
        }
        StringBuilder text = new StringBuilder(HEADER).append("[core]\n");
        core.forEach((name, hash) -> text.append(name).append(' ').append(hash).append('\n'));
        text.append("[referrers]\n");
        referrers.forEach(name -> text.append(name).append('\n'));
        return HexFormat.of().formatHex(sha256(text.toString().getBytes(StandardCharsets.UTF_8)));
    }

    /**
     * The jar the server's classes come from: the one that holds {@code RegionFile.class} for {@code serverLoader}
     * (with Paperclip, {@code versions/<version>/paper-<version>.jar}).
     *
     * @return empty if the class is not found, or not loaded from a jar file (a development setup)
     */
    public static Optional<Path> locateServerJar(ClassLoader serverLoader) {
        URL url = serverLoader.getResource(REGION_FILE + CLASS_SUFFIX);
        if (url == null || !"jar".equals(url.getProtocol())) {
            return Optional.empty();
        }
        String spec = url.getPath(); // file:/.../paper.jar!/net/minecraft/...
        int separator = spec.indexOf("!/");
        if (separator < 0) {
            return Optional.empty();
        }
        try {
            URI jar = new URI(spec.substring(0, separator));
            return "file".equals(jar.getScheme()) ? Optional.of(Path.of(jar)) : Optional.empty();
        } catch (URISyntaxException | IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    /**
     * The fingerprints of the tested builds, from {@value #RESOURCE}: Minecraft version to lowercase hex.
     *
     * @throws UncheckedIOException if the resource cannot be read
     */
    public static Map<String, String> loadTested() {
        Properties properties = new Properties();
        try (InputStream in = PaperFingerprint.class.getResourceAsStream(RESOURCE)) {
            if (in == null) {
                return Map.of();
            }
            properties.load(in);
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read " + RESOURCE, e);
        }
        Map<String, String> tested = new TreeMap<>();
        for (String version : properties.stringPropertyNames()) {
            tested.put(version, properties.getProperty(version).trim().toLowerCase(Locale.ROOT));
        }
        return Map.copyOf(tested);
    }

    /**
     * Developer tool: prints {@code <fingerprint>  <minecraft version> build <n>  <jar>} for each server jar given, to
     * fill {@value #RESOURCE}. Run it on the patched server jar ({@code versions/<v>/paper-<v>.jar}).
     */
    public static void main(String[] args) throws IOException {
        if (args.length == 0) {
            System.err.println("usage: PaperFingerprint <paper server jar>...");
            System.exit(2);
        }
        for (String arg : args) {
            Path jar = Path.of(arg);
            System.out.println(compute(jar) + "  " + describe(jar) + "  " + jar);
        }
    }

    /** "26.3 build 277" from the jar's version.json and manifest, as far as they say. */
    private static String describe(Path jar) {
        String version = "?";
        String build = "?";
        try (JarFile file = new JarFile(jar.toFile())) {
            ZipEntry json = file.getEntry("version.json");
            if (json != null) {
                try (InputStream in = file.getInputStream(json)) {
                    Matcher m = Pattern.compile("\"id\"\\s*:\\s*\"([^\"]+)\"")
                            .matcher(new String(in.readAllBytes(), StandardCharsets.UTF_8));
                    if (m.find()) {
                        version = m.group(1);
                    }
                }
            }
            Manifest manifest = file.getManifest();
            if (manifest != null) {
                String number = manifest.getMainAttributes().getValue(new Attributes.Name("Build-Number"));
                if (number != null) {
                    build = number;
                }
            }
        } catch (IOException e) {
            // Only a description; the fingerprint itself was computed.
        }
        return version + " build " + build;
    }

    // --- class files -----------------------------------------------------------------------------------------------

    static boolean isCore(String className) {
        for (String core : CORE_CLASSES) {
            if (className.equals(core) || className.startsWith(core + "$")) {
                return true;
            }
        }
        for (String pkg : CORE_INTERFACE_PACKAGES) {
            if (className.startsWith(pkg)
                    && className.indexOf('/', pkg.length()) < 0
                    && className.startsWith("ChunkSystem", pkg.length())) {
                return true;
            }
        }
        return false;
    }

    /** Whether the constant pool refers to RegionFile or RegionFileStorage (see the class description). */
    static boolean refersToRegionFiles(byte[] cls) throws IOException {
        Reader in = new Reader(cls);
        if (in.u4() != 0xCAFEBABE) {
            throw new IOException("not a class file (bad magic)");
        }
        in.skip(4); // minor and major version
        int count = in.u2();
        for (int i = 1; i < count; i++) {
            int tag = in.u1();
            switch (tag) {
                case 1 -> { // Utf8
                    int length = in.u2();
                    if (utf8Refers(cls, in.position, length)) {
                        return true;
                    }
                    in.skip(length);
                }
                case 7, 8, 16, 19, 20 -> in.skip(2); // Class, String, MethodType, Module, Package
                case 15 -> in.skip(3); // MethodHandle
                case 3, 4, 9, 10, 11, 12, 17, 18 -> in.skip(4); // Integer, Float, refs, NameAndType, (Invoke)Dynamic
                case 5, 6 -> { // Long, Double take two slots
                    in.skip(8);
                    i++;
                }
                default -> throw new IOException("unknown constant pool tag " + tag + " at entry " + i);
            }
        }
        return false;
    }

    private static boolean utf8Refers(byte[] cls, int offset, int length) throws IOException {
        if (offset + length > cls.length) {
            throw new IOException("constant pool entry runs past the end of the class file");
        }
        // The names are ASCII, which modified UTF-8 encodes as itself; other characters cannot be part of a match.
        String value = new String(cls, offset, length, StandardCharsets.ISO_8859_1);
        if (!value.contains(REGION_FILE)) {
            return false; // fast path: both names start with this
        }
        for (String name : REFERRED) {
            if (value.equals(name) || value.contains("L" + name + ";") || value.contains("L" + name + "<")) {
                return true;
            }
        }
        return false;
    }

    private static byte[] sha256(byte[] bytes) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(bytes);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("every Java platform has SHA-256", e);
        }
    }

    /** Big-endian reads with bounds checks that report truncation as an IOException. */
    private static final class Reader {
        private final byte[] bytes;
        private int position;

        Reader(byte[] bytes) {
            this.bytes = bytes;
        }

        int u1() throws IOException {
            require(1);
            return bytes[position++] & 0xFF;
        }

        int u2() throws IOException {
            require(2);
            int v = (bytes[position] & 0xFF) << 8 | bytes[position + 1] & 0xFF;
            position += 2;
            return v;
        }

        int u4() throws IOException {
            return u2() << 16 | u2();
        }

        void skip(int n) throws IOException {
            require(n);
            position += n;
        }

        private void require(int n) throws IOException {
            if (bytes.length - position < n) {
                throw new IOException("truncated class file");
            }
        }
    }
}
