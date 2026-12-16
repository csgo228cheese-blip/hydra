package net.hydra.panel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import java.io.IOException;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A database that is a file in the server's own folder.
 *
 * <p>SQLite is the engine that costs nothing: no host to configure, no archive to fetch, no account to create. It is
 * also the only one that works on an install where nobody configured a database at all, so it is what an operator
 * reaches for first - and it has to be provisioned without pretending to be a MySQL row.
 */
class SqliteDatabaseTest {

    private PanelTestKit panel;
    private Path root;

    @AfterEach
    void stop() {
        if (panel != null) {
            panel.close();
            panel = null;
        }
    }

    private void start(Path dir) throws Exception {
        root = dir;
        panel = PanelTestKit.start(dir, (instance, directory) -> {
            throw new IOException("no processes in this test");
        });
        panel.createServer("survival");
        panel.loginAsOwner();
    }

    @Test
    void aSqliteDatabaseIsAFileInTheServersFolder(@TempDir Path dir) throws Exception {
        start(dir);

        HttpResponse<String> response = panel.post("/api/client/servers/survival/databases",
                "{\"database\": \"world\", \"engine\": \"sqlite\"}");

        assertEquals(200, response.statusCode(), response.body());
        JsonObject attributes = panel.json(response).getAsJsonObject("attributes");
        assertEquals("sqlite", attributes.get("engine").getAsString());
        assertEquals("databases/world.db", attributes.get("name").getAsString());
        Path file = root.resolve("instances").resolve("survival").resolve("databases").resolve("world.db");
        assertTrue(Files.isRegularFile(file), "the file a plugin opens: " + file);

        HttpResponse<String> list = panel.get("/api/client/servers/survival/databases");
        assertEquals(200, list.statusCode(), list.body());
        assertTrue(list.body().contains("\"engine\":\"sqlite\""), list.body());
    }

    @Test
    void anEngineThisPanelCannotCreateIsRefusedWithTheReason(@TempDir Path dir) throws Exception {
        start(dir);

        HttpResponse<String> response = panel.post("/api/client/servers/survival/databases",
                "{\"database\": \"world\", \"engine\": \"postgres\"}");

        assertEquals(422, response.statusCode(), response.body());
        assertTrue(response.body().contains("sqlite"), "the answer says what it can create: " + response.body());
    }

    @Test
    void theEnginesEndpointSaysWhatIsAvailableAndThatSqliteNeedsNothing(@TempDir Path dir) throws Exception {
        start(dir);

        HttpResponse<String> response = panel.get("/api/client/databases/engines");

        assertEquals(200, response.statusCode(), response.body());
        JsonObject engine = panel.json(response).getAsJsonArray("data").get(0).getAsJsonObject();
        assertEquals("sqlite", engine.get("id").getAsString());
        assertEquals("file", engine.get("kind").getAsString());
        assertTrue(engine.get("ready").getAsBoolean(), "nothing to fetch");
    }

    @Test
    void twoDatabasesWithTheSameNameOnOneServerAreRefused(@TempDir Path dir) throws Exception {
        start(dir);
        panel.post("/api/client/servers/survival/databases", "{\"database\": \"world\", \"engine\": \"sqlite\"}");

        HttpResponse<String> again = panel.post("/api/client/servers/survival/databases",
                "{\"database\": \"world\", \"engine\": \"sqlite\"}");

        assertEquals(422, again.statusCode(), again.body());
    }
}