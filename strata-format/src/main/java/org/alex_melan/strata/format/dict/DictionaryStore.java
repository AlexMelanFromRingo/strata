package org.alex_melan.strata.format.dict;

import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardOpenOption.CREATE_NEW;
import static java.nio.file.StandardOpenOption.WRITE;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.StringWriter;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.alex_melan.strata.format.FolderSync;
import org.alex_melan.strata.format.StorageType;
import org.alex_melan.strata.format.StrataFormatException;
import org.alex_melan.strata.format.codec.DictionaryResolver;
import org.alex_melan.strata.format.codec.ZstdDictionary;
import org.jspecify.annotations.Nullable;

/**
 * The zstd dictionaries of one world. A world is self-contained: every dictionary its data refers to lives in
 * {@code <world>/strata/dicts/}, named {@code <storage folder>-<8 hex digits of the id>.zdict} (for example
 * {@code region-1a2b3c4d.zdict}), and is never changed or replaced once written, because stored chunks may name it.
 * Dictionaries bundled in the jar are only templates: {@link #defaultFor} copies the one it hands out into the world
 * the first time.
 *
 * <p>Next to every dictionary lies its SHA-256, in {@code <dictionary file>.sha256} (the format of {@code sha256sum}),
 * written before the dictionary itself (ruling R32). A dictionary may be damaged and still load: chunks read with it
 * would fail their checksums, and chunks written with it could never be read once the damage is repaired. So a world
 * copy whose content is not the recorded one is damaged. If there is no readable hash, a bundled dictionary with the
 * same id decides (ids are derived from the content, so one id with two contents means damage); without a bundled one
 * the world copy is taken as it is.
 *
 * <p>Which dictionary is the default for a storage type is decided by
 * {@code <world>/strata/dicts/default.properties} ({@code region=1a2b3c4d}, {@code entities=...}, {@code poi=...}) and
 * otherwise by the bundled {@code index.properties} of the same format.
 *
 * <p>Nothing here ever turns a damaged or unreadable dictionary into "no dictionary": {@link #resolve} answers empty
 * only when no file for the id exists, and reports a file it cannot load as an {@link UncheckedIOException}. The one
 * exception (controller ruling R25): a damaged world copy of a dictionary that is also bundled, under the same id and
 * with the recorded hash, is replaced by the bundled copy when resolving. A store made by
 * {@link #forWorldRestoringBundled} (the plugin's) also copies such a bundled dictionary back into the world, keeping
 * the damaged file aside, and does the same for a bundled dictionary that the world lacks, so that the world is
 * self-contained again; it also records a hash that is missing. The stores of the CLI only read when they resolve.
 *
 * <p>Instances are thread-safe and may be shared. Loaded dictionaries are cached by id for the lifetime of the
 * instance. Writes are serialized across all instances in the JVM; between processes the files are still only ever
 * created atomically, never modified, and a clash is detected and refused as long as it is seen before the rename
 * (the name encodes the id, so a clash means two different dictionaries with one 32-bit id).
 */
public final class DictionaryStore implements DictionaryResolver {

    private static final String RESOURCE_DIR = "org/alex_melan/strata/dicts/";
    private static final String INDEX_FILE = "index.properties";
    private static final String DEFAULTS_FILE = "default.properties";
    private static final String DICT_SUFFIX = ".zdict";
    private static final String TMP_SUFFIX = ".tmp";
    private static final String HASH_SUFFIX = ".sha256";
    private static final Pattern HEX_ID = Pattern.compile("[0-9a-fA-F]{1,8}");
    private static final Pattern HASH_LINE = Pattern.compile("([0-9a-f]{64})( [ *].*)?");

    /** Serializes every write of every store in this JVM (including the read-modify-write of default.properties). */
    private static final Object WRITE_LOCK = new Object();

    private static final String DAMAGED_SUFFIX = ".damaged";

    private final Path dictDir;
    private final ClassLoader resources;
    /** Told whenever a bundled dictionary has to stand in for the world's, and what was written because of it. */
    private final @Nullable Consumer<String> notices;
    /** Whether bundled dictionaries that resolve for the world are copied (back) into it. */
    private final boolean restoring;
    private final ConcurrentHashMap<Integer, ZstdDictionary> cache = new ConcurrentHashMap<>();
    /** Names and hashes of the dictionary files that this instance has seen in the world with exactly that content. */
    private final Set<String> confirmedInWorld = ConcurrentHashMap.newKeySet();

