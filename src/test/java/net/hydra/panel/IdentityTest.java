package net.hydra.panel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Set;
import net.hydra.core.InviteStore;
import net.hydra.core.Permission;
import net.hydra.core.UserStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Identity on a panel that does not use email addresses.
 *
 * <p>The identifier is the username, which is unique; an address is an option an operator turns on,
 * and only then does anything ask for one.
 */
class IdentityTest {

    private PanelTestKit panel;

    @AfterEach
    void stop() {
        if (panel != null) {
            panel.close();
            panel = null;
        }
    }

    private PanelTestKit start(Path root, boolean emailEnabled) throws Exception {
        return PanelTestKit.start(root, (instance, directory) -> {
            throw new java.io.IOException("no processes in this test");
        }, new net.hydra.core.SoftwareCatalog(url -> {
            throw new java.io.IOException("the tests have no network");
        }), emailEnabled);
    }

    private HttpResponse<String> register(PanelTestKit panel, String code, String username, String email,
                                          String password) throws Exception {
        panel.get("/sanctum/csrf-cookie");
        return panel.post("/auth/register", "{\"code\":\"" + code + "\",\"username\":\"" + username
                + "\",\"email\":\"" + email + "\",\"password\":\"" + password + "\"}");
    }

    @Test
    void theRegisterPageDoesNotAskForAnAddressUnlessTheOperatorWantsOne(@TempDir Path root) throws Exception {
        panel = start(root, false);

        HttpResponse<String> page = panel.get("/auth/register");

        assertEquals(200, page.statusCode());
        assertFalse(page.body().contains("id=\"email\""), "no email input by default");
        assertTrue(page.body().contains("identified by username") || page.body().contains("no email address"),
                page.body());
    }

    @Test
    void registeringNeedsOnlyACodeAUsernameAndAPassword(@TempDir Path root) throws Exception {
        panel = start(root, false);
        String code = panel.invites().create("owner", 1, Duration.ofDays(1), java.util.List.of(), Set.of()).code();

        HttpResponse<String> response = register(panel, code, "carol", "", "a good long password");

        assertEquals(200, response.statusCode(), response.body());
        UserStore.User carol = panel.users().byUsername("carol").orElseThrow();
        assertEquals("", carol.email(), "nothing was asked for, so nothing is stored");
        panel.login("carol", "a good long password");
        assertEquals(200, panel.get("/api/client").statusCode());
    }

    @Test
    void sendingAnAddressToAPanelThatDoesNotUseThemIsRefusedRatherThanIgnored(@TempDir Path root) throws Exception {
        panel = start(root, false);
        String code = panel.invites().create("owner", 1, Duration.ofDays(1), java.util.List.of(), Set.of()).code();

        HttpResponse<String> response = register(panel, code, "carol", "carol@example.com", "a good long password");

        assertEquals(422, response.statusCode(), response.body());
        assertTrue(panel.json(response).getAsJsonArray("errors").get(0).getAsJsonObject().get("detail")
                .getAsString().contains("username"), response.body());
        assertTrue(panel.users().byUsername("carol").isEmpty(), "and no account was created");
    }

    @Test
    void aUsernameCannotBeTakenTwiceHoweverItIsWritten(@TempDir Path root) throws Exception {
        panel = start(root, false);
        String code = panel.invites().create("owner", 1, Duration.ofDays(1), java.util.List.of(), Set.of()).code();
        register(panel, code, "carol", "", "a good long password");
        String second = panel.invites().create("owner", 1, Duration.ofDays(1), java.util.List.of(), Set.of()).code();

        HttpResponse<String> refused = register(panel, second, "CaRoL", "", "another long password");

        assertEquals(422, refused.statusCode(), refused.body());
        assertEquals(1, panel.users().all().stream().filter(user -> user.username().equals("carol")).count());
        assertTrue(panel.users().verifyCredentials("CAROL", "a good long password"),
                "and the name still belongs to the person who took it");
    }

    @Test
    void anAddressIsOnlyEverAnAlternativeWhenEmailIsEnabled(@TempDir Path root) throws Exception {
        panel = start(root, true);
        UserStore.User owner = panel.users().byUsername("operator").orElseThrow();
        panel.users().updateEmail(owner.id(), "operator@example.com");

        panel.get("/sanctum/csrf-cookie");
        HttpResponse<String> byEmail = panel.post("/auth/login",
                "{\"user\":\"operator@example.com\",\"password\":\"a password from the config\"}");
        HttpResponse<String> byName = panel.post("/auth/login",
                "{\"user\":\"operator\",\"password\":\"a password from the config\"}");

        assertEquals(200, byEmail.statusCode(), byEmail.body());
        assertEquals(200, byName.statusCode(), byName.body());
    }

