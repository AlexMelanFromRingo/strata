package org.alex_melan.strata.format.guard;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;
import static java.nio.file.StandardOpenOption.CREATE;
import static java.nio.file.StandardOpenOption.TRUNCATE_EXISTING;
import static java.nio.file.StandardOpenOption.WRITE;

import java.io.IOException;
import java.io.Reader;
import java.io.StringWriter;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AccessDeniedException;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.NotDirectoryException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Predicate;
import org.alex_melan.strata.format.FolderSync;
import org.alex_melan.strata.format.StrataFormatException;
import org.alex_melan.strata.format.nbt.CompoundTag;
import org.alex_melan.strata.format.nbt.NbtIo;
import org.alex_melan.strata.format.nbt.StringTag;
import org.alex_melan.strata.format.nbt.Tag;
import org.jspecify.annotations.Nullable;

/**
 * Keeps a server without Strata from opening a world whose chunks are in {@code .strata} files (spec 6.6): it would
 * see no chunks, generate new terrain and save it.
 *
 * <h2>Mechanism</h2>
 *
 * <p>Minecraft refuses a world whose {@code level.dat} names another <i>series</i> of versions: before it loads
 * anything it compares {@code Data.Version.Series} with its own ({@code "main"}) and stops with "This world was
 * created by an incompatible version." ({@code LevelSummary.isCompatible}, {@code DataVersion.isCompatible}; Paper
 * 26.1.2 and 26.3). <b>Arming</b> a world sets that value to {@value #ARMED_SERIES} in {@code level.dat} and in
 * {@code level.dat_old} (Paper falls back to it when {@code level.dat} cannot be read); <b>disarming</b> puts the
 * original value back. Nothing else in the files changes: every other tag keeps its value and its position.
 *
 * <h2>The original value</h2>
 *
 * <p>It is recorded in {@code <world>/strata/guard.properties} (written atomically) <i>before</i> {@code level.dat}
 * is changed, as {@code series=<value>}; a {@code level.dat} without the value is recorded as
 * {@code series-absent=true}, one without the {@code Version} compound as {@code version-absent=true} (Minecraft reads
 * both as {@code "main"}), so disarming restores the file exactly. The record is never written with
 * {@value #ARMED_SERIES}, and never guessed: an armed world without a record stays armed (disarming it is an error),
 * unless an unarmed {@code level.dat_old} still shows the value. One record serves both files. It is kept after
 * disarming.
 *
 * <h2>Rules</h2>
 *
 * <ul>
 *   <li>A {@code level.dat} that is not valid gzip NBT, has no {@code Data} compound, or has a {@code Data},
 *       {@code Data.Version} or {@code Data.Version.Series} of the wrong type is damaged: every method throws
 *       {@link StrataFormatException} and changes nothing. Damage is never taken for "not armed".
 *   <li>Files are replaced through a temporary file and an atomic move ({@link NbtIo#writeGzipAtomic}), keeping their
 *       permissions; a file that is already as it should be is not rewritten.
 *   <li>The methods that change files are serialised within the JVM. They do not lock out other processes: a
 *       server that has the world open must be the one that arms it.
 * </ul>
 */
public final class WorldGuard {

    /** The series an armed {@code level.dat} names; no Minecraft release is of this series. */
    public static final String ARMED_SERIES = "strata";

    /** The world file Minecraft reads first. */
    public static final String LEVEL_DAT = "level.dat";

    /** The previous {@code level.dat}, which Minecraft reads when {@code level.dat} is missing or damaged. */
    public static final String LEVEL_DAT_OLD = "level.dat_old";

    /** Where the original value is recorded, relative to the world folder. */
    public static final String RECORD = "strata/guard.properties";

    private static final String KEY_SERIES = "series";
    private static final String KEY_SERIES_ABSENT = "series-absent";
    private static final String KEY_VERSION_ABSENT = "version-absent";
    private static final String STRATA_FOLDER = "strata";

    /**
     * Where Minecraft puts the files of a world that it upgrades. On a file system without hard links it moves them there
     * one by one: a crash in between leaves the record there and {@code level.dat} still in its place, and the upgrade
     * goes on at the next start, if the world can be opened.
     */
    private static final String HALF_UPGRADED_WORLD = "filefix/new_world";

    /** Serialises the changes made by this JVM (the plugin's keeper, its exit hook and its bootstrapper). */
    private static final Object LOCK = new Object();

    private WorldGuard() {}