    private DictionaryStore(Path worldRoot, ClassLoader resources, @Nullable Consumer<String> notices,
            boolean restoring) {
        this.dictDir = worldRoot.resolve("strata").resolve("dicts");
        this.resources = resources;
        this.notices = notices;
        this.restoring = restoring;
    }

    /** The store for the world whose {@code level.dat} is in {@code worldRoot}. Touches no files until used. */
    public static DictionaryStore forWorld(Path worldRoot) {
        return forWorld(worldRoot, DictionaryStore.class.getClassLoader());
    }

    /** For tests: bundled dictionaries and their index are read from {@code resources} instead. */
    static DictionaryStore forWorld(Path worldRoot, ClassLoader resources) {
        return new DictionaryStore(worldRoot, resources, null, false);
    }

    /**
     * Like {@link #forWorld(Path)}, for a tool that checks the world: {@code notices} receives a message when
     * {@link #resolve} has to use a bundled dictionary because the world's copy is missing or damaged. Nothing is
     * written.
     */
    public static DictionaryStore forWorldReporting(Path worldRoot, Consumer<String> notices) {
        return forWorldReporting(worldRoot, DictionaryStore.class.getClassLoader(), notices);
    }

    /** For tests: bundled dictionaries and their index are read from {@code resources} instead. */
    static DictionaryStore forWorldReporting(Path worldRoot, ClassLoader resources, Consumer<String> notices) {
        return new DictionaryStore(worldRoot, resources, Objects.requireNonNull(notices, "notices"), false);
    }

    /**
     * Like {@link #forWorld(Path)}, for a server that writes the world: when {@link #resolve} has to use a bundled
     * dictionary because the world's copy is missing or damaged, the bundled copy is written into the world's
     * dictionary folder (a damaged file is first renamed to {@code <name>.damaged}), and {@code notices} receives a
     * message to log as a warning. A failure to write is reported there too and never fails the resolve.
     */
    public static DictionaryStore forWorldRestoringBundled(Path worldRoot, Consumer<String> notices) {
        return forWorldRestoringBundled(worldRoot, DictionaryStore.class.getClassLoader(), notices);
    }

    /** For tests: bundled dictionaries and their index are read from {@code resources} instead. */
    static DictionaryStore forWorldRestoringBundled(Path worldRoot, ClassLoader resources, Consumer<String> notices) {
        return new DictionaryStore(worldRoot, resources, Objects.requireNonNull(notices, "notices"), true);
    }

    /**
     * The dictionary with this id, from the world's dictionary folder first, then from the bundled ones. A dictionary
     * the world has never seen is not copied into the world by this method (see {@link #defaultFor}).
     *
     * @return the dictionary, or empty if there is no file for the id anywhere
     * @throws UncheckedIOException if a file for the id exists but cannot be read, is not a usable zstd dictionary,
     *     has not the recorded content, or holds a dictionary with another id than its name says (and no bundled copy
     *     can stand in); the cause is the {@link IOException} (a {@link StrataFormatException} for damage). It is never
     *     reported as empty.
     */
    @Override
    public Optional<ZstdDictionary> resolve(int dictId) {
        try {
            return Optional.ofNullable(lookup(dictId, false));
        } catch (IOException e) {
            throw new UncheckedIOException(
                    "Cannot load zstd dictionary 0x" + hex(dictId) + ": " + e.getMessage(), e);
        }
    }

    /**
     * The default dictionary for a storage type: the world's {@code default.properties} decides, else the bundled
     * index. If that dictionary is not yet in the world's dictionary folder it is copied there (atomically, so a crash
     * leaves no half-written dictionary), which makes the world independent of the jar.
     *
     * <p>Reads the two properties files on every call; callers should keep the result.
     *
     * @return the default dictionary, or empty if neither the world nor the bundled index names one for {@code t}
     * @throws StrataFormatException if a properties file is malformed, the named dictionary is missing or damaged, or
     *     the world already holds a file of the same name with different bytes
     * @throws IOException if a file cannot be read or written
     */
    public Optional<ZstdDictionary> defaultFor(StorageType t) throws IOException {
        String what = "world " + DEFAULTS_FILE + " (" + worldDefaultsFile() + ")";
        Integer worldChoice = parseDefaults(readProperties(worldDefaultsFile(), what), what).get(t);
        Integer id = worldChoice != null ? worldChoice : readBundledDefaults().get(t);
        if (id == null) {
            return Optional.empty();
        }
        ZstdDictionary dict = lookup(id, true);
        if (dict == null) {
            throw new StrataFormatException("Default zstd dictionary 0x" + hex(id) + " for " + t.dirName()
                    + " is neither in " + dictDir + " nor bundled");
        }
        ensureInWorld(t, dict);
        return Optional.of(dict);
    }

