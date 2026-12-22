package org.alex_melan.strata.agent;

import java.io.PrintStream;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * The Java agent of mode B ({@code -javaagent:plugins/strata-<version>.jar}, spec 6.2): registers the
 * {@link PaperTransformer} and publishes the {@link AgentLink}.
 *
 * <p>On its own it changes nothing a server does: the transformed classes behave as Paper wrote them until the plugin
 * asks for more. A problem here never keeps the server from starting (an exception out of {@code premain} would end the
 * JVM); without the agent Strata runs in mode A, or says why it cannot.
 */
public final class StrataAgent {

    static final String PREFIX = "[Strata agent] ";

    private StrataAgent() {}

    /** Called by the JVM before the server's {@code main}. */
    public static void premain(String arguments, Instrumentation instrumentation) {
        start(instrumentation::addTransformer, System.err);
    }

    static void start(Consumer<ClassFileTransformer> register, PrintStream log) {
        try {
            Optional<AgentLink> link = AgentLink.publish();
            if (link.isEmpty()) {
                log.println(PREFIX + "Another Strata agent runs in this JVM already (is -javaagent given twice?); this"
                        + " one does nothing");
                return;
            }
            register.accept(new PaperTransformer(link.get(), log));
        } catch (Throwable t) { // whatever it is: the server must start without the agent
            log.println(PREFIX + "The agent could not start (" + t + "); the server runs as if it were not there");
        }
    }
}