    /**
     * Whether the world is armed: whether the file Minecraft would read, {@code level.dat} (or {@code level.dat_old}
     * if there is no {@code level.dat}), names the series {@value #ARMED_SERIES}.
     *
     * @throws NoSuchFileException if the world has neither file
     * @throws StrataFormatException if that file is damaged (see the class description)
     */
    public static boolean isArmed(Path worldRoot) throws IOException {
        List<Path> files = levelFiles(worldRoot);
        Path file = files.getFirst();
        return Series.of(readLevelFile(file), file).armed();
    }

    /**
     * Arms the world: records the original value (if it is not recorded yet), then sets the series of
     * {@code level.dat} and of {@code level.dat_old} (if it exists) to {@value #ARMED_SERIES}. Arming an armed world
     * changes nothing. Called again after the server rewrote {@code level.dat} (with its own series), it records what
     * the server wrote and arms the new file.
     *
     * <p>Every file that can be read is armed, even if the other one is damaged or cannot be read (Paper falls back to
     * {@code level.dat_old} when {@code level.dat} is damaged, so that one must be armed all the same); the failure
     * is thrown afterwards.
     *
     * @throws NoSuchFileException if the world has neither {@code level.dat} nor {@code level.dat_old}
     * @throws StrataFormatException if one of them is damaged, or the record is (the first failure; a second one is
     *     suppressed in it)
     */
    public static void arm(Path worldRoot) throws IOException {
        synchronized (LOCK) {
            List<Path> files = levelFiles(worldRoot);
            IOException failure = null;
            for (Path file : files) {
                try {
                    armFile(worldRoot, file, file.equals(files.getFirst()));
                } catch (IOException e) {
                    if (failure == null) {
                        failure = e;
                    } else {
                        failure.addSuppressed(e);
                    }
                }
            }
            if (failure != null) {
                throw failure;
            }
        }
    }

    /** Arms one level file; {@code primary}: it is the file Minecraft reads first. */
    private static void armFile(Path worldRoot, Path file, boolean primary) throws IOException {
        CompoundTag root = readLevelFile(file);
        Series series = Series.of(root, file);
        if (series.armed()) {
            return;
        }
        record(worldRoot, series.original(), primary);
        series.setTo(ARMED_SERIES);
        NbtIo.writeGzipAtomic(file, root);
    }

    /**
     * Writes the record if it is missing or damaged, or if it differs from the value of the file Minecraft reads first
     * ({@code primary}), which defines the original; {@code level.dat_old} only fills in a missing record.
     */
    private static void record(Path worldRoot, Original original, boolean primary) throws IOException {
        Optional<Original> recorded;
        try {
            recorded = readRecord(worldRoot);
        } catch (StrataFormatException damaged) {
            recorded = Optional.empty(); // replaced by the value an unarmed file still shows
        }
        if (recorded.isEmpty() || primary && !recorded.get().equals(original)) {
            writeRecord(worldRoot, original);
        }
    }

    /**
     * Disarms the world: puts the recorded original value back into {@code level.dat} and {@code level.dat_old},
     * wherever they are armed. A world that is not armed is left as it is.
     *
     * @throws StrataFormatException if a file is armed but there is no record of the original value (it is never
     *     guessed), or a file or the record is damaged; nothing is changed then
     */
    public static void disarm(Path worldRoot) throws IOException {
        synchronized (LOCK) {
            List<Path> files = new ArrayList<>();
            List<CompoundTag> roots = new ArrayList<>();
            List<Series> armed = new ArrayList<>();
            for (Path file : existingLevelFiles(worldRoot)) {
                CompoundTag root = readLevelFile(file);
                Series series = Series.of(root, file);
                if (series.armed()) {
                    files.add(file);
                    roots.add(root);
                    armed.add(series);
                }
            }
            if (files.isEmpty()) {
                return;
            }
            Original original = readRecord(worldRoot).orElseThrow(() -> new StrataFormatException(files.getFirst()
                    + " is protected by Strata (Data.Version.Series is \"" + ARMED_SERIES + "\"), but "
                    + worldRoot.resolve(RECORD) + ", which holds the original value, is missing; Strata does not guess"
                    + " it. Restore that file from a backup, or set Data.Version.Series back to \"main\" with an NBT"
                    + " editor (the value of every release of Minecraft)"));
            for (int i = 0; i < files.size(); i++) {
                armed.get(i).restore(original);
                NbtIo.writeGzipAtomic(files.get(i), roots.get(i));
            }
        }
    }

