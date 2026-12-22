package org.alex_melan.strata.plugin;

import static org.assertj.core.api.Assertions.assertThat;

import io.papermc.paper.command.brigadier.CommandSourceStack;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import org.alex_melan.strata.plugin.TestSupport.CapturedLog;
import org.alex_melan.strata.plugin.TestSupport.FakeShutdown;
import org.bukkit.command.CommandSender;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.Test;

/** {@code /strata} as far as it needs no server: which subcommands exist, with and without {@code debug: true}. */
class StrataCommandTest {

    private final List<String> replies = new ArrayList<>();
    private final CommandSourceStack source = fake(CommandSourceStack.class);

    /** Answers {@code getSender} with a sender that records its messages; anything else fails the test. */
    private <T> T fake(Class<T> type) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, (proxy, method, args) ->
                switch (method.getName()) {
                    case "getSender" -> fake(CommandSender.class);
                    case "sendPlainMessage" -> {
                        replies.add((String) args[0]);
                        yield null;
                    }
                    default -> throw new UnsupportedOperationException(method.toString());
                }));
    }

    private StrataCommand command(boolean debug) {
        CapturedLog log = new CapturedLog();
        StrataBackend backend = new StrataBackend(TestSupport.config(Mode.LAZY), log.logger(), new FakeShutdown());
        return new StrataCommand(fake(Plugin.class), backend, log.logger(), debug,
                () -> List.of("Paper integration: mode A"));
    }

    private String reply(StrataCommand command, String... args) {
        replies.clear();
        command.execute(source, args);
        return String.join("\n", replies);
    }

    @Test
    void theDeveloperCommandDoesNotExistUnlessItIsSwitchedOn() {
        StrataCommand command = command(false);

        assertThat(reply(command, "debug", "pregen", "world", "5")).startsWith("Usage: /strata status")
                .doesNotContain("debug");
        assertThat(reply(command, "DEBUG")).startsWith("Usage: /strata status").doesNotContain("debug");
        assertThat(command.suggest(source, new String[] {"d"})).isEmpty();
        assertThat(command.suggest(source, new String[] {""})).containsExactly("status", "export", "verify");
        assertThat(command.suggest(source, new String[] {"debug", ""})).isEmpty();
        assertThat(command.suggest(source, new String[] {"debug", "pregen", "world", "5", ""})).isEmpty();
    }

    @Test
    void theDeveloperCommandAnswersOnceItIsSwitchedOn() {
        StrataCommand command = command(true);

        assertThat(reply(command, "debug", "pregen")).startsWith("Usage: /strata debug pregen");
        assertThat(command.suggest(source, new String[] {"d"})).containsExactly("debug");
        assertThat(command.suggest(source, new String[] {"debug", ""})).containsExactly("pregen");
    }

    @Test
    void wrongArgumentsAreExplainedBeforeAnythingIsLookedUp() {
        StrataCommand command = command(false);

        assertThat(reply(command)).startsWith("Usage: /strata status");
        assertThat(reply(command, "status"))
                .isEqualTo("Paper integration: mode A\nStrata is not active in any world");
        assertThat(reply(command, "export", "world")).startsWith("Usage: /strata export");
        assertThat(reply(command, "export", "world", "region", "a", "b")).contains("whole numbers");
        assertThat(reply(command, "export", "world", "maps", "0", "0")).contains("region, entities or poi");
        assertThat(reply(command, "verify")).startsWith("Usage: /strata verify");
        assertThat(command.suggest(source, new String[] {"export", "world", ""}))
                .containsExactly("region", "entities", "poi");
        assertThat(command.permission()).isEqualTo("strata.admin"); // Paper checks it before execute and suggest
    }
}
