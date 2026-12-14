package net.hydra.panel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The client API, and the keys that open it.
 *
 * <p>The interface and the API share a port and a path space, so what distinguishes them is the
 * credential - and this is where that is proven end to end: a key made in the account screen works
 * from a client that has never seen a cookie, does not need a CSRF header, cannot reach the account's
 * credentials, and stops working the moment it is revoked.
 */
class ApiKeyApiTest {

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

    /** Creates a key the way the interface does, and returns the token a script would send. */
    private String createKey(List<String> allowedIps) throws Exception {
        JsonObject body = new JsonObject();
        body.addProperty("description", "a script");
        JsonArray ips = new JsonArray();
        allowedIps.forEach(ips::add);
        body.add("allowed_ips", ips);

        HttpResponse<String> response = panel.post("/api/client/account/api-keys", body.toString());

        assertEquals(200, response.statusCode(), response.body());
        JsonObject answer = panel.json(response);
        String identifier = answer.getAsJsonObject("attributes").get("identifier").getAsString();
        String secret = answer.getAsJsonObject("meta").get("secret_token").getAsString();
        return identifier + secret;
    }

    @Test
    void aKeyCreatedInTheAccountScreenWorksFromAScript(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.loginAsOwner();

        String token = createKey(List.of());

        HttpResponse<String> response = panel.withKey("GET", "/api/client", null, token);

        assertEquals(200, response.statusCode(), response.body());
        assertEquals("list", panel.json(response).get("object").getAsString());
        assertFalse(response.body().contains(token.substring(16)), "the answer never repeats the key");
    }

    @Test
    void theKeyDoesNotNeedTheCsrfDance(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.createServer("survival");
        panel.loginAsOwner();
        String token = createKey(List.of());

        assertFalse(panel.csrf().isEmpty(), "the browser session in this test does have a CSRF cookie");

        HttpResponse<String> response = panel.withKey("PUT", "/api/client/servers/survival/startup/variable",
                "{\"key\":\"SERVER_JARFILE\",\"value\":\"server.jar\"}", token);

        assertEquals(200, response.statusCode(), response.body());
        assertEquals("server.jar", panel.core().instances().get(0).jar(),
                "a header credential cannot be forged by a web page, so the CSRF header is not what protects it");
    }

    @Test
    void withoutAKeyTheApiStaysClosed(@TempDir Path root) throws Exception {
        panel = start(root);

        assertEquals(401, panel.withKey("GET", "/api/client", null, "ptlc_aaaaaaaaaaa" + "b".repeat(32))
                .statusCode());
        assertEquals(401, panel.get("/api/client").statusCode(), "and so does a request with no session");
    }

    @Test
    void theKeyIsListedAndItsSecretIsNot(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.loginAsOwner();
        String token = createKey(List.of());

        HttpResponse<String> response = panel.get("/api/client/account/api-keys");

        assertEquals(200, response.statusCode());
        JsonObject answer = panel.json(response);
        assertEquals(1, answer.getAsJsonArray("data").size());
        JsonObject attributes = answer.getAsJsonArray("data").get(0).getAsJsonObject().getAsJsonObject("attributes");
        assertEquals("api_key", answer.getAsJsonArray("data").get(0).getAsJsonObject().get("object").getAsString());
        assertEquals("a script", attributes.get("description").getAsString());
        assertEquals(token.substring(0, 16), attributes.get("identifier").getAsString());
        assertFalse(response.body().contains(token.substring(16)), "a list must never hand a secret back out");
        assertTrue(attributes.get("allowed_ips").isJsonArray());
        assertTrue(attributes.get("created_at").getAsString().length() >= 20);
    }