    /**
     * Disarms the world for the server that is about to read it (the plugin's bootstrapper): like {@link #disarm},
     * except that a problem with {@code level.dat_old} alone does not keep the server out. The server does not read
     * that file as long as {@code level.dat} is readable, and its next save replaces it.
     *
     * @return the problem with {@code level.dat_old}, if there is one; {@code level.dat} is disarmed all the same
     * @throws IOException as {@link #disarm}, for the file the server reads first; nothing is changed then
     */
    public static Optional<IOException> disarmForServer(Path worldRoot) throws IOException {
        synchronized (LOCK) {
            Path file = levelFiles(worldRoot).getFirst();
            CompoundTag root = NbtIo.readGzip(file);
            Series series = Series.of(root, file);
            Optional<Original> original = readRecord(worldRoot);
            if (series.armed() && original.isPresent()) {
                series.restore(original.get());
                NbtIo.writeGzipAtomic(file, root);
                series = Series.of(root, file);
            }
            try {
                disarm(worldRoot); // level.dat_old; both files if there is no record, which is an error
                return Optional.empty();
            } catch (IOException e) {
                if (series.armed()) {
                    throw e;
                }
                return Optional.of(e);
            }
        }
    }

    // ---- for a server that itself writes level.dat armed (the plugin's mode B) ------------------------------------

    /**
     * The series the server reads in the {@code level.dat} of an armed world once it is disarmed: the recorded value,
     * or {@code "main"} if the record says that the file had none (Minecraft reads such a file so).
     *
     * @throws StrataFormatException if there is no record, or it is damaged; the value is never guessed
     */
    public static String originalSeries(Path worldRoot) throws IOException {
        Original original = readRecord(worldRoot).orElseThrow(() -> new StrataFormatException(
                worldRoot.resolve(RECORD) + ", which holds the original Data.Version.Series of an armed level.dat, is"
                        + " missing"));
        return original.series() != null ? original.series() : "main";
    }

    /**
     * Records {@code series} as the original value, unless it is recorded already: before a {@code level.dat} is
     * written that is armed from the start instead of naming {@code series}.
     */
    public static void recordOriginal(Path worldRoot, String series) throws IOException {
        if (ARMED_SERIES.equals(series)) {
            throw new IllegalArgumentException("\"" + ARMED_SERIES + "\" is never an original value");
        }
        synchronized (LOCK) {
            record(worldRoot, new Original(series, false), true);
        }
    }

    /**
     * Arms one {@code level.dat} outside the world folder that is about to replace the world's own (Minecraft upgrades
     * a world in a copy of its folder): like {@link #arm}, with the record in {@code worldRoot}, whose files move
     * along.
     */
    public static void armReplacement(Path worldRoot, Path levelDat) throws IOException {
        synchronized (LOCK) {
            armFile(worldRoot, levelDat, true);
        }
    }

    /** The folders a server keeps region files in, below a world or dimension folder. */
    private static final List<String> STORAGE_FOLDERS = List.of("region", "entities", "poi");

    /**
     * Whether the world holds Strata data (controller rulings R27, R34): a regular file named {@code *.strata} directly
     * in a storage folder ({@code region}, {@code entities}, {@code poi}) where a server with Strata writes them: in
     * {@code worldRoot} itself, in {@code DIM-1} and {@code DIM1} (the old layout), and in any storage folder at any
     * depth below {@code dimensions/} (the 26.x layout: {@code dimensions/<namespace>/<path>}, where a dimension's path
     * may have several parts). {@code worldRoot} may also be one dimension folder. Symbolic links are followed (hosts
     * move dimension folders to other disks); temporary files ({@code *.strata.tmp}, {@code *.compact.tmp}) do not
     * count. Files that vanish while the scan runs are skipped.
     *
     * <p>Nothing else in the folder counts: a backup copy, {@code lost+found} or {@code .snapshots} in the world folder,
     * Strata's own folder {@code <world>/strata} (its quarantine). A server never reads region files there, so a world
     * is not protected, and a stop is not decided, because of them, and they cannot fail the scan. Below
     * {@code dimensions/} it is different: every folder there may lead to a storage folder, so one that cannot be read
     * (even the {@code lost+found} of a disk that a dimension folder links to) fails the scan — "Strata data may be
     * there". That goes for a folder inside a storage folder only if it is named like a storage folder: the key
     * {@code ns:poi} is legal, and its chunks are in {@code dimensions/ns/poi/region} (R37).
     *
     * @throws java.nio.file.NoSuchFileException if {@code worldRoot} itself does not exist: the only failure that
     *     means "no Strata data"
     * @throws IOException if {@code worldRoot}, a folder below {@code dimensions/}, a storage folder or
     *     {@code <world>/strata} exists but cannot be read: the answer would be a guess; callers must take it as
     *     "Strata data may be there"
     */
    public static boolean hasStrataData(Path worldRoot) throws IOException {
        return hasStrataData(worldRoot, file -> {});
    }

