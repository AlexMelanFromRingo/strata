package org.alex_melan.strata.agent;

import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.BiFunction;
import org.jspecify.annotations.Nullable;

/**
 * What the agent, Paper's transformed classes and the plugin share (mode B, spec 6.2).
 *
 * <p>The three live in three class loaders that do not see each other: the agent in the JVM's application loader, Paper
 * in Paperclip's own loader (whose parent is the platform loader), the plugin in Paper's plugin loader, which holds a
 * second copy of this class. So they share one map of JDK types only, an object value in the system properties under
 * {@link #KEY}:
 *
 * <ul>
 *   <li>{@value #PROTOCOL_KEY}: {@link #PROTOCOL}, an {@code Integer}: the plugin ignores an agent that speaks another;
 *   <li>{@value #DONE_KEY}: a {@code Set<String>}, the ids of the {@link Transformation}s made. This key and the id
 *       {@code region-cache} mean the same in every protocol, for ever: what an agent did to a class stays done whether
 *       the plugin understands the agent or not;
 *   <li>{@value #PROBLEMS_KEY}: a {@code Map<String, String>}, why a transformation was not made;
 *   <li>the id of a transformation: the {@code BiFunction<Object, Object, Object>} Paper's transformed code calls there
 *       ({@link #hook}). As long as there is none (no plugin, or the plugin decided so), that code does what it did
 *       before the transformation.
 * </ul>
 */
public final class AgentLink {

    /** The system property that holds the shared map. */
    public static final String KEY = "org.alex_melan.strata.agent";

    /** The version of this contract. */
    public static final int PROTOCOL = 1;

    static final String PROTOCOL_KEY = "protocol";
    static final String DONE_KEY = "done";
    static final String PROBLEMS_KEY = "problems";

    /** What the agent changes in Paper's classes; see {@link PaperTransformer}. */
    public enum Transformation {
        /** {@code RegionFileStorage.regionCache} is no longer final. */
        REGION_CACHE("region-cache", "net.minecraft.world.level.chunk.storage.RegionFileStorage"),
        /** Hook {@code (Path file, CompoundTag root) -> CompoundTag}: a {@code level.dat} was read. */
        LEVEL_READ("level-read", "net.minecraft.world.level.storage.LevelStorageSource"),
        /** Hook {@code (Path world, CompoundTag root) -> CompoundTag}: {@code level.dat} is about to be written. */
        LEVEL_WRITE("level-write", "net.minecraft.world.level.storage.LevelStorageSource$LevelStorageAccess"),
        /**
         * Hook {@code (Path world, Path newWorld) -> ignored}: Paper is about to put {@code newWorld}, the upgraded
         * copy of the world folder, in the place of {@code world}.
         */
        LEVEL_REPLACE("level-replace", "net.minecraft.util.filefix.FileFixerUpper");

        private final String id;
        private final String className;

        Transformation(String id, String className) {
            this.id = id;
            this.className = className;
        }

        /** Its name in the shared map. */
        public String id() {
            return id;
        }

        /** The Paper class it changes. */
        public String className() {
            return className;
        }
    }

    private final Map<Object, Object> shared;
    private final Set<Object> done;
    private final Map<Object, Object> problems;

    private AgentLink(Map<Object, Object> shared, Set<Object> done, Map<Object, Object> problems) {
        this.shared = shared;
        this.done = done;
        this.problems = problems;
    }

    // ---- the agent's side ----------------------------------------------------------------------------------------

    /** Publishes a new map; empty if there is one already (another Strata agent runs in this JVM). */
    static Optional<AgentLink> publish() {
        ConcurrentMap<Object, Object> shared = new ConcurrentHashMap<>();
        Set<Object> done = ConcurrentHashMap.newKeySet();
        Map<Object, Object> problems = new ConcurrentHashMap<>();
        shared.put(PROTOCOL_KEY, PROTOCOL);
        shared.put(DONE_KEY, done);
        shared.put(PROBLEMS_KEY, problems);
        return System.getProperties().putIfAbsent(KEY, shared) == null
                ? Optional.of(new AgentLink(shared, done, problems)) : Optional.empty();
    }

    void report(Transformation transformation, @Nullable String problem) {
        if (problem == null) {
            problems.remove(transformation.id());
            done.add(transformation.id());
        } else {
            problems.put(transformation.id(), problem);
        }
    }

    // ---- the plugin's side ---------------------------------------------------------------------------------------

    /** The agent of this JVM; empty if there is none, or one of another protocol ({@link #foreign()}). */
    @SuppressWarnings("unchecked")
    public static Optional<AgentLink> find() {
        if (System.getProperties().get(KEY) instanceof Map<?, ?> shared
                && Integer.valueOf(PROTOCOL).equals(shared.get(PROTOCOL_KEY))
                && shared.get(DONE_KEY) instanceof Set<?> done
                && shared.get(PROBLEMS_KEY) instanceof Map<?, ?> problems) {
            return Optional.of(new AgentLink((Map<Object, Object>) shared, (Set<Object>) done,
                    (Map<Object, Object>) problems));
        }
        return Optional.empty();
    }

    /** Whether an agent runs that this version of Strata does not understand (another version's jar). */
    public static boolean foreign() {
        return System.getProperties().get(KEY) != null && find().isEmpty();
    }

    /** Whether any agent, also one of another protocol, says that it has made {@code transformation}. */
    public static boolean doneByAny(Transformation transformation) {
        return System.getProperties().get(KEY) instanceof Map<?, ?> shared
                && shared.get(DONE_KEY) instanceof Set<?> done && done.contains(transformation.id());
    }

    /** Whether the agent has made {@code transformation} (only once Paper's class is loaded). */
    public boolean done(Transformation transformation) {
        return done.contains(transformation.id());
    }

    /**
     * Whether the agent makes {@code transformation}: loads Paper's class, without initializing it, so that the answer
     * is final.
     *
     * @param paper the loader of Paper's classes
     */
    public boolean ensure(Transformation transformation, ClassLoader paper) {
        try {
            Class.forName(transformation.className(), false, paper);
        } catch (ClassNotFoundException | LinkageError e) {
            problems.putIfAbsent(transformation.id(), transformation.className() + " cannot be loaded: " + e);
            return false;
        }
        return done(transformation);
    }

    /** Why {@code transformation} was not made, as far as it is known. */
    public String problem(Transformation transformation) {
        Object problem = problems.get(transformation.id());
        return problem != null ? problem.toString() : transformation.className() + " was not transformed";
    }

    /**
     * Sets the function Paper's transformed code calls. It must not throw, and must return what the hook's description
     * names; see {@link Transformation}.
     */
    public void hook(Transformation transformation, BiFunction<Object, Object, Object> function) {
        shared.put(transformation.id(), Objects.requireNonNull(function, "function"));
    }

    /** Removes the function: Paper's code does what it did before the transformation. */
    public void unhook(Transformation transformation) {
        shared.remove(transformation.id());
    }
}