    /**
     * Stores a dictionary in the world (for example one just trained from this world's data) and optionally makes it
     * the default for {@code t}. Installing a dictionary that the world already holds, byte for byte, is a no-op.
     *
     * @throws StrataFormatException if the world holds a dictionary with the same id and different bytes (never
     *     overwritten, chunks may refer to it), or {@code default.properties} is malformed (never rewritten)
     * @throws IOException if a file cannot be read or written
     */
    public void install(StorageType t, ZstdDictionary d, boolean makeDefault) throws IOException {
        synchronized (WRITE_LOCK) {
            // Read (and so validate) default.properties first: a malformed one stops the install before any write.
            Properties defaults = null;
            if (makeDefault) {
                String what = "world " + DEFAULTS_FILE + " (" + worldDefaultsFile() + ")";
                defaults = readProperties(worldDefaultsFile(), what);
                parseDefaults(defaults, what);
            }
            ensureInWorld(t, d);
            cache.put(d.id(), d); // the world's copy is the dictionary for this id from now on
            if (defaults != null) {
                defaults.setProperty(t.dirName(), hex(d.id())); // keys that are unknown here are kept
                writeAtomically(worldDefaultsFile(), textOf(defaults));
            }
        }
    }

    // ---- lookup ------------------------------------------------------------------------------------------------

    /**
     * @param asDefault the caller puts the dictionary into the world, so that the world has no copy yet (as every new
     *     world) is nothing to report
     */
    private @Nullable ZstdDictionary lookup(int id, boolean asDefault) throws IOException {
        ZstdDictionary cached = cache.get(id);
        if (cached != null) {
            return cached;
        }
        ZstdDictionary loaded = load(id, asDefault);
        if (loaded == null) {
            return null;
        }
        ZstdDictionary raced = cache.putIfAbsent(id, loaded);
        return raced != null ? raced : loaded;
    }

    /** A dictionary that comes with Strata. */
    private record Bundled(StorageType type, byte[] bytes) {}

    /** A world copy that cannot be used, and why. */
    private record Damaged(Path file, byte[] bytes, @Nullable String recordedHash, StrataFormatException why) {}

    /**
     * World folder first, then bundled; within each, the file name does not say which type uses the dictionary. A world
     * copy that is damaged gives way to an intact bundled copy of the same id (R25), which must have the recorded hash
     * (R32); without one, the damage is thrown.
     */
    private @Nullable ZstdDictionary load(int id, boolean asDefault) throws IOException {
        Damaged damaged = null;
        for (StorageType type : StorageType.values()) {
            Path file = dictDir.resolve(fileName(type, id));
            byte[] bytes;
            try {
                bytes = Files.readAllBytes(file);
            } catch (NoSuchFileException absent) {
                continue;
            }
            String recorded = readHash(file);
            try {
                return loadWorldCopy(id, file, bytes, recorded);
            } catch (StrataFormatException e) {
                if (damaged == null) {
                    damaged = new Damaged(file, bytes, recorded, e);
                } else {
                    damaged.why().addSuppressed(e);
                }
            }
        }
        Bundled bundled = bundled(id);
        if (bundled == null || damaged != null && damaged.recordedHash() != null
                && !damaged.recordedHash().equals(sha256(bundled.bytes()))) {
            if (damaged != null) {
                throw withAdvice(id, damaged);
            }
            return null;
        }
        ZstdDictionary dict;
        try {
            dict = parse(bundled.bytes(), id, "bundled " + RESOURCE_DIR + fileName(bundled.type(), id));
        } catch (StrataFormatException e) {
            if (damaged != null) {
                e.addSuppressed(damaged.why());
            }
            throw e;
        }
        if (damaged != null || !asDefault) {
            reportStandIn(bundled.type(), dict, damaged);
        }
        return dict;
    }