    /** {@link #hasStrataData(Path)}; {@code beforeVisit} sees every file first (tests: files vanish mid-scan). */
    static boolean hasStrataData(Path worldRoot, Consumer<Path> beforeVisit) throws IOException {
        try (DirectoryStream<Path> readable = Files.newDirectoryStream(worldRoot)) {
            // the world folder exists and can be read
        }
        for (Path base : List.of(worldRoot, worldRoot.resolve("DIM-1"), worldRoot.resolve("DIM1"))) {
            for (String storage : STORAGE_FOLDERS) {
                if (holdsStrataFiles(base.resolve(storage), beforeVisit)) {
                    return true;
                }
            }
        }
        if (dimensionsHoldStrataFiles(worldRoot.resolve("dimensions"), false, new HashSet<>(), beforeVisit)) {
            return true;
        }
        try (DirectoryStream<Path> readable = Files.newDirectoryStream(worldRoot.resolve(STRATA_FOLDER))) {
            return false;
        } catch (NoSuchFileException | NotDirectoryException absent) {
            return false; // but if Strata's own folder is there and cannot be read, nothing is certain
        }
    }

    /** Whether {@code name} is the name of a storage folder ({@code region}, {@code entities}, {@code poi}). */
    public static boolean isStorageFolderName(String name) {
        return STORAGE_FOLDERS.contains(name);
    }

    /**
     * A folder that was searched, and as what. {@code overworld/region} may be a link to {@code overworld/nvme}: that
     * folder was not looked at as a storage folder under its own name, and it must be, whichever name comes first.
     * Likewise a folder that may be closed when a link in a storage folder leads to it may not be where a dimension is.
     */
    private record Visit(Path realPath, boolean storage, boolean inStorageFolder) {}

