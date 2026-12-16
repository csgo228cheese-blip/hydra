package net.hydra.panel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import net.hydra.core.InviteStore;
import net.hydra.core.Permission;
import net.hydra.core.UserStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Registration by invitation. Two things have to hold: nobody gets in without a code the owner
 * issued, and a code that carries access hands exactly that access over.
 */
class RegistrationTest {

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

    private HttpResponse<String> register(PanelTestKit panel, String code, String username, String password)
            throws Exception {
        panel.get("/sanctum/csrf-cookie");
        return panel.post("/auth/register", "{\"code\":\"" + code + "\",\"username\":\"" + username
                + "\",\"email\":\"\",\"password\":\"" + password + "\"}");
    }

    @Test
    void theInvitationPageOffersTheCodeAndTheAccountItWillCreate(@TempDir Path root) throws Exception {
        panel = start(root);

        HttpResponse<String> response = panel.get("/auth/register?invite=abcdefghijkmnpqrstuv");

        assertEquals(200, response.statusCode());
        assertTrue(response.body().contains("Invitation code"), response.body());
        assertTrue(response.body().contains("value=\"abcdefghijkmnpqrstuv\""), "the link pre-fills the code");
        assertTrue(response.body().contains("/auth/login"), "and offers a way back to sign-in");
    }

    @Test
    void aCodeTheOwnerIssuedLetsSomebodyRegister(@TempDir Path root) throws Exception {
        panel = start(root);
        InviteStore.Invite invite = panel.invites().create("owner", 1, Duration.ofDays(1), List.of(), Set.of());

        HttpResponse<String> response = register(panel, invite.code(), "carol", "a good long password");

        assertEquals(200, response.statusCode(), response.body());
        assertEquals("/", panel.json(response).get("redirect").getAsString());
        UserStore.User carol = panel.users().byUsername("carol").orElseThrow();
        assertEquals("", carol.email(), "no address was asked for, so none is stored");
        assertTrue(panel.users().verifyCredentials("carol", "a good long password"));
        assertTrue(panel.accountsLoggedIn(), "registering signs the person in");
    }

    @Test
    void aCodeCarriesTheAccessItWasIssuedWith(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.createServer("lobby");
        panel.createServer("survival");
        InviteStore.Invite invite = panel.invites().create("owner", 1, Duration.ofDays(1), List.of("lobby"),
                Set.of(Permission.CONSOLE_READ, Permission.POWER));

        register(panel, invite.code(), "carol", "a good long password");

        UserStore.User carol = panel.users().byUsername("carol").orElseThrow();
        assertEquals(Set.of(Permission.CONSOLE_READ, Permission.POWER),
                panel.grants().permissionsFor(carol.id(), "lobby"));
        assertEquals(Set.of(), panel.grants().permissionsFor(carol.id(), "survival"),
                "a code must not hand over servers it does not name");
        JsonObject servers = panel.json(panel.get("/api/client"));
        assertEquals(1, servers.getAsJsonArray("data").size());
        assertEquals("lobby", servers.getAsJsonArray("data").get(0).getAsJsonObject()
                .getAsJsonObject("attributes").get("identifier").getAsString());
    }

    @Test
    void registerWithoutTheCodeIsRefused(@TempDir Path root) throws Exception {
        panel = start(root);

        HttpResponse<String> response = register(panel, "", "carol", "a good long password");

        assertEquals(422, response.statusCode(), response.body());
        assertEquals(InviteStore.UNUSABLE, panel.json(response).getAsJsonArray("errors").get(0)
                .getAsJsonObject().get("detail").getAsString());
        assertTrue(panel.users().byUsername("carol").isEmpty());
    }

