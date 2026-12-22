package org.alex_melan.strata.agent;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.lang.instrument.ClassFileTransformer;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.alex_melan.strata.agent.AgentLink.Transformation;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** The agent's start and what the plugin sees of it. */
class StrataAgentTest {

    private final List<ClassFileTransformer> registered = new ArrayList<>();
    private final ByteArrayOutputStream printed = new ByteArrayOutputStream();
    private final PrintStream log = new PrintStream(printed, true);

    @AfterEach
    void withdraw() {
        System.getProperties().remove(AgentLink.KEY);
    }

    @Test
    void thePluginFindsTheAgent() {
        assertThat(AgentLink.find()).isEmpty();
        assertThat(AgentLink.foreign()).isFalse();

        StrataAgent.start(registered::add, log);

        assertThat(registered).singleElement().isInstanceOf(PaperTransformer.class);
        assertThat(AgentLink.find()).get().satisfies(agent -> {
            assertThat(agent.done(Transformation.REGION_CACHE)).isFalse();
            assertThat(agent.ensure(Transformation.REGION_CACHE, getClass().getClassLoader())).isFalse();
            assertThat(agent.problem(Transformation.REGION_CACHE)).contains("cannot be loaded");
        });
        assertThat(AgentLink.foreign()).isFalse();
        assertThat(printed.toString()).isEmpty();
    }

    @Test
    void aSecondAgentDoesNothing() {
        StrataAgent.start(registered::add, log);
        Object first = System.getProperties().get(AgentLink.KEY);

        StrataAgent.start(registered::add, log);

        assertThat(registered).hasSize(1);
        assertThat(System.getProperties().get(AgentLink.KEY)).isSameAs(first);
        assertThat(printed.toString()).contains("Another Strata agent runs in this JVM already");
    }

    @Test
    void aProblemNeverKeepsTheServerFromStarting() {
        StrataAgent.start(transformer -> {
            throw new UnsupportedOperationException("no transformers here");
        }, log);

        assertThat(printed.toString()).contains("could not start").contains("no transformers here");
    }

    @Test
    void anAgentOfAnotherVersionIsNotUsed() {
        System.getProperties().put(AgentLink.KEY, Map.of("protocol", AgentLink.PROTOCOL + 1));
        assertThat(AgentLink.find()).isEmpty();
        assertThat(AgentLink.foreign()).isTrue();

        assertThat(AgentLink.doneByAny(Transformation.REGION_CACHE)).isFalse();

        // but what it did to Paper's class is done
        System.getProperties().put(AgentLink.KEY,
                Map.of("protocol", AgentLink.PROTOCOL + 1, "done", Set.of("region-cache", "something-new")));
        assertThat(AgentLink.find()).isEmpty();
        assertThat(AgentLink.doneByAny(Transformation.REGION_CACHE)).isTrue();
        assertThat(AgentLink.doneByAny(Transformation.LEVEL_READ)).isFalse();

        System.getProperties().put(AgentLink.KEY, "a string");
        assertThat(AgentLink.find()).isEmpty();
        assertThat(AgentLink.foreign()).isTrue();
    }
}
