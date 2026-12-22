package org.alex_melan.strata.plugin;

import java.io.IOException;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.alex_melan.strata.agent.AgentLink;
import org.alex_melan.strata.agent.AgentLink.Transformation;
import org.alex_melan.strata.format.guard.WorldGuard;

/**
 * The world guard in mode B (spec 6.6): with the Strata agent, Paper itself writes the {@code level.dat} of a protected
 * world armed ({@link WorldGuard}), and reads the original series from an armed one, so that the file on disk is never
 * unarmed, whenever the server dies.
 *
 * <p>Paper's transformed code calls the three functions this class puts into the {@link AgentLink}:
 *
 * <ul>
 *   <li><b>before {@code level.dat} is written</b> ({@link #writing}): in a {@linkplain #guard guarded} world the
 *       series Paper is about to write is recorded, if it is not yet, and replaced by the armed one;
 *   <li><b>after {@code level.dat} or {@code level.dat_old} was read</b> ({@link #reading}): in an {@linkplain #open
 *       open} world an armed series is replaced by the recorded one, so that Paper opens the world. Any other world is
 *       read as it is on disk: Paper refuses it if it is armed;
 *   <li><b>before an upgraded copy replaces the world folder</b> ({@link #replacing}): Paper has written the copy's
 *       {@code level.dat} by itself; in a guarded world it is armed before the copy is put in place.
 * </ul>
 *
 * <p>A function never throws: if the guard cannot do its part, Paper's own value is used and the reason is logged. The
 * {@link GuardKeeper} stays in place behind it, and arms such a file as soon as it can.
 */
final class LevelDatHooks {

    /** What the guard needs of the agent; without all of it, the guard works as in mode A. */
    private static final List<Transformation> NEEDED =
            List.of(Transformation.LEVEL_READ, Transformation.LEVEL_WRITE, Transformation.LEVEL_REPLACE);

    /** Paper's {@code CompoundTag}, whose class this module does not compile against. */
    static final class PaperNbt {
        private final MethodHandle getCompound;
        private final MethodHandle getString;
        private final MethodHandle putString;
        private final MethodHandle copy;

        PaperNbt(Class<?> tag) throws ReflectiveOperationException {
            MethodHandles.Lookup lookup = MethodHandles.publicLookup();
            getCompound = lookup.findVirtual(tag, "getCompound", MethodType.methodType(Optional.class, String.class))
                    .asType(MethodType.methodType(Optional.class, Object.class, String.class));
            getString = lookup.findVirtual(tag, "getString", MethodType.methodType(Optional.class, String.class))
                    .asType(MethodType.methodType(Optional.class, Object.class, String.class));
            putString = lookup.findVirtual(tag, "putString",
                    MethodType.methodType(void.class, String.class, String.class))
                    .asType(MethodType.methodType(void.class, Object.class, String.class, String.class));
            copy = lookup.findVirtual(tag, "copy", MethodType.methodType(tag))
                    .asType(MethodType.methodType(Object.class, Object.class));
        }

        /** {@code Data.Version} of a {@code level.dat}. */
        Optional<?> version(Object root) throws Throwable {
            Optional<?> data = (Optional<?>) getCompound.invokeExact(root, "Data");
            return data.isEmpty() ? data : (Optional<?>) getCompound.invokeExact((Object) data.get(), "Version");
        }

        Optional<?> series(Object version) throws Throwable {
            return (Optional<?>) getString.invokeExact(version, "Series");
        }

        void setSeries(Object version, String series) throws Throwable {
            putString.invokeExact(version, "Series", series);
        }

        Object copy(Object root) throws Throwable {
            return (Object) copy.invokeExact(root);
        }
    }

    private final PaperNbt nbt;
    private final GuardLog log;
    private final Set<Path> guarded = ConcurrentHashMap.newKeySet();
    private final Set<Path> open = ConcurrentHashMap.newKeySet();
    /** The last failure reported per world, so that a lasting problem is logged once, not at every save. */
    private final Map<Path, String> failures = new ConcurrentHashMap<>();

    LevelDatHooks(PaperNbt nbt, GuardLog log) {
        this.nbt = Objects.requireNonNull(nbt, "nbt");
        this.log = Objects.requireNonNull(log, "log");
    }