    @Test
    void signingInWithAnAddressIsRefusedWhileEmailIsOff(@TempDir Path root) throws Exception {
        panel = start(root, false);
        String code = panel.invites().create("owner", 1, Duration.ofDays(1), java.util.List.of(), Set.of()).code();
        register(panel, code, "carol", "", "a good long password");

        panel.get("/sanctum/csrf-cookie");
        HttpResponse<String> response = panel.post("/auth/login",
                "{\"user\":\"carol@example.com\",\"password\":\"a good long password\"}");

        assertEquals(422, response.statusCode(), response.body());
    }

    @Test
    void withEmailEnabledThePageAsksForOneAndTheAccountKeepsIt(@TempDir Path root) throws Exception {
        panel = start(root, true);

        assertTrue(panel.get("/auth/register").body().contains("id=\"email\""),
                "with email on, registration asks for one");
        String code = panel.invites().create("owner", 1, Duration.ofDays(1), java.util.List.of(), Set.of()).code();
        assertEquals(200, register(panel, code, "carol", "carol@example.com", "a good long password").statusCode());

        assertEquals("carol@example.com", panel.users().byUsername("carol").orElseThrow().email());
    }

    @Test
    void thePasswordCanBeChangedFromTheAccountScreenAndTheOldOneStopsWorking(@TempDir Path root) throws Exception {
        panel = start(root, false);
        panel.loginAsOwner();

        HttpResponse<String> wrongCurrent = panel.put("/api/client/account/password",
                "{\"current_password\":\"not it\",\"password\":\"a new long password\","
                        + "\"password_confirmation\":\"a new long password\"}");
        assertEquals(422, wrongCurrent.statusCode(), wrongCurrent.body());

        HttpResponse<String> mismatched = panel.put("/api/client/account/password",
                "{\"current_password\":\"a password from the config\",\"password\":\"a new long password\","
                        + "\"password_confirmation\":\"something else\"}");
        assertEquals(422, mismatched.statusCode(), mismatched.body());

        HttpResponse<String> changed = panel.put("/api/client/account/password",
                "{\"current_password\":\"a password from the config\",\"password\":\"a new long password\","
                        + "\"password_confirmation\":\"a new long password\"}");
        assertEquals(204, changed.statusCode(), changed.body());

        assertFalse(panel.users().verifyCredentials("operator", "a password from the config"));
        assertTrue(panel.users().verifyCredentials("operator", "a new long password"));
    }

    @Test
    void changingTheAddressIsRefusedWhileEmailIsOff(@TempDir Path root) throws Exception {
        panel = start(root, false);
        panel.loginAsOwner();

        HttpResponse<String> response = panel.put("/api/client/account/email",
                "{\"email\":\"someone@example.com\",\"password\":\"a password from the config\"}");

        assertEquals(422, response.statusCode(), response.body());
        assertTrue(panel.json(response).getAsJsonArray("errors").get(0).getAsJsonObject().get("detail")
                .getAsString().contains("does not use email"), response.body());
    }

    @Test
    void aSubuserIsHandedAServerByUsernameWhenThereAreNoAddresses(@TempDir Path root) throws Exception {
        panel = start(root, false);
        panel.createServer("survival");
        UserStore.User bob = panel.users().create("bob", "another long password", UserStore.Role.USER);
        panel.loginAsOwner();

        HttpResponse<String> granted = panel.post("/api/client/servers/survival/users",
                "{\"email\":\"bob\",\"permissions\":[\"websocket.connect\"]}");

        assertEquals(200, granted.statusCode(), granted.body());
        assertEquals(Set.of(Permission.CONSOLE_READ), panel.grants().permissionsFor(bob.id(), "survival"));
        assertTrue(panel.json(granted).getAsJsonObject("attributes").get("username").getAsString()
                .equals("bob"));
    }

    @Test
    void theRegistrationPageStillWorksWithEmailEnabledAndNoCode(@TempDir Path root) throws Exception {
        panel = start(root, true);
        String code = panel.invites().create("owner", 1, Duration.ofDays(1), java.util.List.of(), Set.of()).code();

        HttpResponse<String> page = panel.get("/auth/register?invite=" + code);

        assertEquals(200, page.statusCode());
        assertTrue(page.body().contains(code), "the link still carries the code");
    }
}