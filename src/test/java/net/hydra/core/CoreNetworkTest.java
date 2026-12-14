package net.hydra.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The network as the core actually assembles it: a proxy that learns the servers it fronts, and
 * backends that learn to trust it - written at the moment a server starts, from the core's own state.
 */
class CoreNetworkTest {

    private Core core;

    @AfterEach
    void stop() {
        if (core != null) {
            core.close();
            core = null;
        }
    }

    private Core core(Path root) {
        return new Core(root, new CoreConfig("127.0.0.1", 8080, 25565, 0, List.of(), "", ""),
                (instance, directory) -> new SubprocessRuntime(instance, directory, CoreNetworkTest::standIn, 2000));
    }

    /** A child that stays alive without doing anything, so states are real. */
    private static List<String> standIn() {
        String java = Path.of(System.getProperty("java.home"), "bin",
                System.getProperty("os.name").toLowerCase().contains("win") ? "java.exe" : "java").toString();
        return List.of(java, "-cp", System.getProperty("java.class.path"), "net.hydra.testing.TestProcess", "echo");
    }

    private static void writeJar(Core core, String id) throws IOException {
        Instance instance = core.instances().stream().filter(i -> i.id().equals(id)).findFirst().orElseThrow();
        Files.writeString(core.instanceDirectory(id).resolve(instance.jar()), "a stand-in for a real jar");
    }

    private static void awaitRunning(Core core, String id) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline) {
            if (core.runtime(id).map(runtime -> runtime.state().isRunning()).orElse(false)) {
                return;
            }
            Thread.sleep(20);
        }
        throw new AssertionError("server " + id + " did not reach running");
    }

    @Test
    void theProxyIsWrittenFromTheServersTheCoreRuns(@TempDir Path dir) throws Exception {
        core = core(dir);
        core.create(Instance.server("lobby", 25566));
        core.create(Instance.server("survival", 25567));
        core.create(Instance.proxy("gateway", 25565));
        writeJar(core, "gateway");

        core.start("gateway");
        awaitRunning(core, "gateway");

        String config = Files.readString(core.instanceDirectory("gateway").resolve("velocity.toml"));
        assertTrue(config.contains("bind = \"0.0.0.0:25565\""), config);
        assertTrue(config.contains("lobby = \"127.0.0.1:25566\""), config);
        assertTrue(config.contains("survival = \"127.0.0.1:25567\""), config);
        core.stop("gateway", Duration.ofSeconds(10));
    }

    @Test
    void aBackendLearnsTheProxySecretWhenItStarts(@TempDir Path dir) throws Exception {
        core = core(dir);
        core.create(Instance.server("lobby", 25566));
        core.create(Instance.proxy("gateway", 25565));
        writeJar(core, "lobby");

        core.start("lobby");
        awaitRunning(core, "lobby");

        String secret = Files.readString(core.instanceDirectory("gateway").resolve("forwarding.secret")).trim();
        String backend = Files.readString(core.instanceDirectory("lobby").resolve("config/paper-global.yml"));
        assertTrue(backend.contains("secret: '" + secret + "'"), backend);
        assertEquals(secret, ProxyNetwork.existingSecret(core.instanceDirectory("lobby")));
        core.stop("lobby", Duration.ofSeconds(10));
    }

    @Test
    void aServerStartsWithNoProxyAtAll(@TempDir Path dir) throws Exception {
        core = core(dir);
        core.create(Instance.server("lobby", 25566));
        writeJar(core, "lobby");

        core.start("lobby");
        awaitRunning(core, "lobby");

        assertTrue(Files.notExists(core.instanceDirectory("lobby").resolve("config/paper-global.yml")),
                "nothing to say to a server about a proxy that does not exist");
        core.stop("lobby", Duration.ofSeconds(10));
    }

    @Test
    void aServerAddedLaterIsReachableBecauseTheProxyIsRewrittenEachTime(@TempDir Path dir) throws Exception {
        core = core(dir);
        core.create(Instance.server("lobby", 25566));
        core.create(Instance.proxy("gateway", 25565));
        writeJar(core, "gateway");
        core.start("gateway");
        awaitRunning(core, "gateway");
        core.stop("gateway", Duration.ofSeconds(10));
        assertTrue(!Files.readString(core.instanceDirectory("gateway").resolve("velocity.toml"))
                .contains("survival = "));

        core.create(Instance.server("survival", 25567));
        core.start("gateway");
        awaitRunning(core, "gateway");

        String config = Files.readString(core.instanceDirectory("gateway").resolve("velocity.toml"));
        assertTrue(config.contains("survival = \"127.0.0.1:25567\""),
                "a server created after the last start must still be reachable: " + config);
        core.stop("gateway", Duration.ofSeconds(10));
    }

    @Test
    void aProxyCreatedAfterTheBackendsStillFrontsThem(@TempDir Path dir) throws Exception {
        core = core(dir);
        core.create(Instance.server("lobby", 25566));
        core.create(Instance.proxy("gateway", 25565));
        writeJar(core, "gateway");

        core.start("gateway");
        awaitRunning(core, "gateway");

        assertTrue(Files.readString(core.instanceDirectory("gateway").resolve("velocity.toml"))
                .contains("lobby = \"127.0.0.1:25566\""));
        core.stop("gateway", Duration.ofSeconds(10));
    }
}