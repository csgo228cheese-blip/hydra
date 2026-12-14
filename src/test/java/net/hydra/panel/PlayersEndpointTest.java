package net.hydra.panel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.Set;
import net.hydra.core.CoreConfig;
import net.hydra.core.Instance;
import net.hydra.core.Permission;
import net.hydra.core.ServerProperties;
import net.hydra.core.SoftwareCatalog;
import net.hydra.core.UserStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The player list endpoint: RCON is the only way to answer "who is on", so what this endpoint has to get
 * right is saying so when it cannot - rather than answering with an empty list, which looks like a server
 * nobody plays on.
 */
class PlayersEndpointTest {

    private PanelTestKit panel;

    @AfterEach
    void stop() {
        if (panel != null) {
            panel.close();
            panel = null;
        }
    }

    private PanelTestKit start(Path root) throws Exception {
        return PanelTestKit.start(root, (instance, directory) -> {
            throw new IOException("no processes in this test");
        }, new SoftwareCatalog(url -> {
            throw new IOException("the tests have no network");
        }));
    }

    private static Instance server(PanelTestKit panel) throws Exception {
        return panel.core().create(Instance.server("survival", 25566));
    }

    @Test
    void askingAServerWithRconOffIsARefusalAndNotAnEmptyList(@TempDir Path root) throws Exception {
        panel = start(root);
        Instance instance = server(panel);
        ServerProperties properties = ServerProperties.read(
                panel.core().instanceDirectory(instance.id()).resolve("server.properties"));
        properties.set("enable-rcon", "false");
        properties.write(panel.core().instanceDirectory(instance.id()).resolve("server.properties"));
        panel.loginAsOwner();

        HttpResponse<String> answer = panel.get("/api/client/servers/" + instance.id() + "/players");

        assertEquals(409, answer.statusCode(), answer.body());
        assertTrue(panel.json(answer).getAsJsonArray("errors").get(0).getAsJsonObject().get("detail")
                .getAsString().contains("RCON"), answer.body());
    }

    @Test
    void readingThePlayerListNeedsTheConsolePermission(@TempDir Path root) throws Exception {
        panel = start(root);
        Instance instance = server(panel);
        UserStore.User bob = panel.users().create("bob", "another long password", UserStore.Role.USER);
        panel.grants().grant(bob.id(), instance.id(), Set.of(Permission.POWER));
        panel.login("bob", "another long password");

        assertEquals(403, panel.get("/api/client/servers/" + instance.id() + "/players").statusCode());
    }

    @Test
    void aFreshServerIsPreparedForRconSoTheQuestionCanBeAskedAtAll(@TempDir Path root) throws Exception {
        panel = start(root);
        Instance instance = server(panel);

        ServerProperties properties = ServerProperties.read(
                panel.core().instanceDirectory(instance.id()).resolve("server.properties"));

        assertEquals("true", properties.get("enable-rcon").orElseThrow(),
                "a server the core created is one the core can ask");
        assertEquals(String.valueOf(instance.port() + 1000), properties.get("rcon.port").orElseThrow());
    }
}