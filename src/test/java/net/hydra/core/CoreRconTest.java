package net.hydra.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The bridge between a server's settings and the RCON connection: the values have to be the ones the server
 * was started with, and asking a server that has RCON off has to be a refusal with a reason.
 */
class CoreRconTest {

    @Test
    void preparingAServerSwitchesRconOnWithAPortAndAPassword(@TempDir Path dir) throws Exception {
        Instance instance = Instance.server("survival", 25566);

        ChildServerFiles.apply(dir, instance);

        ServerProperties properties = ServerProperties.read(dir.resolve("server.properties"));
        assertEquals("true", properties.get("enable-rcon").orElseThrow());
        assertEquals("26566", properties.get("rcon.port").orElseThrow(), "a thousand above the game port");
        assertTrue(properties.get("rcon.password").orElseThrow().length() >= 24,
                "a password long enough that guessing it is not a thing");
        assertEquals("false", properties.get("broadcast-rcon-to-ops").orElseThrow());
    }

    @Test
    void preparingAgainLeavesThePasswordAndPortAlone(@TempDir Path dir) throws Exception {
        Instance instance = Instance.server("survival", 25566);
        ChildServerFiles.apply(dir, instance);
        String password = ServerProperties.read(dir.resolve("server.properties")).get("rcon.password").orElseThrow();

        ChildServerFiles.apply(dir, instance);

        assertEquals(password,
                ServerProperties.read(dir.resolve("server.properties")).get("rcon.password").orElseThrow(),
                "a new password on every start would break whatever the operator configured around it");
    }

    @Test
    void aServerWithRconSwitchedOffIsARefusalWithAReason(@TempDir Path dir) throws Exception {
        try (Core core = new Core(dir.resolve("panel"), new CoreConfig("127.0.0.1", 8080, 25565, 0, List.of(),
                "", ""), (instance, directory) -> new SubprocessRuntime(instance, directory,
                () -> List.of("unused"), 100))) {
            core.create(Instance.server("survival", 25566));
            ServerProperties properties = ServerProperties.read(
                    core.instanceDirectory("survival").resolve("server.properties"));
            properties.set("enable-rcon", "false");
            properties.write(core.instanceDirectory("survival").resolve("server.properties"));

            CoreException error = assertThrows(CoreException.class, () -> core.players("survival"));

            assertEquals(CoreException.Kind.CONFLICT, error.kind());
            assertTrue(error.getMessage().contains("RCON switched off"), error.getMessage());
        }
    }

    @Test
    void aServerThatIsNotListeningOnItsRconPortIsReportedRatherThanWaiting(@TempDir Path dir) throws Exception {
        try (Core core = new Core(dir.resolve("panel"), new CoreConfig("127.0.0.1", 8080, 25565, 0, List.of(),
                "", ""), (instance, directory) -> new SubprocessRuntime(instance, directory,
                () -> List.of("unused"), 100))) {
            core.create(Instance.server("survival", 25566));
            // Point it at a port nobody listens on: the refusal must name the server, not hang.
            ServerProperties properties = ServerProperties.read(
                    core.instanceDirectory("survival").resolve("server.properties"));
            properties.set("rcon.port", "1");
            properties.write(core.instanceDirectory("survival").resolve("server.properties"));

            CoreException error = assertThrows(CoreException.class, () -> core.players("survival"));

            assertEquals(CoreException.Kind.CONFLICT, error.kind());
            assertTrue(error.getMessage().contains("did not answer"), error.getMessage());
        }
    }

    @Test
    void theRconPortNeverCollidesWithItselfAtTheTopOfTheRange() {
        assertEquals(26566, ChildServerFiles.rconPortFor(25566));
        assertEquals(64535 + 1000 - 1000, ChildServerFiles.rconPortFor(65535));
        assertFalse(ChildServerFiles.rconPortFor(65535) > 65535, "the derived port has to be a port");
    }
}