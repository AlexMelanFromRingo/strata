package org.alex_melan.strata.plugin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Which world the server opens and whether it upgrades it, read from its command line as Paper reads it. */
class ServerLaunchTest {

    @TempDir
    Path dir;

    // ---- the command line of this JVM ----------------------------------------------------------------------------

    @Test
    void programArgumentsAreTheTailOfTheProcessCommandLine() {
        String[] process = {"-Xmx4G", "-Dcom.mojang.eula.agree=true", "-jar", "/srv/my server/paper.jar", "--nogui",
            "--world", "my world"};

        String launcher = "/srv/my server/paper.jar --nogui --world my world";
        assertThat(ServerLaunch.programArguments(Optional.of(process), launcher))
                .contains(List.of("--nogui", "--world", "my world"));
        assertThat(ServerLaunch.programArguments(Optional.of(new String[] {"-jar", "paper.jar"}), "paper.jar"))
                .contains(List.of());
        String[] mainClass = {"-cp", "a.jar:b.jar", "io.papermc.paperclip.Main", "nogui"};
        assertThat(ServerLaunch.programArguments(Optional.of(mainClass), "io.papermc.paperclip.Main nogui"))
                .contains(List.of("nogui"));
    }

    @Test
    void withoutTheProcessArgumentsTheLauncherCommandIsSplitAtSpaces() {
        // e.g. Windows, where ProcessHandle does not report arguments; a value with spaces cannot be told apart then
        assertThat(ServerLaunch.programArguments(Optional.empty(), "paper.jar --forceUpgrade -w survival"))
                .contains(List.of("--forceUpgrade", "-w", "survival"));
        // argument files (@file) are expanded by the launcher, so the process arguments do not match: same fallback
        assertThat(ServerLaunch.programArguments(Optional.of(new String[] {"@args.txt"}), "paper.jar --eraseCache"))
                .contains(List.of("--eraseCache"));
    }

    @Test
    void withoutTheLauncherCommandTheArgumentsAreUnknown() {
        assertThat(ServerLaunch.programArguments(Optional.of(new String[] {"-jar", "paper.jar"}), null)).isEmpty();
        assertThat(ServerLaunch.programArguments(Optional.empty(), " ")).isEmpty();
    }

    // ---- what the arguments and the server's files say -----------------------------------------------------------

    @Test
    void theWorldComesFromServerPropertiesAndBukkitYml() throws Exception {
        assertThat(ServerLaunch.resolve(List.of("nogui"), dir).worldRoot()).isEqualTo(dir.resolve("world"));

        Files.writeString(dir.resolve("server.properties"), "motd=hi\nlevel-name=survival\n");
        Files.writeString(dir.resolve("bukkit.yml"), "settings:\n  world-container: worlds\n");

        ServerLaunch launch = ServerLaunch.resolve(List.of("--nogui"), dir);
        assertThat(launch.levelName()).isEqualTo("survival");
        assertThat(launch.worldRoot()).isEqualTo(dir.resolve("worlds/survival"));
        assertThat(launch.upgrades()).isFalse();
    }

    @Test
    void optionsOverrideTheFilesAsInPaper() throws Exception {
        Files.writeString(dir.resolve("server.properties"), "level-name=survival\n");
        Files.writeString(dir.resolve("other.properties"), "level-name=creative\n");
        Files.writeString(dir.resolve("bukkit.yml"), "settings:\n  world-container: worlds\n");
        Files.writeString(dir.resolve("b2.yml"), "settings:\n  world-container: elsewhere\n");

        assertThat(root("--world", "hub")).isEqualTo(dir.resolve("worlds/hub"));
        assertThat(root("-w", "hub")).isEqualTo(dir.resolve("worlds/hub"));
        assertThat(root("--level-name=hub")).isEqualTo(dir.resolve("worlds/hub"));
        assertThat(root("-whub")).isEqualTo(dir.resolve("worlds/hub"));
        assertThat(root("--universe", "u")).isEqualTo(dir.resolve("u/survival"));
        assertThat(root("-W", "u")).isEqualTo(dir.resolve("u/survival"));
        assertThat(root("--world-container", "u")).isEqualTo(dir.resolve("u/survival"));
        assertThat(root("--config", "other.properties")).isEqualTo(dir.resolve("worlds/creative"));
        assertThat(root("-c", "other.properties")).isEqualTo(dir.resolve("worlds/creative"));
        assertThat(root("--bukkit-settings", "b2.yml")).isEqualTo(dir.resolve("elsewhere/survival"));
        assertThat(root("-W", dir.resolve("abs").toString())).isEqualTo(dir.resolve("abs/survival"));
    }

    @Test
    void upgradeOptionsAreSeenAsPaperParsesThem() throws Exception {
        for (List<String> args : List.of(List.of("--forceUpgrade"), List.of("nogui", "--eraseCache"),
                List.of("--recreateRegionFiles"), List.of("--force"), List.of("-forceUpgrade"), List.of("--erase"))) {
            assertThat(ServerLaunch.resolve(args, dir).upgrades()).as(args.toString()).isTrue();
        }
        assertThat(ServerLaunch.resolve(List.of("--forceUpgrade", "--eraseCache"), dir).upgradeOptions())
                .containsExactly("forceUpgrade", "eraseCache");
        // an option that takes a value takes the next argument, whatever it looks like
        ServerLaunch odd = ServerLaunch.resolve(List.of("--world", "--forceUpgrade"), dir);
        assertThat(odd.upgrades()).isFalse();
        assertThat(odd.levelName()).isEqualTo("--forceUpgrade");
        // after "--" nothing is an option
        assertThat(ServerLaunch.resolve(List.of("--", "--forceUpgrade"), dir).upgrades()).isFalse();
        // options of later Paper builds do not stop the parser
        assertThat(ServerLaunch.resolve(List.of("--some-new-flag", "--forceUpgrade"), dir).upgrades()).isTrue();
    }

    @Test
    void serverPropertiesInLatin1AreReadLikePaperDoes() throws Exception {
        Files.write(dir.resolve("server.properties"), "level-name=w\u00e9lt\n".getBytes(StandardCharsets.ISO_8859_1));

        assertThat(ServerLaunch.resolve(List.of(), dir).levelName()).isEqualTo("w\u00e9lt");
    }

    @Test
    void aBukkitYmlThatCannotBeReadMakesTheLaunchUnknown() throws IOException {
        Files.writeString(dir.resolve("bukkit.yml"), "settings: [unclosed\n");

        assertThatThrownBy(() -> ServerLaunch.resolve(List.of(), dir))
                .isInstanceOf(ServerLaunch.UnknownLaunchException.class)
                .hasMessageContaining("bukkit.yml");
    }

    @Test
    void argumentsPaperCannotUseMakeTheLaunchUnknown() {
        assertThatThrownBy(() -> ServerLaunch.resolve(List.of("--world"), dir))
                .isInstanceOf(ServerLaunch.UnknownLaunchException.class);
        // Paper's Main asks for one value and fails to start
        assertThatThrownBy(() -> ServerLaunch.resolve(List.of("--world-container", "u", "--world-dir", "v"), dir))
                .isInstanceOf(ServerLaunch.UnknownLaunchException.class);
    }

    private Path root(String... args) throws ServerLaunch.UnknownLaunchException {
        return ServerLaunch.resolve(List.of(args), dir).worldRoot();
    }
}