    @Test
    void aKeyCannotTouchAccountCredentialsOrMintKeys(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.loginAsOwner();
        String token = createKey(List.of());
        String identifier = token.substring(0, 16);

        assertEquals(403, panel.withKey("PUT", "/api/client/account/password",
                "{\"current_password\":\"a password from the config\",\"password\":\"new\",\"password_confirmation\":\"new\"}",
                token).statusCode());
        assertEquals(403, panel.withKey("PUT", "/api/client/account/email",
                "{\"email\":\"attacker@example.com\",\"password\":\"a password from the config\"}", token).statusCode());
        assertEquals(403, panel.withKey("POST", "/api/client/account/api-keys",
                "{\"description\":\"another key\",\"allowed_ips\":[]}", token).statusCode());
        assertEquals(403, panel.withKey("DELETE", "/api/client/account/api-keys/" + identifier, null, token)
                .statusCode(), "a stolen key must not be able to delete the evidence or mint a successor");

        assertEquals(1, panel.apiKeys().list(panel.users().byUsername(PanelTestKit.OWNER).orElseThrow().id())
                .size(), "and nothing was added");
    }

    @Test
    void anAddressOutsideTheListIsRefused(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.loginAsOwner();
        String token = createKey(List.of("10.0.0.0/8"));

        HttpResponse<String> response = panel.withKey("GET", "/api/client", null, token);

        assertEquals(403, response.statusCode(), response.body());
        assertTrue(response.body().contains("does not have permission to access the API"));
        assertTrue(panel.activity().recent("", 10).stream()
                        .anyMatch(entry -> entry.event().equals("auth:ip-blocked")),
                "a blocked attempt is worth knowing about");
    }

    @Test
    void revokingAKeyStopsItAtOnce(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.loginAsOwner();
        String token = createKey(List.of());
        String identifier = token.substring(0, 16);

        assertEquals(204, panel.send("DELETE", "/api/client/account/api-keys/" + identifier, "", "application/json")
                .statusCode());

        assertEquals(401, panel.withKey("GET", "/api/client", null, token).statusCode());
    }

    @Test
    void aBadAddressOrDescriptionIsAFriendlyRefusal(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.loginAsOwner();

        JsonObject badAddress = new JsonObject();
        badAddress.addProperty("description", "a script");
        JsonArray ips = new JsonArray();
        ips.add("definitely-not-an-ip");
        badAddress.add("allowed_ips", ips);
        HttpResponse<String> response = panel.post("/api/client/account/api-keys", badAddress.toString());

        assertEquals(422, response.statusCode());
        assertTrue(response.body().contains("not an IP address"), response.body());

        JsonObject shortDescription = new JsonObject();
        shortDescription.addProperty("description", "ab");
        shortDescription.add("allowed_ips", new JsonArray());
        assertEquals(422, panel.post("/api/client/account/api-keys", shortDescription.toString()).statusCode());
    }

    @Test
    void theKeyIsWhatTheActivityLogCallsTheActor(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.createServer("survival");
        panel.loginAsOwner();
        String token = createKey(List.of());

        assertEquals(200, panel.withKey("PUT", "/api/client/servers/survival/startup/variable",
                "{\"key\":\"SERVER_APP_ARGS\",\"value\":\"nogui\"}", token).statusCode());

        var entry = panel.activity().recent("server:startup.set", 5).stream()
                .filter(candidate -> candidate.api())
                .findFirst();
        assertTrue(entry.isPresent(), "the audit trail distinguishes a script from a person");
        assertEquals(PanelTestKit.OWNER, entry.orElseThrow().actorUsername());
    }

    @Test
    void keysBelongToTheirAccountAlone(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.loginAsOwner();
        String ownerToken = createKey(List.of());
        String ownerId = panel.users().byUsername(PanelTestKit.OWNER).orElseThrow().id();
        String otherId = panel.users().create("bob", "bobs password", net.hydra.core.UserStore.Role.USER).id();

        assertEquals(1, panel.apiKeys().list(ownerId).size());
        assertEquals(0, panel.apiKeys().list(otherId).size(), "another account sees nothing of it");
        assertEquals(200, panel.withKey("GET", "/api/client", null, ownerToken).statusCode(),
                "and the key speaks for the account that made it");

        panel.login("bob", "bobs password");
        assertEquals(0, panel.json(panel.get("/api/client/account/api-keys")).getAsJsonArray("data").size(),
                "the account screen of another person does not list it");
    }

    @Test
    void thePanelItselfIsUnaffectedByTheApi(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.loginAsOwner();
        createKey(List.of());

        assertEquals(200, panel.get("/api/client").statusCode(), "the browser session keeps working");
        assertEquals(200, panel.get("/api/client/account/api-keys").statusCode());
    }
}