    @Test
    void aCodeThatWasRevokedOrAlreadyUsedIsRefusedTheSameWay(@TempDir Path root) throws Exception {
        panel = start(root);
        InviteStore.Invite revoked = panel.invites().create("owner", 1, Duration.ofDays(1), List.of(), Set.of());
        panel.invites().revoke(revoked.code());
        InviteStore.Invite once = panel.invites().create("owner", 1, Duration.ofDays(1), List.of(), Set.of());
        register(panel, once.code(), "first", "a good long password");

        HttpResponse<String> reused = register(panel, once.code(), "second", "a good long password");
        HttpResponse<String> notThere = register(panel, revoked.code(), "third", "a good long password");

        assertEquals(422, reused.statusCode());
        assertEquals(422, notThere.statusCode());
        assertEquals(InviteStore.UNUSABLE, panel.json(reused).getAsJsonArray("errors").get(0)
                .getAsJsonObject().get("detail").getAsString());
        assertEquals(InviteStore.UNUSABLE, panel.json(notThere).getAsJsonArray("errors").get(0)
                .getAsJsonObject().get("detail").getAsString(),
                "the two refusals must be indistinguishable");
        assertTrue(panel.users().byUsername("second").isEmpty());
        assertTrue(panel.users().byUsername("third").isEmpty());
    }

    @Test
    void aRefusedRegistrationDoesNotBurnTheInvitation(@TempDir Path root) throws Exception {
        panel = start(root);
        InviteStore.Invite invite = panel.invites().create("owner", 1, Duration.ofDays(1), List.of(), Set.of());

        HttpResponse<String> tooShort = register(panel, invite.code(), "carol", "short");
        assertEquals(422, tooShort.statusCode(), tooShort.body());
        assertEquals(0, panel.invites().byCode(invite.code()).orElseThrow().uses(),
                "a mistyped password must not cost the owner a new code");

        assertEquals(200, register(panel, invite.code(), "carol", "a good long password").statusCode());
    }

    @Test
    void aDuplicateNameIsRefusedAndNoAccountIsCreated(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.users().create("carol", "another long password", UserStore.Role.USER);
        InviteStore.Invite invite = panel.invites().create("owner", 1, Duration.ofDays(1), List.of(), Set.of());

        HttpResponse<String> response = register(panel, invite.code(), "carol", "a good long password");

        assertEquals(422, response.statusCode(), response.body());
        assertEquals(1, panel.users().all().stream().filter(user -> user.username().equals("carol")).count(),
                "the name still belongs to one account: "
                        + panel.users().all().stream().map(UserStore.User::username).toList());
    }

    @Test
    void somebodyWhoRegisteredCanSignInAfterwards(@TempDir Path root) throws Exception {
        panel = start(root);
        InviteStore.Invite invite = panel.invites().create("owner", 1, Duration.ofDays(1), List.of(), Set.of());
        register(panel, invite.code(), "carol", "a good long password");

        panel.login("carol", "a good long password");

        assertEquals(200, panel.get("/api/client").statusCode());
    }

    @Test
    void registrationWithoutTheCsrfTokenIsRefused(@TempDir Path root) throws Exception {
        panel = start(root);
        InviteStore.Invite invite = panel.invites().create("owner", 1, Duration.ofDays(1), List.of(), Set.of());

        HttpResponse<String> response = panel.sendWithoutCsrf("/auth/register",
                "{\"code\":\"" + invite.code() + "\",\"username\":\"carol\",\"email\":\"\","
                        + "\"password\":\"a good long password\"}");

        assertEquals(419, response.statusCode(), response.body());
        assertFalse(panel.users().byUsername("carol").isPresent());
    }

    /**
     * Withdrawing an invitation says what actually happened.
     *
     * <p>A code that was never handed out, and one that was already withdrawn, are not a successful withdrawal:
     * the interface used to report a click as done when nothing had changed.
     */
    @Test
    void withdrawingAnInvitationSaysWhatActuallyHappened(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.loginAsOwner();

        HttpResponse<String> unknown = panel.delete("/api/client/invites?code=NOSUCHCODE");
        assertEquals(404, unknown.statusCode(), unknown.body());

        HttpResponse<String> created = panel.post("/api/client/invites", "{\"max_uses\": 1, \"expires_in_days\": 1}");
        assertEquals(201, created.statusCode(), created.body());
        String code = panel.json(created).getAsJsonObject("attributes").get("code").getAsString();

        assertEquals(204, panel.delete("/api/client/invites?code=" + code).statusCode());
        HttpResponse<String> again = panel.delete("/api/client/invites?code=" + code);
        assertEquals(409, again.statusCode(), again.body());
    }
}