    /** The damage of a dictionary that nothing here can replace, and what the owner of the world can do about it. */
    private static StrataFormatException withAdvice(int id, Damaged damaged) {
        String recorded = damaged.recordedHash();
        boolean readable;
        try {
            parse(damaged.bytes(), id, damaged.file().toString());
            readable = true;
        } catch (StrataFormatException e) {
            readable = false;
        }
        // Of a dictionary and a hash that do not match, either may be the damaged one.
        String advice = readable && recorded != null && !recorded.equals(sha256(damaged.bytes()))
                ? "; compare it with a backup of the world: if it differs, restore it from there; if the dictionary is"
                        + " known to be good, its recorded SHA-256 is wrong: delete " + hashFile(damaged.file())
                        + ", and a server with Strata writes it again"
                : "; restore the file from a backup of the world";
        return new StrataFormatException(damaged.why().getMessage() + advice, damaged.why());
    }

    /** The world's dictionary, if its content is the recorded one, or without a usable record the bundled one. */
    private ZstdDictionary loadWorldCopy(int id, Path file, byte[] bytes, @Nullable String recorded)
            throws StrataFormatException {
        ZstdDictionary dict = parse(bytes, id, file.toString());
        String actual = sha256(bytes);
        if (actual.equals(recorded)) {
            return dict;
        }
        Bundled bundled;
        try {
            bundled = bundled(id);
        } catch (IOException e) { // the jar was replaced under a running server, for example
            bundled = null;
        }
        boolean isBundled = bundled != null && Arrays.equals(bundled.bytes(), bytes);
        if (!isBundled && (recorded != null || bundled != null)) {
            throw new StrataFormatException("Damaged zstd dictionary file " + file + ": its content (SHA-256 " + actual
                    + ") is not " + (recorded != null
                            ? "the one recorded in " + hashFile(file).getFileName() + " (SHA-256 " + recorded + ")"
                            : "that of the dictionary with this id that is bundled with Strata (SHA-256 "
                                    + sha256(bundled.bytes()) + ")"));
        }
        recordHash(file, actual, recorded);
        return dict;
    }

    private @Nullable Bundled bundled(int id) throws IOException {
        for (StorageType type : StorageType.values()) {
            byte[] bytes = readResource(RESOURCE_DIR + fileName(type, id));
            if (bytes != null) {
                return new Bundled(type, bytes);
            }
        }
        return null;
    }

    /** A store that restores writes the hash of an intact dictionary that has none, or a wrong one. Never throws. */
    private void recordHash(Path file, String hash, @Nullable String wrong) {
        Consumer<String> log = notices;
        if (log == null || !restoring) {
            return;
        }
        String what = wrong == null ? "had no readable SHA-256 next to it" : "had a wrong SHA-256 next to it, although"
                + " its content is that of the dictionary bundled with Strata";
        try {
            synchronized (WRITE_LOCK) {
                writeHash(file, hash);
            }
            log.accept("Zstd dictionary file " + file + " " + what + "; it was written to "
                    + hashFile(file).getFileName());
        } catch (IOException | RuntimeException e) {
            log.accept("Zstd dictionary file " + file + " " + what + ", and it could not be written ("
                    + e.getMessage() + ")");
        }
    }

    /**
     * Reports that a bundled dictionary stands in for the world's. A store that restores (see
     * {@link #forWorldRestoringBundled}) first writes it into the world: in place of a damaged copy (renamed aside,
     * unless it changed meanwhile), or where the world has none. Never throws: a failure is a notice, the bundled copy
     * is still used.
     */
    private void reportStandIn(StorageType type, ZstdDictionary bundled, @Nullable Damaged damaged) {
        Consumer<String> log = notices;
        if (log == null) {
            return;
        }
        Path target = dictDir.resolve(fileName(type, bundled.id()));
        String problem = damaged == null
                ? "Zstd dictionary 0x" + hex(bundled.id()) + ", which chunks of this world use, is missing from "
                        + dictDir
                : "Zstd dictionary file " + damaged.file() + " is damaged (" + damaged.why().getMessage() + ")";
        if (!restoring) {
            log.accept(problem + "; chunks are decoded with the copy of dictionary 0x" + hex(bundled.id())
                    + " bundled with Strata, but the world is not self-contained without its own");
            return;
        }
        try {
            Path aside = null;
            boolean written;
            synchronized (WRITE_LOCK) {
                if (damaged != null) {
                    aside = putAside(damaged);
                }
                written = ensureInWorld(type, bundled);
            }
            if (damaged != null || written) {
                log.accept(problem + "; the copy bundled with Strata was written to " + target
                        + (aside == null ? "" : " (the damaged file was kept as " + aside.getFileName() + ")"));
            }
        } catch (IOException | RuntimeException e) {
            log.accept(problem + ", and the copy bundled with Strata could not be written to " + target + " ("
                    + e.getMessage() + "); chunks are still decoded with the bundled copy, but the world is not"
                    + " self-contained until it is there");
        }
    }

