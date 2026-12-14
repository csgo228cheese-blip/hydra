package net.hydra.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The configuration has two parents: the hosting panel, which decides how much memory the
 * container gets and which port faces the internet, and the operator, who decides everything
 * else. Getting the precedence wrong means a server that listens on a port nobody allocated,
 * or a set of children whose memory limits add up to more than the container has.
 */
class CoreConfigTest {

    private static final Map<String, String> NO_ENV = Map.of();

    @Test
    void defaultsWhenNothingIsConfigured(@TempDir Path dir) throws IOException {
        CoreConfig config = CoreConfig.load(dir.resolve("hydra-config.json"), NO_ENV);

        assertEquals("0.0.0.0", config.listenHost());
        assertEquals(8080, config.listenPort());
        assertEquals(25565, config.primaryPort());
        assertEquals(0, config.memoryLimitMb(), "0 means the host did not tell us a limit");
        assertEquals(List.of(), config.ownedPorts());
        assertEquals("", config.panelUrl());
        assertEquals("", config.nodeToken());
        assertFalse(config.hasNodeCredentials());
    }

    @Test
    void theHostsPortAndMemoryArePickedUpFromTheEnvironment(@TempDir Path dir) throws IOException {
        CoreConfig config = CoreConfig.load(dir.resolve("c.json"),
                Map.of("SERVER_PORT", "25570", "SERVER_MEMORY", "8192"));

        assertEquals(25570, config.primaryPort());
        assertEquals(8192, config.memoryLimitMb());
    }

    @Test
    void thePortFallsBackFromServerPortToTheGenericPortVariable(@TempDir Path dir) throws IOException {
        assertEquals(1234, CoreConfig.load(dir.resolve("c.json"), Map.of("PORT", "1234")).primaryPort());
    }

    @Test
    void anUnusablePortFromTheHostIsRefusedLoudlyInsteadOfFallingBackSilently(@TempDir Path dir) {
        for (String bad : List.of("", "abc", "0", "-1", "70000", "25565.5")) {
            assertThrows(IllegalStateException.class,
                    () -> CoreConfig.load(dir.resolve("c.json"), Map.of("SERVER_PORT", bad)),
                    "SERVER_PORT=<" + bad + "> must not be quietly replaced by 25565, "
                            + "because the host allocated something else");
        }
    }

    @Test
    void declaredPortsComeFromTheEnvironmentAsACommaSeparatedList(@TempDir Path dir) throws IOException {
        CoreConfig config = CoreConfig.load(dir.resolve("c.json"),
                Map.of("HYDRA_OWNED_PORTS", "25565, 25566 ,25566,25567"));

        assertEquals(List.of(25565, 25566, 25567), config.ownedPorts(), "trimmed, de-duplicated and ordered");
    }

    @Test
    void aDeclaredPortThatIsNotAPortIsRefused(@TempDir Path dir) {
        assertThrows(IllegalStateException.class,
                () -> CoreConfig.load(dir.resolve("c.json"), Map.of("HYDRA_OWNED_PORTS", "25565,banana")));
    }

    @Test
    void savedConfigurationSurvivesAndTheHostStillWinsWhereItApplies(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("hydra-config.json");
        CoreConfig saved = CoreConfig.load(file, NO_ENV)
                .withNodeCredentials("https://panel.example.com/", "tok_123")
                .withOwnedPorts(List.of(25565, 25566))
                .withMemoryLimitMb(4096);
        saved.save(file);

        CoreConfig reloaded = CoreConfig.load(file, Map.of("SERVER_PORT", "25600"));

        assertEquals("https://panel.example.com", reloaded.panelUrl(), "trailing slash removed");
        assertEquals("tok_123", reloaded.nodeToken());
        assertEquals(List.of(25565, 25566), reloaded.ownedPorts());
        assertEquals(4096, reloaded.memoryLimitMb());
        assertEquals(25600, reloaded.primaryPort(), "the port the host allocated is not up for discussion");
    }

    @Test
    void theEnvironmentOverridesWhatWasSavedForThePortsItOwns(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("hydra-config.json");
        CoreConfig.load(file, NO_ENV).withOwnedPorts(List.of(25565)).save(file);

        CoreConfig reloaded = CoreConfig.load(file, Map.of("HYDRA_OWNED_PORTS", "30000,30001"));

        assertEquals(List.of(30000, 30001), reloaded.ownedPorts());
    }

    @Test
    void aConfigurationRoundTripsThroughDiskUnchanged(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("hydra-config.json");
        CoreConfig config = new CoreConfig("127.0.0.1", 9000, 25580, 6144, List.of(25565, 25580),
                "https://panel.example.com", "secret");
        config.save(file);

        assertEquals(config, CoreConfig.load(file, NO_ENV));
    }

    @Test
    void aCorruptConfigurationIsARefusalNotASilentReset(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("hydra-config.json");
        Files.writeString(file, "{ not json");

        assertThrows(IOException.class, () -> CoreConfig.load(file, NO_ENV),
                "the operator's node token must not be silently thrown away");
    }

