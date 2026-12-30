package net.hydra.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The network's two files: a proxy that knows which servers it fronts and on which port it is
 * reached, and backends that trust it.
 */
class ProxyNetworkTest {

    @Test
    void theProxyIsToldWhereToListenAndWhatItFronts(@TempDir Path dir) throws Exception {
        Instance proxy = Instance.proxy("gateway", 25565);
        List<Instance> backends = List.of(Instance.server("lobby", 25566), Instance.server("survival", 25567));

        ProxyNetwork.configureProxy(dir, proxy, backends);

        String config = Files.readString(dir.resolve("velocity.toml"));
        assertTrue(config.contains("bind = \"0.0.0.0:25565\""), config);
        assertTrue(config.contains("lobby = \"127.0.0.1:25566\""), config);
        assertTrue(config.contains("survival = \"127.0.0.1:25567\""), config);
        assertTrue(config.contains("try = [\"lobby\"]"), "the first backend is where players land");
        assertTrue(config.contains("player-info-forwarding-mode = \"modern\""), config);
        assertFalse(config.contains("{{"), "no template placeholder may survive into a config file: " + config);
    }

    @Test
    void theSecretIsCreatedOnceAndReused(@TempDir Path dir) throws Exception {
        ProxyNetwork.configureProxy(dir, Instance.proxy("gateway", 25565), List.of());
        String first = ProxyNetwork.forwardingSecret(dir);
        Path file = dir.resolve("forwarding.secret");

        ProxyNetwork.configureProxy(dir, Instance.proxy("gateway", 25565), List.of());

        assertEquals(first, ProxyNetwork.forwardingSecret(dir),
                "a new secret on every start would break every backend's trust in the proxy");
        assertEquals(first, Files.readString(file).trim());
        assertEquals(24, first.length());
    }

    @Test
    void aProxyWithNoBackendsStillStarts(@TempDir Path dir) throws Exception {
        ProxyNetwork.configureProxy(dir, Instance.proxy("gateway", 25565), List.of());

        String config = Files.readString(dir.resolve("velocity.toml"));

        assertTrue(config.contains("try = []"), config);
        assertTrue(config.contains("config-version = \"2.0\""), config);
    }

    @Test
    void aBackendIsToldToTrustTheProxy(@TempDir Path dir) throws Exception {
        Path server = dir.resolve("survival");
        Files.createDirectories(server);

        ProxyNetwork.configureBackend(server, "abc123");

        String file = Files.readString(server.resolve("config/paper-global.yml"));
        assertTrue(file.contains("velocity:"), file);
        assertTrue(file.contains("enabled: true"), file);
        assertTrue(file.contains("secret: 'abc123'"), file);
        assertEquals("abc123", ProxyNetwork.existingSecret(server));
    }

    @Test
    void aBackendConfigurationTheOperatorTouchedIsLeftAlone(@TempDir Path dir) throws Exception {
        Path server = dir.resolve("survival");
        Files.createDirectories(server.resolve("config"));
        Files.writeString(server.resolve("config/paper-global.yml"), "proxies:\n  velocity:\n    enabled: false\n");

        ProxyNetwork.configureBackend(server, "abc123");

        assertEquals("proxies:\n  velocity:\n    enabled: false\n",
                Files.readString(server.resolve("config/paper-global.yml")),
                "overwriting a file the operator tuned is worse than leaving it");
    }

    @Test
    void aServerThatWasNeverToldAboutAProxySaysSo(@TempDir Path dir) throws IOException {
        assertEquals("", ProxyNetwork.existingSecret(dir.resolve("fresh")));
    }

    @Test
    void twoProxiesWouldNotShareASecret(@TempDir Path dir) throws Exception {
        String one = ProxyNetwork.forwardingSecret(Files.createDirectories(dir.resolve("one")));
        String two = ProxyNetwork.forwardingSecret(Files.createDirectories(dir.resolve("two")));

        assertNotEquals(one, two);
    }

    @Test
    void aBungeeCordProxyGetsItsOwnConfiguration(@TempDir Path dir) throws IOException {
        Path proxy = Files.createDirectories(dir.resolve("proxy"));
        Instance bungee = Instance.proxy("proxy", 25565).withSoftware("bungeecord", "latest")
                .withJar("BungeeCord.jar");
        Instance backend = Instance.server("lobby", 25570);

        ProxyNetwork.configureProxy(proxy, bungee, List.of(backend));

        String config = Files.readString(proxy.resolve("config.yml"));
        assertTrue(config.contains("0.0.0.0:25565"), config);
        assertTrue(config.contains("lobby:"), config);
        assertTrue(config.contains("address: 127.0.0.1:25570"), config);
        assertTrue(config.contains("ip_forward: true"), config);
        assertFalse(Files.exists(proxy.resolve("velocity.toml")),
                "a BungeeCord proxy does not read velocity.toml");

        Path server = Files.createDirectories(dir.resolve("lobby"));
        ProxyNetwork.configureBackend(server, "", true);
        assertTrue(Files.readString(server.resolve("spigot.yml")).contains("bungeecord: true"));
        assertFalse(Files.exists(server.resolve("config/paper-global.yml")),
                "BungeeCord forwards identity through Spigot's own setting, not Paper's velocity section");
    }
}