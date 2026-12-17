package net.hydra.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * What makes a freshly created directory into a Minecraft server the core can start.
 *
 * <p>Two of these settings are load-bearing rather than cosmetic. The bind address decides
 * whether a backend can be reached directly, bypassing the proxy and the port the host
 * allocated to us; the EULA decides whether the server is allowed to run at all.
 */
class ChildServerFilesTest {

    @Test
    void aProxiedServerIsBoundToLoopbackSoNobodyCanSkipTheProxy(@TempDir Path dir) throws IOException {
        Instance instance = Instance.server("survival", 25566);

        ChildServerFiles.apply(dir, instance);

        ServerProperties props = ServerProperties.read(dir.resolve("server.properties"));
        assertEquals("127.0.0.1", props.get("server-ip").orElseThrow(),
                "a backend reachable on its own port would let players bypass the proxy entirely");
        assertEquals("25566", props.get("server-port").orElseThrow());
        assertEquals("25566", props.get("query.port").orElseThrow());
    }

    @Test
    void aDirectlyExposedServerListensOnEveryInterface(@TempDir Path dir) throws IOException {
        Instance instance = Instance.server("public", 25580).withBind(Instance.Bind.ALL);

        ChildServerFiles.apply(dir, instance);

        assertEquals("0.0.0.0", ServerProperties.read(dir.resolve("server.properties"))
                .get("server-ip").orElseThrow());
    }

    @Test
    void theEulaIsAcceptedBecauseTheOperatorAcceptedItInThePanel(@TempDir Path dir) throws IOException {
        ChildServerFiles.apply(dir, Instance.server("survival", 25566));

        assertEquals("eula=true", Files.readString(dir.resolve("eula.txt")).trim(),
                "a server that cannot legally start is not a server");
    }

    @Test
    void existingSettingsCommentsAndUnknownKeysSurvive(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("server.properties"), """
                # tuned by the operator
                motd=Welcome
                max-players=50
                server-port=25565
                """);

        ChildServerFiles.apply(dir, Instance.server("survival", 25566));

        ServerProperties props = ServerProperties.read(dir.resolve("server.properties"));
        assertEquals("Welcome", props.get("motd").orElseThrow());
        assertEquals("50", props.get("max-players").orElseThrow());
        assertEquals("25566", props.get("server-port").orElseThrow());
        assertTrue(props.render().startsWith("# tuned by the operator"),
                "the operator's own file must come back with their comment intact");
    }

    @Test
    void preparingTwiceIsIdempotent(@TempDir Path dir) throws IOException {
        Instance instance = Instance.server("survival", 25566);

        ChildServerFiles.apply(dir, instance);
        String first = Files.readString(dir.resolve("server.properties"));
        ChildServerFiles.apply(dir, instance);

        assertEquals(first, Files.readString(dir.resolve("server.properties")));
    }

    @Test
    void anExistingEulaRefusalIsOverriddenRatherThanLeftToFailAtBoot(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("eula.txt"), "eula=false\n");

        ChildServerFiles.apply(dir, Instance.server("survival", 25566));

        assertEquals("true", ServerProperties.read(dir.resolve("eula.txt")).get("eula").orElseThrow());
    }

    @Test
    void preparingCreatesTheDirectoryIfItIsMissing(@TempDir Path dir) throws IOException {
        Path instanceDirectory = dir.resolve("instances").resolve("survival");

        ChildServerFiles.apply(instanceDirectory, Instance.server("survival", 25566));

        assertTrue(Files.isRegularFile(instanceDirectory.resolve("server.properties")));
    }

    /**
     * A server whose file says RCON is off is brought in line, and keeps the port and password it had.
     *
     * <p>This is the difference between a console that can be read and one that can be written after a core
     * update: an adopted server has no pipe, so RCON is the only channel into it. The password is not regenerated,
     * because a port forward or a proxy configured around it would stop working.
     */
    @Test
    void rconIsTurnedOnEvenWhenTheFileSaysItIsOff(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("server.properties"), """
                enable-rcon=false
                rcon.port=27000
                rcon.password=already-mine
                motd=Welcome
                """);

        ChildServerFiles.apply(dir, Instance.server("survival", 25566));

        ServerProperties props = ServerProperties.read(dir.resolve("server.properties"));
        assertEquals("true", props.get("enable-rcon").orElseThrow(),
                "without RCON a server taken over by a core update cannot be written to at all");
        assertEquals("27000", props.get("rcon.port").orElseThrow(), "a working port is left as it is");
        assertEquals("already-mine", props.get("rcon.password").orElseThrow(),
                "a password somebody configured around keeps working");
        assertEquals("Welcome", props.get("motd").orElseThrow());
        assertTrue(ChildServerFiles.rconEnabled(dir));
    }

    @Test
    void anUnusableRconPortIsReplacedRatherThanKept(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("server.properties"), """
                enable-rcon=false
                rcon.port=not-a-port
                """);

        ChildServerFiles.apply(dir, Instance.server("survival", 25566));

        assertEquals("26566", ServerProperties.read(dir.resolve("server.properties"))
                .get("rcon.port").orElseThrow(), "the game port plus one thousand, as a fresh server gets");
    }

    @Test
    void aProxyIsNeverGivenRcon(@TempDir Path dir) throws IOException {
        ChildServerFiles.apply(dir, Instance.proxy("proxy", 25565));

        assertFalse(ChildServerFiles.rconEnabled(dir), "Velocity has no RCON, and a setting for it would be a lie");
    }
}
