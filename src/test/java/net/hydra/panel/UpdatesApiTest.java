package net.hydra.panel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import java.io.IOException;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * What the panel says about newer versions of itself, and what it refuses to do about them.
 *
 * <p>This is the answer an operator reads instead of comparing version numbers on GitHub by hand, so it has to
 * name the version that is running, the version that is published, and where its jar is - and it has to refuse
 * an update that was not confirmed and one that cannot be downloaded.
 */
class UpdatesApiTest {

    private PanelTestKit panel;
    private Path root;

    @BeforeEach
    void start(@TempDir Path dir) throws Exception {
        root = dir;
        panel = PanelTestKit.start(root, (instance, directory) -> {
            throw new IOException("no processes in this test");
        });
        panel.loginAsOwner();
    }

    @AfterEach
    void stop() {
        if (panel != null) {
            panel.close();
            panel = null;
        }
    }

    @Test
    void thePanelNamesTheVersionItRunsAndTheOneThatIsPublished() throws Exception {
        HttpResponse<String> response = panel.get("/api/client/system/updates");

        assertEquals(200, response.statusCode(), response.body());
        JsonObject answer = panel.json(response);
        assertEquals("core_updates", answer.get("object").getAsString());
        assertEquals("1.0.0", answer.get("current").getAsString());
        assertTrue(answer.get("checked_at").getAsLong() > 0);
        assertTrue(answer.get("update_available").getAsBoolean());
        assertFalse(answer.get("auto_update").getAsBoolean(), "automatic updating is off unless it was asked for");
        assertFalse(answer.has("error"), response.body());
        JsonObject latest = answer.getAsJsonObject("latest");
        assertEquals("v9.9.9", latest.get("tag").getAsString());
        assertEquals("9.9.9", latest.get("version").getAsString());
        assertEquals("hydra-core-9.9.9.jar", latest.getAsJsonObject("jar").get("name").getAsString());
        assertEquals("https://example.invalid/hydra.jar", latest.getAsJsonObject("jar").get("url").getAsString());
    }

    @Test
    void aSecondLookIsAnsweredFromMemoryRatherThanFromGitHub() throws Exception {
        long first = panel.json(panel.get("/api/client/system/updates")).get("checked_at").getAsLong();

        long second = panel.json(panel.get("/api/client/system/updates")).get("checked_at").getAsLong();

        assertEquals(first, second, "the check is remembered for ten minutes");
    }

    @Test
    void updatingIsRefusedUnlessItIsConfirmedByHand() throws Exception {
        HttpResponse<String> response = panel.post("/api/client/system/updates", "{}");

        assertEquals(409, response.statusCode(), response.body());
        JsonObject answer = panel.json(response);
        assertTrue(answer.getAsJsonArray("errors").get(0).getAsJsonObject().get("detail").getAsString()
                .contains("confirmed"), response.body());
    }

    @Test
    void aReleaseThatCannotBeDownloadedIsReportedAndNothingIsReplaced() throws Exception {
        HttpResponse<String> response = panel.post("/api/client/system/updates", "{\"confirmed\": true}");

        // The stand-in release points at a host that does not resolve, so the download fails and the core is
        // never handed over: the answer has to say which part failed.
        assertEquals(502, response.statusCode(), response.body());
        JsonObject answer = panel.json(response);
        assertTrue(answer.getAsJsonArray("errors").get(0).getAsJsonObject().get("detail").getAsString()
                .contains("could not be downloaded"), response.body());
    }

    @Test
    void theMethodIsCheckedSoAMistypedRequestIsNotAnUpdate() throws Exception {
        HttpResponse<String> response = panel.put("/api/client/system/updates", "{}");

        assertEquals(405, response.statusCode(), response.body());
    }
}