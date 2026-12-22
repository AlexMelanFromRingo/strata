package org.alex_melan.strata.plugin;

import io.papermc.paper.ServerBuildInfo;
import java.util.Optional;
import org.alex_melan.strata.agent.AgentLink;
import org.alex_melan.strata.agent.AgentLink.Transformation;
import org.jspecify.annotations.Nullable;

/**
 * Which of its two modes Strata runs in (spec 6.2).
 *
 * <ul>
 *   <li><b>Mode A</b>, without a JVM option: the adapters replace the final field {@code RegionFileStorage.regionCache}
 *       by reflection, and the {@link GuardKeeper} arms {@code level.dat} again after every save of the server;
 *   <li><b>Mode B</b>, with {@code -javaagent:plugins/strata-<version>.jar}: the Strata agent has changed Paper's
 *       classes while they were loaded, so the field is not final (JEP 500 does not matter) and Paper itself keeps
 *       {@code level.dat} armed ({@link LevelDatHooks}).
 * </ul>
 *
 * <p>The two halves of mode B are independent: what the agent could not do works as in mode A.
 */
public final class AgentMode {

    private AgentMode() {}

    /** Whether the agent took {@code final} off {@code RegionFileStorage.regionCache} (once that class is loaded). */
    public static boolean regionCacheIsReplaceable() {
        Optional<AgentLink> agent = AgentLink.find();
        return agent.isPresent() && agent.get().done(Transformation.REGION_CACHE);
    }

    /** The agent's part of the world guard; null without an agent, or if it could not do it (logged). */
    static @Nullable LevelDatHooks levelDatHooks(GuardLog log) {
        if (AgentLink.foreign()) {
            log.warning("The Strata agent of this JVM belongs to another version of Strata and is not used: let"
                    + " -javaagent name the jar in plugins/ that Paper loads");
            return null;
        }
        Optional<AgentLink> agent = AgentLink.find();
        if (agent.isEmpty()) {
            return null;
        }
        return LevelDatHooks.install(agent.get(), ServerBuildInfo.buildInfo().getClass().getClassLoader(), log)
                .orElse(null);
    }

    /** One line for {@code /strata status} and the log: the mode, and what the agent does. */
    static String describe(@Nullable LevelDatHooks hooks) {
        Optional<AgentLink> agent = AgentLink.find();
        if (agent.isEmpty()) {
            return "Paper integration: mode A (reflection" + (AgentLink.foreign()
                    ? "; the Strata agent of this JVM is of another version and is not used" : ", no Strata agent")
                    + ")";
        }
        return "Paper integration: mode B (Strata agent): region cache " + (regionCacheIsReplaceable()
                ? "made replaceable" : "replaced by reflection, as in mode A ("
                        + agent.get().problem(Transformation.REGION_CACHE) + ")")
                + ", level.dat " + (hooks != null ? "written protected by the server itself"
                        : "protected again after every save, as in mode A");
    }
}