    /** Renames a damaged file, unless it is gone or has changed since it was read; null if nothing was renamed. */
    private static @Nullable Path putAside(Damaged damaged) throws IOException {
        try {
            if (!Arrays.equals(Files.readAllBytes(damaged.file()), damaged.bytes())) {
                return null;
            }
        } catch (NoSuchFileException gone) {
            return null;
        }
        Path aside = asideName(damaged.file());
        Files.move(damaged.file(), aside, ATOMIC_MOVE);
        FolderSync.forceEntryOf(aside);
        return aside;
    }

    /** {@code <file>.damaged}, or {@code <file>.damaged-2} and so on if that name is taken. */
    private static Path asideName(Path file) {
        for (int n = 1; ; n++) {
            Path aside = file.resolveSibling(file.getFileName() + DAMAGED_SUFFIX + (n == 1 ? "" : "-" + n));
            if (Files.notExists(aside)) {
                return aside;
            }
        }
    }

    /** Always through {@link ZstdDictionary#fromBytes}: damage must surface as a {@link StrataFormatException}. */
    private static ZstdDictionary parse(byte[] bytes, int expectedId, String where) throws StrataFormatException {
        ZstdDictionary dict;
        try {
            dict = ZstdDictionary.fromBytes(bytes);
        } catch (StrataFormatException e) {
            throw new StrataFormatException("Damaged zstd dictionary file " + where + ": " + e.getMessage(), e);
        }
        if (dict.id() != expectedId) {
            throw new StrataFormatException("Zstd dictionary file " + where + " is named for dictionary 0x"
                    + hex(expectedId) + " but holds dictionary 0x" + hex(dict.id()));
        }
        return dict;
    }

    private byte @Nullable [] readResource(String name) throws IOException {
        try (InputStream in = resources.getResourceAsStream(name)) {
            return in == null ? null : in.readAllBytes();
        }
    }

    // ---- default.properties and index.properties --------------------------------------------------------------------

    private Path worldDefaultsFile() {
        return dictDir.resolve(DEFAULTS_FILE);
    }

    /** The bundled index; a jar without one bundles nothing. */
    private Map<StorageType, Integer> readBundledDefaults() throws IOException {
        String name = RESOURCE_DIR + INDEX_FILE;
        byte[] bytes = readResource(name);
        String what = "bundled " + INDEX_FILE;
        return bytes == null ? new EnumMap<>(StorageType.class) : parseDefaults(parseProperties(bytes, what), what);
    }

    /** The entries of a properties file; none if it does not exist, an error if it is malformed. */
    private static Properties readProperties(Path file, String what) throws IOException {
        try {
            return parseProperties(Files.readAllBytes(file), what);
        } catch (NoSuchFileException absent) {
            return new Properties();
        }
    }

    private static Properties parseProperties(byte[] bytes, String what) throws StrataFormatException {
        Properties properties = new Properties();
        try (InputStream in = new ByteArrayInputStream(bytes)) {
            properties.load(in);
        } catch (IOException | IllegalArgumentException e) {
            throw new StrataFormatException("Unreadable " + what + ": " + e.getMessage(), e);
        }
        return properties;
    }

    /** Every storage-type key present must hold a valid id; other keys are ignored. */
    private static Map<StorageType, Integer> parseDefaults(Properties properties, String what)
            throws StrataFormatException {
        Map<StorageType, Integer> defaults = new EnumMap<>(StorageType.class);
        for (StorageType type : StorageType.values()) {
            String value = properties.getProperty(type.dirName());
            if (value == null) {
                continue;
            }
            String digits = value.trim();
            if (!HEX_ID.matcher(digits).matches() || Integer.parseUnsignedInt(digits, 16) == 0) {
                throw new StrataFormatException("Invalid " + what + ": " + type.dirName() + "=" + value
                        + " (expected a non-zero dictionary id of up to 8 hex digits)");
            }
            defaults.put(type, Integer.parseUnsignedInt(digits, 16));
        }
        return defaults;
    }