    /**
     * Takes over Paper's reading and writing of {@code level.dat}, for no world yet.
     *
     * @param paper the loader of Paper's classes, which are loaded now
     * @return empty if the agent could not change every place this needs (logged)
     */
    static Optional<LevelDatHooks> install(AgentLink agent, ClassLoader paper, GuardLog log) {
        List<String> problems = new ArrayList<>();
        for (Transformation transformation : NEEDED) {
            if (!agent.ensure(transformation, paper)) {
                problems.add(agent.problem(transformation));
            }
        }
        if (problems.isEmpty()) {
            try {
                LevelDatHooks hooks = new LevelDatHooks(
                        new PaperNbt(Class.forName("net.minecraft.nbt.CompoundTag", false, paper)), log);
                agent.hook(Transformation.LEVEL_READ, hooks::reading);
                agent.hook(Transformation.LEVEL_WRITE, hooks::writing);
                agent.hook(Transformation.LEVEL_REPLACE, hooks::replacing);
                return Optional.of(hooks);
            } catch (ReflectiveOperationException | LinkageError e) {
                problems.add(e.toString());
            }
        }
        log.warning("The Strata agent could not take over how this server reads and writes level.dat ("
                + String.join("; ", problems) + "); Strata protects level.dat as it does without the agent");
        return Optional.empty();
    }

    /** From now on Paper writes the {@code level.dat} of this world armed. */
    void guard(Path root) {
        guarded.add(normal(root));
    }

    /** From now on Paper reads the original series in this world's {@code level.dat}, and so opens the world. */
    void open(Path root) {
        open.add(normal(root));
    }

    private static Path normal(Path root) {
        return root.toAbsolutePath().normalize();
    }

    /** Whether {@code worlds} holds {@code root}, also under another name of the same folder. */
    private static boolean holds(Set<Path> worlds, Path root) {
        if (worlds.contains(normal(root))) {
            return true;
        }
        for (Path world : worlds) {
            try {
                if (Files.isSameFile(world, root)) {
                    return true;
                }
            } catch (IOException e) {
                // one of them does not exist: not the same folder
            }
        }
        return false;
    }

    // ---- called by Paper -----------------------------------------------------------------------------------------

    Object reading(Object dataFile, Object root) {
        Path world = Objects.requireNonNull(normal((Path) dataFile).getParent());
        try {
            if (!holds(open, world)) {
                return root;
            }
            Optional<?> version = nbt.version(root);
            if (version.isPresent() && nbt.series(version.get()).filter(WorldGuard.ARMED_SERIES::equals).isPresent()) {
                nbt.setSeries(version.get(), WorldGuard.originalSeries(world));
            }
        } catch (Throwable t) { // Paper must go on, whatever it is
            report(world, "World " + world + ": the original version series of " + dataFile + " cannot be told: "
                    + Quarantine.message(t) + ". The server will refuse to open the world ('This world was created by"
                    + " an incompatible version')");
        }
        return root;
    }

    Object writing(Object worldFolder, Object root) {
        Path world = normal((Path) worldFolder);
        try {
            if (!holds(guarded, world)) {
                return root;
            }
            Object armed = nbt.copy(root); // the caller may go on using its own
            Object version = nbt.version(armed).orElseThrow(() ->
                    new IllegalStateException("the server wrote no Data.Version"));
            Optional<?> series = nbt.series(version);
            if (series.isEmpty() || !series.get().equals(WorldGuard.ARMED_SERIES)) {
                WorldGuard.recordOriginal(world, series.isPresent() ? (String) series.get() : "main");
                nbt.setSeries(version, WorldGuard.ARMED_SERIES);
            }
            failures.remove(world);
            return armed;
        } catch (Throwable t) { // Paper must save, whatever it is; the keeper arms the file as soon as it can
            report(world, "World " + world + ": level.dat is written without the protection against servers without"
                    + " Strata: " + Quarantine.message(t));
            return root;
        }
    }

    Object replacing(Object worldFolder, Object newWorld) {
        Path world = normal((Path) worldFolder);
        try {
            Path levelDat = ((Path) newWorld).resolve(WorldGuard.LEVEL_DAT);
            if (holds(guarded, world) && Files.exists(levelDat)) {
                WorldGuard.armReplacement(world, levelDat);
            }
        } catch (Throwable t) { // the upgrade goes on; the keeper arms the file as soon as it can
            report(world, "World " + world + ": the server upgrades the world, and the new level.dat is not protected"
                    + " against servers without Strata: " + Quarantine.message(t));
        }
        return newWorld;
    }

    private void report(Path world, String failure) {
        if (!failure.equals(failures.put(world, failure))) {
            log.severe(failure);
        }
    }
}