    /**
     * Whether a {@code *.strata} file lies directly in a storage folder at or below {@code folder}, which is
     * {@code dimensions} or a folder below it (R34). Folders inside a storage folder are searched, too: a dimension may
     * be named {@code ns:poi} or {@code ns:region/x} (R37). A folder that vanishes during the scan holds nothing; links
     * are followed, and {@code seen} ends the ones that lead back.
     *
     * @throws IOException if a folder cannot be read: it may hide Strata data. The exception is a folder in a storage
     *     folder that is not named like one itself, such as the {@code lost+found} of a disk mounted there
     */
    private static boolean dimensionsHoldStrataFiles(Path folder, boolean inStorageFolder, Set<Visit> seen,
            Consumer<Path> beforeVisit) throws IOException {
        boolean storage = isStorageFolderName(String.valueOf(folder.getFileName()));
        List<Path> subfolders = new ArrayList<>();
        try {
            if (!seen.add(new Visit(folder.toRealPath(), storage, storage || inStorageFolder))) {
                return false;
            }
            try (DirectoryStream<Path> children = Files.newDirectoryStream(folder)) {
                for (Path child : children) {
                    beforeVisit.accept(child);
                    String name = child.getFileName().toString();
                    if (storage && isStrataFile(child)) {
                        return true;
                    }
                    if (!(storage && isNamedLikeStorageFile(name)) && is(BasicFileAttributes::isDirectory, child)) {
                        subfolders.add(child);
                    }
                }
            } catch (DirectoryIteratorException e) {
                throw e.getCause();
            }
        } catch (NoSuchFileException | NotDirectoryException absent) {
            return false;
        } catch (IOException e) {
            if (inStorageFolder && !storage) {
                return false;
            }
            throw e;
        }
        for (Path subfolder : subfolders) {
            if (dimensionsHoldStrataFiles(subfolder, storage || inStorageFolder, seen, beforeVisit)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isStrataFile(Path file) throws IOException {
        return file.getFileName().toString().endsWith(".strata") && is(BasicFileAttributes::isRegularFile, file);
    }

    /**
     * What {@code file} is, links followed. A file that is gone, or a link that leads nowhere, is neither a file nor a
     * folder; an answer that the system refuses (a folder that may be listed but not entered) is an error, unlike with
     * {@link Files#isDirectory}.
     */
    private static boolean is(Predicate<BasicFileAttributes> kind, Path file) throws IOException {
        try {
            return kind.test(Files.readAttributes(file, BasicFileAttributes.class));
        } catch (NoSuchFileException gone) {
            return false;
        } catch (IOException e) {
            if (!(e instanceof AccessDeniedException) && Files.isSymbolicLink(file)) {
                return false; // a link to itself
            }
            throw e;
        }
    }

    /** By name alone: a big world has tens of thousands of these files, and asking each what it is takes seconds. */
    private static boolean isNamedLikeStorageFile(String name) {
        return name.endsWith(".mca") || name.endsWith(".mcc") || name.endsWith(".strata") || name.endsWith(".tmp");
    }

    /**
     * Whether a storage folder ({@code region}, {@code entities} or {@code poi}) holds a {@code *.strata} file. A missing
     * folder holds none.
     *
     * @throws IOException if the folder exists but cannot be read
     */
    public static boolean storageFolderHoldsStrataData(Path storageFolder) throws IOException {
        return holdsStrataFiles(storageFolder, file -> {});
    }

    private static boolean holdsStrataFiles(Path folder, Consumer<Path> beforeVisit) throws IOException {
        try (DirectoryStream<Path> children = Files.newDirectoryStream(folder)) {
            for (Path child : children) {
                beforeVisit.accept(child);
                if (isStrataFile(child)) {
                    return true;
                }
            }
            return false;
        } catch (NoSuchFileException | NotDirectoryException absent) {
            return false;
        } catch (DirectoryIteratorException e) {
            throw e.getCause();
        }
    }

    // ---- the files -----------------------------------------------------------------------------------------------

    /**
     * The most memory a {@code level.dat} may need. Real ones need less than a megabyte; without a limit, a few forged
     * kilobytes of gzip would exhaust the memory of the server that is about to start. Whatever a server reads must
     * pass: Minecraft's own limit for this file is 100 MiB, and {@link NbtIo} counts up to two and a half times as much
     * for the same data (32 bytes for a byte tag in a list, where Minecraft counts 13).
     */
    private static final long MAX_LEVEL_DAT_BYTES = 256L * 1024 * 1024;

    private static CompoundTag readLevelFile(Path file) throws IOException {
        return NbtIo.readGzip(file, MAX_LEVEL_DAT_BYTES);
    }

    /** {@code level.dat} and {@code level.dat_old}, those that exist, in this order. */
    private static List<Path> existingLevelFiles(Path worldRoot) {
        List<Path> files = new ArrayList<>(2);
        for (String name : new String[] {LEVEL_DAT, LEVEL_DAT_OLD}) {
            Path file = worldRoot.resolve(name);
            if (Files.exists(file)) {
                files.add(file);
            }
        }
        return files;
    }

    /** Like {@link #existingLevelFiles}, but a world without either file is an error. */
    private static List<Path> levelFiles(Path worldRoot) throws NoSuchFileException {
        List<Path> files = existingLevelFiles(worldRoot);
        if (files.isEmpty()) {
            throw new NoSuchFileException(worldRoot.resolve(LEVEL_DAT).toString(), null,
                    "not a world folder: there is no level.dat (nor level.dat_old)");
        }
        return files;
    }

    /**
     * Where the series sits in one {@code level.dat} tree, checked for type. Changing it changes {@code root} in
     * place: a replaced value keeps its position, an added one goes last.
     */
    private record Series(CompoundTag data, @Nullable CompoundTag version, @Nullable String value) {

        static Series of(CompoundTag root, Path file) throws StrataFormatException {
            Tag data = root.get("Data");
            if (data == null) {
                throw new StrataFormatException(file + " has no Data compound: it is not the level.dat of a world");
            }
            if (!(data instanceof CompoundTag d)) {
                throw wrongType(file, "Data", data, "Compound");
            }
            Tag version = d.get("Version");
            if (version == null) {
                return new Series(d, null, null);
            }
            if (!(version instanceof CompoundTag v)) {
                throw wrongType(file, "Data.Version", version, "Compound");
            }
            Tag series = v.get("Series");
            if (series == null) {
                return new Series(d, v, null);
            }
            if (!(series instanceof StringTag s)) {
                throw wrongType(file, "Data.Version.Series", series, "String");
            }
            return new Series(d, v, s.value());
        }

        private static StrataFormatException wrongType(Path file, String path, Tag tag, String expected) {
            return new StrataFormatException(file + " is damaged: " + path + " is a " + Tag.typeName(tag.typeId())
                    + " tag, not a " + expected);
        }

        boolean armed() {
            return ARMED_SERIES.equals(value);
        }

        Original original() {
            return new Original(value, version == null);
        }

        void setTo(String series) {
            CompoundTag v = version;
            if (v == null) {
                v = new CompoundTag();
                data.put("Version", v);
            }
            v.put("Series", new StringTag(series));
        }

        void restore(Original original) {
            CompoundTag v = Objects.requireNonNull(version, "an armed file has a Version compound");
            if (original.series() != null) {
                v.put("Series", new StringTag(original.series()));
                return;
            }
            v.remove("Series");
            if (original.versionAbsent() && v.isEmpty()) {
                data.remove("Version");
            }
        }
    }

    /**
     * The original value of the series: a string, or absent ({@code series == null}), with or without the
     * {@code Version} compound around it.
     */
    private record Original(@Nullable String series, boolean versionAbsent) {}

    // ---- the record ----------------------------------------------------------------------------------------------

    private static Optional<Original> readRecord(Path worldRoot) throws IOException {
        Path file = worldRoot.resolve(RECORD);
        Path moved = worldRoot.resolve(HALF_UPGRADED_WORLD).resolve(RECORD);
        if (Files.notExists(file) && Files.exists(moved)) {
            file = moved;
        }
        Properties properties = new Properties();
        try (Reader in = Files.newBufferedReader(file, UTF_8)) {
            properties.load(in);
        } catch (NoSuchFileException e) {
            return Optional.empty();
        } catch (IllegalArgumentException e) { // a malformed \\uXXXX escape
            throw damagedRecord(file, e.getMessage());
        }
        String series = properties.getProperty(KEY_SERIES);
        boolean seriesAbsent = "true".equals(properties.getProperty(KEY_SERIES_ABSENT));
        boolean versionAbsent = "true".equals(properties.getProperty(KEY_VERSION_ABSENT));
        int forms = (series != null ? 1 : 0) + (seriesAbsent ? 1 : 0) + (versionAbsent ? 1 : 0);
        if (forms != 1 || properties.size() != 1) {
            throw damagedRecord(file, "expected exactly one of " + KEY_SERIES + "=<value>, " + KEY_SERIES_ABSENT
                    + "=true, " + KEY_VERSION_ABSENT + "=true, found " + properties.stringPropertyNames());
        }
        if (ARMED_SERIES.equals(series)) {
            throw damagedRecord(file, "it names \"" + ARMED_SERIES + "\", which is never an original value");
        }
        return Optional.of(new Original(series, versionAbsent));
    }

    private static StrataFormatException damagedRecord(Path file, String why) {
        return new StrataFormatException(file + " is damaged (" + why + "); it holds the original"
                + " Data.Version.Series of level.dat. Restore it from a backup");
    }

    /** Replaces the record atomically: a temporary file, forced to disk, moved into place, the folder synced. */
    private static void writeRecord(Path worldRoot, Original original) throws IOException {
        Properties properties = new Properties();
        if (original.series() != null) {
            properties.setProperty(KEY_SERIES, original.series());
        } else if (original.versionAbsent()) {
            properties.setProperty(KEY_VERSION_ABSENT, "true");
        } else {
            properties.setProperty(KEY_SERIES_ABSENT, "true");
        }
        StringWriter text = new StringWriter();
        properties.store(text, " Strata world guard: the original Data.Version.Series of level.dat. level.dat names\n"
                + " the series \"" + ARMED_SERIES + "\" so that a server without Strata refuses to open this world;\n"
                + " Strata puts this value back when it starts and 'strata-cli export' when no .strata file is"
                + " left.\n Do not delete or edit this file.");
        Path file = worldRoot.resolve(RECORD);
        Path dir = file.getParent();
        Files.createDirectories(dir);
        Path tmp = dir.resolve(file.getFileName() + ".tmp");
        try {
            try (FileChannel channel = FileChannel.open(tmp, CREATE, TRUNCATE_EXISTING, WRITE)) {
                ByteBuffer bytes = ByteBuffer.wrap(text.toString().getBytes(UTF_8));
                while (bytes.hasRemaining()) {
                    channel.write(bytes);
                }
                channel.force(true);
            }
            Files.move(tmp, file, ATOMIC_MOVE, REPLACE_EXISTING);
        } catch (Throwable t) {
            try {
                Files.deleteIfExists(tmp);
            } catch (IOException suppressed) {
                t.addSuppressed(suppressed);
            }
            throw t;
        }
        FolderSync.force(dir);
    }
}