    /** The entries as {@link Properties#store} writes them, sorted, without its comment line with the time. */
    private static byte[] textOf(Properties properties) throws IOException {
        StringWriter text = new StringWriter();
        properties.store(text, null);
        String sorted = text.toString().lines().filter(line -> !line.startsWith("#")).sorted()
                .collect(Collectors.joining("\n", "", "\n"));
        return sorted.getBytes(StandardCharsets.ISO_8859_1);
    }

    // ---- hashes ----------------------------------------------------------------------------------------------------

    private static Path hashFile(Path dictionary) {
        return dictionary.resolveSibling(dictionary.getFileName() + HASH_SUFFIX);
    }

    /** The recorded hash of a dictionary file; null if there is none that can be read. */
    private static @Nullable String readHash(Path dictionary) {
        try {
            Matcher line = HASH_LINE.matcher(
                    new String(Files.readAllBytes(hashFile(dictionary)), StandardCharsets.ISO_8859_1).strip());
            return line.matches() ? line.group(1) : null;
        } catch (IOException e) {
            return null; // then nothing is known about the content; the checksum of every chunk still is
        }
    }

    private static void writeHash(Path dictionary, String hash) throws IOException {
        writeAtomically(hashFile(dictionary),
                (hash + "  " + dictionary.getFileName() + "\n").getBytes(StandardCharsets.US_ASCII));
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("every Java platform has SHA-256", e);
        }
    }

    // ---- writing ---------------------------------------------------------------------------------------------------

    /**
     * Makes sure the world holds {@code dict} as {@code <type>-<id>.zdict} with its hash next to it, writing what is
     * missing. The hash is written first: a crash in between leaves a hash without a dictionary, never the reverse.
     *
     * @return whether the dictionary was written
     * @throws StrataFormatException if the world holds another dictionary with this id, for whatever type
     */
    private boolean ensureInWorld(StorageType type, ZstdDictionary dict) throws IOException {
        String name = fileName(type, dict.id());
        byte[] bytes = dict.bytes();
        String hash = sha256(bytes);
        if (confirmedInWorld.contains(name + ' ' + hash)) {
            return false;
        }
        boolean written = false;
        synchronized (WRITE_LOCK) {
            Path target = dictDir.resolve(name);
            boolean present = false;
            for (StorageType t : StorageType.values()) {
                Path file = dictDir.resolve(fileName(t, dict.id()));
                byte[] existing;
                try {
                    existing = Files.readAllBytes(file);
                } catch (NoSuchFileException absent) {
                    continue;
                }
                if (!Arrays.equals(existing, bytes)) {
                    throw new StrataFormatException("Refusing to overwrite world dictionary " + file
                            + ": it exists with different bytes than dictionary 0x" + hex(dict.id())
                            + " (chunks may refer to it)");
                }
                present |= t == type;
            }
            if (!hash.equals(readHash(target))) {
                createDictDir();
                writeHash(target, hash);
            }
            if (!present) {
                writeAtomically(target, bytes);
                written = true;
            }
            confirmedInWorld.add(name + ' ' + hash);
        }
        return written;
    }

    private void createDictDir() throws IOException {
        if (!Files.isDirectory(dictDir)) {
            Files.createDirectories(dictDir);
            FolderSync.forceEntryOf(dictDir);
            FolderSync.forceEntryOf(dictDir.toAbsolutePath().getParent());
        }
    }

    /**
     * Writes a new temporary file of this call's own next to {@code target}, forces it to disk and renames it over
     * {@code target} in one atomic step.
     */
    private static void writeAtomically(Path target, byte[] bytes) throws IOException {
        Path tmp = target.resolveSibling(target.getFileName() + "."
                + Long.toUnsignedString(ThreadLocalRandom.current().nextLong(), 36) + TMP_SUFFIX);
        try {
            try (FileChannel ch = FileChannel.open(tmp, CREATE_NEW, WRITE)) {
                ByteBuffer buffer = ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) {
                    ch.write(buffer);
                }
                ch.force(true);
            }
            Files.move(tmp, target, ATOMIC_MOVE);
        } catch (Throwable t) {
            try {
                Files.deleteIfExists(tmp);
            } catch (IOException suppressed) {
                t.addSuppressed(suppressed);
            }
            throw t;
        }
        FolderSync.forceEntryOf(target);
    }

    private static String fileName(StorageType type, int id) {
        return type.dirName() + "-" + hex(id) + DICT_SUFFIX;
    }

    /** The id as 8 hex digits (unsigned: ids above {@link Integer#MAX_VALUE} read negative as ints). */
    private static String hex(int id) {
        return "%08x".formatted(id);
    }
}
