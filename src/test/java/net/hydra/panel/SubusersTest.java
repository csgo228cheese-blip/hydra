package net.hydra.panel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import net.hydra.core.Permission;
import net.hydra.core.UserStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Handing one server to another person, with only the rights they were given.
 *
 * <p>The screens the interface draws for this are driven by two things the tests pin: the
 * permission strings it understands, and the rule that nobody can grant what they do not hold.
 */
class SubusersTest {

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

    private UserStore.User account(String username, String email) throws Exception {
        return panel.users().create(username, email, "another long password", UserStore.Role.USER);
    }

    private JsonObject attributes(HttpResponse<String> response) {
        return panel.json(response).getAsJsonObject("attributes");
    }

    private List<String> permissionsOf(JsonObject attributes) {
        return attributes.getAsJsonArray("permissions").asList().stream()
                .map(com.google.gson.JsonElement::getAsString).toList();
    }

    @Test
    void theOwnerSeesWhoHasAccessAndWhatTheyMayDo(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.createServer("survival");
        UserStore.User bob = account("bob", "");
        panel.grants().grant(bob.id(), "survival", Set.of(Permission.POWER, Permission.CONSOLE_READ));
        panel.loginAsOwner();

        HttpResponse<String> response = panel.get("/api/client/servers/survival/users");

        assertEquals(200, response.statusCode(), response.body());
        JsonObject body = panel.json(response);
        assertEquals(1, body.getAsJsonArray("data").size());
        JsonObject subuser = body.getAsJsonArray("data").get(0).getAsJsonObject();
        assertEquals("subuser", subuser.get("object").getAsString());
        JsonObject first = subuser.getAsJsonObject("attributes");
        assertEquals("bob", first.get("username").getAsString());
        assertEquals("", first.get("email").getAsString(), "this panel has no addresses to show");
        assertTrue(first.get("image").getAsString().contains("gravatar"));
        List<String> permissions = permissionsOf(first);
        assertTrue(permissions.contains("control.start"), permissions.toString());
        assertTrue(permissions.contains("websocket.connect"), permissions.toString());
        assertFalse(permissions.contains("file.read"), permissions.toString());
    }

    @Test
    void theOwnerCanHandAServerToAnAccountByName(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.createServer("survival");
        UserStore.User bob = account("bob", "");
        panel.loginAsOwner();

        HttpResponse<String> response = panel.post("/api/client/servers/survival/users",
                "{\"email\":\"bob\",\"permissions\":[\"control.start\",\"control.stop\"]}");

        assertEquals(200, response.statusCode(), response.body());
        assertEquals("bob", attributes(response).get("username").getAsString());
        assertEquals(Set.of(Permission.POWER), panel.grants().permissionsFor(bob.id(), "survival"));
    }

    @Test
    void handingAServerToAnAccountNobodyHasIsRefusedWithAReadableMessage(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.createServer("survival");
        panel.loginAsOwner();

        HttpResponse<String> response = panel.post("/api/client/servers/survival/users",
                "{\"email\":\"nobody@example.com\",\"permissions\":[\"control.start\"]}");

        assertEquals(422, response.statusCode(), response.body());
        assertTrue(panel.json(response).getAsJsonArray("errors").get(0).getAsJsonObject()
                .get("detail").getAsString().contains("No account"), response.body());
    }

    @Test
    void permissionsCanBeChangedAndTakenAwayAgain(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.createServer("survival");
        UserStore.User bob = account("bob", "");
        panel.grants().grant(bob.id(), "survival", Set.of(Permission.POWER));
        panel.loginAsOwner();

        HttpResponse<String> changed = panel.post("/api/client/servers/survival/users/" + bob.id(),
                "{\"email\":\"bob\",\"permissions\":[\"file.read\"]}");
        assertEquals(200, changed.statusCode(), changed.body());
        assertEquals(Set.of(Permission.FILES_READ), panel.grants().permissionsFor(bob.id(), "survival"));

        HttpResponse<String> removed = panel.send("DELETE", "/api/client/servers/survival/users/" + bob.id(),
                "", "application/json");
        assertEquals(204, removed.statusCode(), removed.body());
        assertEquals(Set.of(), panel.grants().permissionsFor(bob.id(), "survival"));
        assertEquals(0, panel.json(panel.get("/api/client/servers/survival/users")).getAsJsonArray("data").size());
    }

    @Test
    void aSubuserCannotEditTheirOwnAccess(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.createServer("survival");
        UserStore.User bob = account("bob", "");
        panel.grants().grant(bob.id(), "survival", Set.of(Permission.USERS, Permission.CONSOLE_READ));
        panel.login("bob", "another long password");

        HttpResponse<String> response = panel.post("/api/client/servers/survival/users/" + bob.id(),
                "{\"permissions\":[\"control.start\",\"file.update\"]}");

        assertEquals(422, response.statusCode(), response.body());
        assertEquals(Set.of(Permission.USERS, Permission.CONSOLE_READ),
                panel.grants().permissionsFor(bob.id(), "survival"),
                "a refused change must not have been applied");
    }

    @Test
    void nobodyCanGrantWhatTheyDoNotHoldThemselves(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.createServer("survival");
        UserStore.User bob = account("bob", "");
        account("carol", "");
        panel.grants().grant(bob.id(), "survival", Set.of(Permission.USERS, Permission.CONSOLE_READ));
        panel.login("bob", "another long password");

        HttpResponse<String> response = panel.post("/api/client/servers/survival/users",
                "{\"email\":\"carol\",\"permissions\":[\"control.start\"]}");

        assertEquals(403, response.statusCode(), response.body());
        assertTrue(panel.json(response).getAsJsonArray("errors").get(0).getAsJsonObject()
                .get("detail").getAsString().contains("do not hold"), response.body());
    }

    @Test
    void aSubuserWithTheUsersPermissionCanPassOnWhatTheyHold(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.createServer("survival");
        UserStore.User bob = account("bob", "");
        UserStore.User carol = account("carol", "");
        panel.grants().grant(bob.id(), "survival", Set.of(Permission.USERS, Permission.CONSOLE_READ));
        panel.login("bob", "another long password");

        HttpResponse<String> response = panel.post("/api/client/servers/survival/users",
                "{\"email\":\"carol\",\"permissions\":[\"websocket.connect\"]}");

        assertEquals(200, response.statusCode(), response.body());
        assertEquals(Set.of(Permission.CONSOLE_READ), panel.grants().permissionsFor(carol.id(), "survival"));
    }

    @Test
    void aUserWithoutTheUsersPermissionSeesNothingAndChangesNothing(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.createServer("survival");
        UserStore.User bob = account("bob", "");
        account("carol", "");
        panel.grants().grant(bob.id(), "survival", Set.of(Permission.CONSOLE_READ));
        panel.login("bob", "another long password");

        assertEquals(403, panel.get("/api/client/servers/survival/users").statusCode());
        assertEquals(403, panel.post("/api/client/servers/survival/users",
                "{\"email\":\"carol\",\"permissions\":[\"websocket.connect\"]}").statusCode());
    }

    @Test
    void takingAccessAwayRemovesTheServerFromTheirList(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.createServer("survival");
        UserStore.User bob = account("bob", "");
        panel.grants().grant(bob.id(), "survival", Set.of(Permission.CONSOLE_READ));

        panel.login("bob", "another long password");
        assertEquals(1, panel.json(panel.get("/api/client")).getAsJsonArray("data").size());

        panel.grants().revoke(bob.id(), "survival");
        assertEquals(0, panel.json(panel.get("/api/client")).getAsJsonArray("data").size(),
                "a revoked person must not even see that the server exists");
    }
}