    @Test
    void nodeCredentialsAreKnownOnlyWhenBothHalvesArePresent(@TempDir Path dir) throws IOException {
        CoreConfig noToken = CoreConfig.load(dir.resolve("c.json"), NO_ENV)
                .withNodeCredentials("https://panel.example.com", "");
        assertFalse(noToken.hasNodeCredentials());

        CoreConfig partial = CoreConfig.load(dir.resolve("c.json"), NO_ENV)
                .withNodeCredentials("https://panel.example.com", "tok");
        assertTrue(partial.hasNodeCredentials());
    }

    @Test
    void thereIsNoOwnerUntilTheConfigurationNamesOne(@TempDir Path dir) throws IOException {
        assertFalse(CoreConfig.load(dir.resolve("c.json"), NO_ENV).owner().isConfigured());
    }

    @Test
    void ownerCredentialsAreReadFromTheConfigurationFile(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("hydra-config.json");
        CoreConfig.load(file, NO_ENV)
                .withOwner(new CoreConfig.Owner("  Operator  ", "a password from the config"))
                .save(file);

        CoreConfig reloaded = CoreConfig.load(file, NO_ENV);

        assertEquals("Operator", reloaded.owner().username());
        assertEquals("a password from the config", reloaded.owner().password());
        assertTrue(reloaded.owner().isConfigured());
    }

    @Test
    void anOwnerNeedsBothHalvesToBeConfigured() {
        assertFalse(new CoreConfig.Owner("operator", "").isConfigured());
        assertFalse(new CoreConfig.Owner("", "password").isConfigured());
        assertFalse(new CoreConfig.Owner("  ", "   ").isConfigured());
        assertTrue(new CoreConfig.Owner("operator", "password").isConfigured());
    }

    @Test
    void theListenPortAndMemoryLimitAreValidated() {
        assertThrows(IllegalArgumentException.class, () -> new CoreConfig("0.0.0.0", 0, 25565, 0, List.of(), "", ""));
        assertThrows(IllegalArgumentException.class, () -> new CoreConfig("0.0.0.0", 8080, 70000, 0, List.of(), "", ""));
        assertThrows(IllegalArgumentException.class, () -> new CoreConfig("0.0.0.0", 8080, 25565, -1, List.of(), "", ""));
        assertThrows(IllegalArgumentException.class, () -> new CoreConfig("0.0.0.0", 8080, 25565, 0, List.of(0), "", ""));
    }

    @Test
    void thePreviousCoresConfigIsUsedWhenThereIsNoHydraConfig(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("config.json"), """
                {"listenHost":"0.0.0.0","listenPort":8083,"adminUser":"operator",
                 "adminPass":"a real password","adminEmail":"c@example.com",
                 "github":{"clientId":""},"mysql":{"host":"127.0.0.1"}}
                """);

        CoreConfig config = CoreConfig.load(dir.resolve("hydra-config.json"), NO_ENV);

        assertEquals(8083, config.listenPort(), "the port the old panel answered on");
        assertEquals("operator", config.owner().username());
        assertEquals("a real password", config.owner().password(),
                "so replacing the jar does not also mean writing a configuration file before signing in");
        assertEquals("c@example.com", config.owner().email());
        assertTrue(config.owner().isConfigured());
    }

    @Test
    void aShippedDefaultPasswordIsNeverAdopted(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("config.json"), """
                {"listenPort":8080,"adminUser":"admin","adminPass":"admin"}
                """);

        CoreConfig config = CoreConfig.load(dir.resolve("hydra-config.json"), NO_ENV);

        assertFalse(config.owner().isConfigured(),
                "a migration must not be the reason a panel keeps the password the old build shipped with");
        Files.writeString(dir.resolve("config.json"), "{\"adminUser\":\"operator\",\"adminPass\":\"short\"}");
        assertFalse(CoreConfig.load(dir.resolve("hydra-config.json"), NO_ENV).owner().isConfigured(),
                "and neither when it is too short to have been chosen");
    }

    @Test
    void hydraConfigWinsOverThePreviousOne(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("config.json"), "{\"listenPort\":8083,\"adminUser\":\"old\",\"adminPass\":\"old password\"}");
        new CoreConfig("0.0.0.0", 9000, 25565, 0, List.of(), "", "")
                .withOwner(new CoreConfig.Owner("new", "new password"))
                .save(dir.resolve("hydra-config.json"));

        CoreConfig config = CoreConfig.load(dir.resolve("hydra-config.json"), NO_ENV);

        assertEquals(9000, config.listenPort());
        assertEquals("new", config.owner().username());
    }

    @Test
    void anUnreadablePreviousConfigIsIgnoredRatherThanFatal(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("config.json"), "{ not json");

        CoreConfig config = CoreConfig.load(dir.resolve("hydra-config.json"), NO_ENV);

        assertEquals(8080, config.listenPort());
        assertFalse(config.owner().isConfigured());
    }
}
