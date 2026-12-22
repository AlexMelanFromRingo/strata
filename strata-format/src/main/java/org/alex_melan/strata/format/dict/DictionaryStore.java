package org.alex_melan.strata.format.dict;

import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardOpenOption.CREATE;
import static java.nio.file.StandardOpenOption.READ;
import static java.nio.file.StandardOpenOption.TRUNCATE_EXISTING;
import static java.nio.file.StandardOpenOption.WRITE;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.regex.Pattern;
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
 * <p>Which dictionary is the default for a storage type is decided by
 * {@code <world>/strata/dicts/default.properties} ({@code region=1a2b3c4d}, {@code entities=...}, {@code poi=...}) and
 * otherwise by the bundled {@code index.properties} of the same format.
 *
 * <p>Nothing here ever turns a damaged or unreadable dictionary into "no dictionary": {@link #resolve} answers empty
 * only when no file for the id exists, and reports a file it cannot load as an {@link UncheckedIOException}. The one
 * exception (controller ruling R25): a damaged world copy of a dictionary that is also bundled, under the same id, is
 * replaced by the bundled copy when resolving (the zstd frame checksum of every chunk verifies that it is the right
 * one). A store made by {@link #forWorldRestoringBundled} (the plugin's) also copies such a bundled dictionary back
 * into the world, keeping the damaged file aside, and does the same for a bundled dictionary that the world lacks, so
 * that the world is self-contained again; the read-only stores of the CLI never change the world.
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
    private static final Pattern HEX_ID = Pattern.compile("[0-9a-fA-F]{1,8}");

    /** Serializes every write of every store in this JVM (including the read-modify-write of default.properties). */
    private static final Object WRITE_LOCK = new Object();

    private static final String DAMAGED_SUFFIX = ".damaged";

    private final Path dictDir;
    private final ClassLoader resources;
    /** Non-null: bundled dictionaries that resolve for the world are copied (back) into it; notices go here. */
    private final @Nullable Consumer<String> restoreNotices;
    private final ConcurrentHashMap<Integer, ZstdDictionary> cache = new ConcurrentHashMap<>();
    /** Names of dictionary files this instance has seen in the world with exactly the bytes it holds. */
    private final Set<String> confirmedInWorld = ConcurrentHashMap.newKeySet();

    private DictionaryStore(Path dictDir, ClassLoader resources, @Nullable Consumer<String> restoreNotices) {
        this.dictDir = dictDir;
        this.resources = resources;
        this.restoreNotices = restoreNotices;
    }

    /** The store for the world whose {@code level.dat} is in {@code worldRoot}. Touches no files until used. */
    public static DictionaryStore forWorld(Path worldRoot) {
        return forWorld(worldRoot, DictionaryStore.class.getClassLoader());
    }

    /** For tests: bundled dictionaries and their index are read from {@code resources} instead. */
    static DictionaryStore forWorld(Path worldRoot, ClassLoader resources) {
        return new DictionaryStore(worldRoot.resolve("strata").resolve("dicts"), resources, null);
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
        return new DictionaryStore(worldRoot.resolve("strata").resolve("dicts"), resources,
                java.util.Objects.requireNonNull(notices, "notices"));
    }

    /**
     * The dictionary with this id, from the world's dictionary folder first, then from the bundled ones. A dictionary
     * the world has never seen is not copied into the world by this method (see {@link #defaultFor}).
     *
     * @return the dictionary, or empty if there is no file for the id anywhere
     * @throws UncheckedIOException if a file for the id exists but cannot be read, is not a usable zstd dictionary, or
     *     holds a dictionary with another id than its name says; the cause is the {@link IOException} (a
     *     {@link StrataFormatException} for damage). It is never reported as empty.
     */
    @Override
    public Optional<ZstdDictionary> resolve(int dictId) {
        try {
            return Optional.ofNullable(lookup(dictId));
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
        Integer worldChoice = readDefaults(worldDefaultsFile(), "world " + DEFAULTS_FILE).get(t);
        Integer id = worldChoice != null ? worldChoice : readBundledDefaults().get(t);
        if (id == null) {
            return Optional.empty();
        }
        ZstdDictionary dict = lookup(id);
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
     * @throws StrataFormatException if the world holds a file of the same name with different bytes (never
     *     overwritten, chunks may refer to it), or {@code default.properties} is malformed (never rewritten)
     * @throws IOException if a file cannot be read or written
     */
    public void install(StorageType t, ZstdDictionary d, boolean makeDefault) throws IOException {
        synchronized (WRITE_LOCK) {
            // Read (and so validate) default.properties first: a malformed one stops the install before any write.
            Map<StorageType, Integer> defaults =
                    makeDefault ? readDefaults(worldDefaultsFile(), "world " + DEFAULTS_FILE) : null;
            ensureInWorld(t, d);
            cache.put(d.id(), d); // the world's copy is the dictionary for this id from now on
            if (defaults != null) {
                defaults.put(t, d.id());
                writeDefaults(defaults);
            }
        }
    }

    // ---- lookup ------------------------------------------------------------------------------------------------

    private @Nullable ZstdDictionary lookup(int id) throws IOException {
        ZstdDictionary cached = cache.get(id);
        if (cached != null) {
            return cached;
        }
        ZstdDictionary loaded = load(id);
        if (loaded == null) {
            return null;
        }
        ZstdDictionary raced = cache.putIfAbsent(id, loaded);
        return raced != null ? raced : loaded;
    }

    /**
     * World folder first, then bundled; within each, the file name does not say which type uses the dictionary. A world
     * copy that is damaged gives way to an intact bundled copy of the same id (R25); without one, the damage is thrown.
     */
    private @Nullable ZstdDictionary load(int id) throws IOException {
        StrataFormatException worldDamage = null;
        Path damagedFile = null;
        byte[] damagedBytes = null;
        for (StorageType type : StorageType.values()) {
            Path file = dictDir.resolve(fileName(type, id));
            byte[] bytes;
            try {
                bytes = Files.readAllBytes(file);
            } catch (NoSuchFileException absent) {
                continue;
            }
            try {
                return parse(bytes, id, file.toString());
            } catch (StrataFormatException damaged) {
                worldDamage = damaged;
                damagedFile = file;
                damagedBytes = bytes;
                break;
            }
        }
        for (StorageType type : StorageType.values()) {
            String resource = RESOURCE_DIR + fileName(type, id);
            byte[] bytes = readResource(resource);
            if (bytes == null) {
                continue;
            }
            ZstdDictionary bundled;
            try {
                bundled = parse(bytes, id, "bundled " + resource);
            } catch (StrataFormatException e) {
                if (worldDamage != null) {
                    e.addSuppressed(worldDamage);
                }
                throw e;
            }
            restoreInWorld(type, bundled, damagedFile, damagedBytes, worldDamage);
            return bundled;
        }
        if (worldDamage != null) {
            throw worldDamage;
        }
        return null;
    }

    /**
     * A store that restores (see {@link #forWorldRestoringBundled}) writes a bundled dictionary that had to be used
     * into the world: in place of a damaged copy (renamed aside, unless it changed meanwhile), or where the world has
     * none. Never throws: a failure is a notice, the bundled copy is still used.
     */
    private void restoreInWorld(StorageType type, ZstdDictionary bundled, @Nullable Path damagedFile,
            byte @Nullable [] damagedBytes, @Nullable StrataFormatException damage) {
        Consumer<String> notices = restoreNotices;
        if (notices == null) {
            return;
        }
        String name = fileName(type, bundled.id());
        Path target = dictDir.resolve(name);
        try {
            Path aside = null;
            boolean written;
            synchronized (WRITE_LOCK) {
                if (damagedFile != null) {
                    byte[] now;
                    try {
                        now = Files.readAllBytes(damagedFile);
                    } catch (NoSuchFileException gone) {
                        now = null;
                    }
                    if (now != null && Arrays.equals(now, damagedBytes)) {
                        aside = asideName(damagedFile);
                        Files.move(damagedFile, aside, ATOMIC_MOVE);
                        syncDirectory(damagedFile);
                    }
                }
                written = ensureInWorld(type, bundled);
            }
            if (damagedFile != null) {
                notices.accept("Zstd dictionary file " + damagedFile + " is damaged ("
                        + (damage == null ? "unreadable" : damage.getMessage()) + "); chunks are decoded with the"
                        + " intact copy of dictionary 0x" + hex(bundled.id()) + " bundled with Strata, which was"
                        + " written back to " + target + (aside == null ? "" : " (the damaged file was kept as "
                        + aside.getFileName() + ")"));
            } else if (written) {
                notices.accept("Zstd dictionary 0x" + hex(bundled.id()) + ", which chunks of this world use, was"
                        + " missing from " + dictDir + "; the copy bundled with Strata was written there");
            }
        } catch (IOException | RuntimeException e) {
            notices.accept("Could not write the bundled copy of zstd dictionary 0x" + hex(bundled.id()) + " to "
                    + target + " (" + e.getMessage() + "); chunks are still decoded with the bundled copy, but the"
                    + " world is not self-contained until it is there");
        }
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
        return bytes == null ? new EnumMap<>(StorageType.class) : parseDefaults(bytes, "bundled " + INDEX_FILE);
    }

    /** The defaults named in a world file; empty if the file does not exist, an error if it is malformed. */
    private static Map<StorageType, Integer> readDefaults(Path file, String what) throws IOException {
        byte[] bytes;
        try {
            bytes = Files.readAllBytes(file);
        } catch (NoSuchFileException absent) {
            return new EnumMap<>(StorageType.class);
        }
        return parseDefaults(bytes, what + " (" + file + ")");
    }

    /** Every storage-type key present must hold a valid id; other keys are ignored. */
    private static Map<StorageType, Integer> parseDefaults(byte[] bytes, String what) throws StrataFormatException {
        Properties properties = new Properties();
        try (InputStream in = new ByteArrayInputStream(bytes)) {
            properties.load(in);
        } catch (IOException | IllegalArgumentException e) {
            throw new StrataFormatException("Unreadable " + what + ": " + e.getMessage(), e);
        }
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

    /**
     * Rewrites default.properties with the given choices. Called with the write lock held, right after the file was
     * read, so concurrent installs cannot lose each other's entries. Entries for other keys are not preserved: the
     * file holds nothing but the three storage types.
     */
    private void writeDefaults(Map<StorageType, Integer> defaults) throws IOException {
        Map<String, String> sorted = new TreeMap<>();
        defaults.forEach((type, id) -> sorted.put(type.dirName(), hex(id)));
        StringBuilder text = new StringBuilder();
        sorted.forEach((key, value) -> text.append(key).append('=').append(value).append('\n'));
        Files.createDirectories(dictDir);
        writeAtomically(worldDefaultsFile(), text.toString().getBytes(StandardCharsets.ISO_8859_1));
    }

    // ---- writing ---------------------------------------------------------------------------------------------------

    /**
     * Makes sure the world holds {@code dict} as {@code <type>-<id>.zdict}, writing it if it is not there yet.
     *
     * @return whether the file was written
     */
    private boolean ensureInWorld(StorageType type, ZstdDictionary dict) throws IOException {
        String name = fileName(type, dict.id());
        if (confirmedInWorld.contains(name)) {
            return false;
        }
        boolean written = false;
        synchronized (WRITE_LOCK) {
            Path target = dictDir.resolve(name);
            byte[] bytes = dict.bytes();
            try {
                byte[] existing = Files.readAllBytes(target);
                if (!Arrays.equals(existing, bytes)) {
                    throw new StrataFormatException("Refusing to overwrite world dictionary " + target
                            + ": it exists with different bytes than dictionary 0x" + hex(dict.id())
                            + " (chunks may refer to it)");
                }
            } catch (NoSuchFileException absent) {
                Files.createDirectories(dictDir);
                writeAtomically(target, bytes);
                written = true;
            }
            confirmedInWorld.add(name);
        }
        return written;
    }

    /** Writes {@code <target>.tmp}, forces it to disk and renames it over {@code target} in one atomic step. */
    private static void writeAtomically(Path target, byte[] bytes) throws IOException {
        Path tmp = target.resolveSibling(target.getFileName() + TMP_SUFFIX);
        try {
            try (FileChannel ch = FileChannel.open(tmp, CREATE, TRUNCATE_EXISTING, WRITE)) {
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
        syncDirectory(target);
    }

    /** Makes the new directory entry durable. Best effort: some platforms (Windows) cannot open a directory. */
    private static void syncDirectory(Path file) {
        Path dir = file.toAbsolutePath().getParent();
        if (dir == null) {
            return;
        }
        try (FileChannel d = FileChannel.open(dir, READ)) {
            d.force(true);
        } catch (IOException | UnsupportedOperationException e) {
            // Not supported here; the file data itself is already forced.
        }
    }

    private static String fileName(StorageType type, int id) {
        return type.dirName() + "-" + hex(id) + DICT_SUFFIX;
    }

    /** The id as 8 hex digits (unsigned: ids above {@link Integer#MAX_VALUE} read negative as ints). */
    private static String hex(int id) {
        return "%08x".formatted(id);
    }
}
