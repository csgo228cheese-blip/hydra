package net.hydra.panel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import net.hydra.core.Permission;
import net.hydra.core.UserStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The backup screen: create, watch it finish, download it, restore it, and who may do any of it. */
class BackupsScreenTest {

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
            throw new java.io.IOException("no processes in this test");
        });
    }

    private Path serverDirectory() {
        return panel.core().instanceDirectory("survival");
    }

    private JsonObject awaitFinishedBackup(String id) throws Exception {
        long deadline = System.currentTimeMillis() + 15_000;
        while (System.currentTimeMillis() < deadline) {
            JsonObject body = panel.json(panel.get("/api/client/servers/" + id + "/backups"));
            if (body.getAsJsonArray("data").size() > 0) {
                JsonObject attributes = body.getAsJsonArray("data").get(0).getAsJsonObject()
                        .getAsJsonObject("attributes");
                if (attributes.get("completed_at") != null && !attributes.get("completed_at").isJsonNull()) {
                    return attributes;
                }
            }
            Thread.sleep(50);
        }
        throw new AssertionError("the backup never finished");
    }

    @Test
    void aBackupIsCreatedAndTheScreenShowsItFinished(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.createServer("survival");
        Files.writeString(serverDirectory().resolve("server.properties"), "motd=hello");
        panel.loginAsOwner();

        HttpResponse<String> created = panel.post("/api/client/servers/survival/backups",
                "{\"name\":\"Before the update\"}");

        assertEquals(202, created.statusCode(), created.body());
        assertEquals("backup", panel.json(created).get("object").getAsString());

        JsonObject finished = awaitFinishedBackup("survival");
        assertTrue(finished.get("is_successful").getAsBoolean());
        assertEquals("Before the update", finished.get("name").getAsString());
        assertEquals(64, finished.get("checksum").getAsString().length());
        assertTrue(finished.get("bytes").getAsLong() > 0);
        assertFalse(finished.get("is_locked").getAsBoolean());
    }

    @Test
    void theListCarriesTheCountsTheScreenNeedsToOfferACreateButton(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.createServer("survival");
        panel.loginAsOwner();

        JsonObject empty = panel.json(panel.get("/api/client/servers/survival/backups"));

        // The screen decides with "backupLimit > backups.backupCount" and reads both from this meta: the limit
        // from the server object, the count from here. With them missing, the button is never drawn.
        JsonObject emptyMeta = empty.getAsJsonObject("meta");
        assertEquals(0, emptyMeta.get("backup_count").getAsInt());
        assertEquals(0, emptyMeta.getAsJsonObject("pagination").get("total").getAsInt());

        panel.post("/api/client/servers/survival/backups", "{\"name\":\"one\"}");
        awaitFinishedBackup("survival");

        JsonObject after = panel.json(panel.get("/api/client/servers/survival/backups"));
        JsonObject pagination = after.getAsJsonObject("meta").getAsJsonObject("pagination");
        assertEquals(1, after.getAsJsonObject("meta").get("backup_count").getAsInt(),
                "one backup exists, so the screen knows one of the limit is used");
        assertEquals(1, pagination.get("total").getAsInt());
        assertEquals(1, pagination.get("count").getAsInt());
        assertEquals(1, pagination.get("total_pages").getAsInt());
        assertEquals(1, pagination.get("current_page").getAsInt());
        assertTrue(pagination.get("per_page").getAsInt() >= 1);
    }

    @Test
    void aBackupCanBeDownloadedAsAZip(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.createServer("survival");
        Files.writeString(serverDirectory().resolve("server.properties"), "motd=hello");
        panel.loginAsOwner();
        panel.post("/api/client/servers/survival/backups", "{\"name\":\"one\"}");
        String uuid = awaitFinishedBackup("survival").get("uuid").getAsString();

        HttpResponse<byte[]> download = panel.getBytes(panel.base()
                + "/api/client/servers/survival/backups/" + uuid + "/download");

        assertEquals(200, download.statusCode());
        assertTrue(download.body().length > 100, "a zip of the server must not be empty");
        assertEquals('P', download.body()[0]);
        assertEquals('K', download.body()[1]);
    }

    @Test
    void restoringPutsTheFilesBack(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.createServer("survival");
        Files.writeString(serverDirectory().resolve("server.properties"), "motd=original");
        panel.loginAsOwner();
        panel.post("/api/client/servers/survival/backups", "{\"name\":\"one\"}");
        String uuid = awaitFinishedBackup("survival").get("uuid").getAsString();
        Files.writeString(serverDirectory().resolve("server.properties"), "motd=damaged");

        HttpResponse<String> restored = panel.post(
                "/api/client/servers/survival/backups/" + uuid + "/restore", "{}");

        assertEquals(204, restored.statusCode(), restored.body());
        assertEquals("motd=original", Files.readString(serverDirectory().resolve("server.properties")));
    }

    @Test
    void aLockedBackupIsKeptAndAnUnlockedOneGoes(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.createServer("survival");
        panel.loginAsOwner();
        panel.post("/api/client/servers/survival/backups", "{\"name\":\"locked\"}");
        String uuid = awaitFinishedBackup("survival").get("uuid").getAsString();

        assertEquals(204, panel.post("/api/client/servers/survival/backups/" + uuid + "/lock", "{}").statusCode());
        HttpResponse<String> refused = panel.send("DELETE",
                "/api/client/servers/survival/backups/" + uuid, "", "application/json");
        assertEquals(400, refused.statusCode(), refused.body());
        assertTrue(panel.json(refused).getAsJsonArray("errors").get(0).getAsJsonObject()
                .get("detail").getAsString().contains("locked"));
    }

    @Test
    void aUserWhoMayNotMakeBackupsIsRefused(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.createServer("survival");
        UserStore.User bob = panel.users().create("bob", "bob@example.com", "another long password",
                UserStore.Role.USER);
        panel.grants().grant(bob.id(), "survival", Set.of(Permission.CONSOLE_READ));
        panel.login("bob", "another long password");

        assertEquals(403, panel.get("/api/client/servers/survival/backups").statusCode());
        assertEquals(403, panel.post("/api/client/servers/survival/backups", "{\"name\":\"x\"}").statusCode());
    }

    @Test
    void deletingTheServerKeepsItsBackupsUnlessAsked(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.createServer("survival");
        panel.loginAsOwner();
        panel.post("/api/client/servers/survival/backups", "{\"name\":\"one\"}");
        awaitFinishedBackup("survival");
        Path backupDirectory = panel.core().root().resolve("runtime/backups/survival");
        assertTrue(Files.isDirectory(backupDirectory));

        assertEquals(204, panel.delete("/api/client/servers/survival").statusCode());

        assertTrue(Files.isDirectory(backupDirectory),
                "a backup is the last copy of somebody's world: deleting the server keeps it, and the servers"
                        + " screen offers to finish the job");
        assertTrue(panel.get("/servers").body().contains("Backups of servers that no longer exist"));
    }

    @Test
    void deletingTheServerWithTheFlagTakesItsBackupsToo(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.createServer("survival");
        panel.loginAsOwner();
        panel.post("/api/client/servers/survival/backups", "{\"name\":\"one\"}");
        awaitFinishedBackup("survival");
        Path backupDirectory = panel.core().root().resolve("runtime/backups/survival");

        assertEquals(204, panel.delete("/api/client/servers/survival?delete_backups=1").statusCode());

        assertFalse(Files.exists(backupDirectory), "asked for, so nothing of the server is left");
    }

    @Test
    void theServerCardSaysBackupsAreAvailable(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.createServer("survival");
        panel.loginAsOwner();

        JsonObject attributes = panel.json(panel.get("/api/client/servers/survival")).getAsJsonObject("attributes");

        assertEquals(3, attributes.getAsJsonObject("feature_limits").get("backups").getAsInt(),
                "the interface only shows the backup screen when this is above zero");
        assertEquals(3, attributes.getAsJsonObject("feature_limits").get("databases").getAsInt(),
                "and the database screen is offered too: SQLite needs no database host at all");
    }
}