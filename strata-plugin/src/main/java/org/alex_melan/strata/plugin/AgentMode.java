package org.alex_melan.strata.plugin;

import io.papermc.paper.ServerBuildInfo;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.CodeSource;
import java.util.Optional;
import org.alex_melan.strata.agent.AgentLink;
import org.alex_melan.strata.agent.AgentLink.Transformation;
import org.alex_melan.strata.agent.StrataAgent;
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

    /**
     * Whether an agent took {@code final} off {@code RegionFileStorage.regionCache} (once that class is loaded): also
     * the agent of another version, which is not used for anything else.
     */
    public static boolean regionCacheIsReplaceable() {
        return AgentLink.doneByAny(Transformation.REGION_CACHE);
    }

    /**
     * Warns if the jar that {@code -javaagent} names is gone by now: Paper gives the plugin's jar the name of the file
     * that it takes from {@code plugins/update}, and the JVM ends at the next start, before Paper, if the agent's jar is
     * missing.
     *
     * @param pluginJar the jar that Paper loaded the plugin from
     */
    static void checkAgentJar(Path pluginJar, GuardLog log) {
        Path agentJar;
        try {
            CodeSource source = Class.forName(StrataAgent.class.getName(), false, ClassLoader.getSystemClassLoader())
                    .getProtectionDomain().getCodeSource();
            agentJar = Path.of(source.getLocation().toURI());
        } catch (Exception | LinkageError e) {
            return; // no agent, or it cannot be told where its jar is
        }
        warnIfGone(agentJar, pluginJar, log);
    }

    static void warnIfGone(Path agentJar, Path pluginJar, GuardLog log) {
        if (Files.notExists(agentJar)) {
            log.severe("THE NEXT START OF THIS SERVER WILL FAIL: its command has -javaagent:" + agentJar + ", but that"
                    + " file is gone. Paper has given it another name, most likely with an update from plugins/update."
                    + " Before you restart, change the command to -javaagent:" + pluginJar + ", or give that file its"
                    + " old name while the server is stopped");
        }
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
