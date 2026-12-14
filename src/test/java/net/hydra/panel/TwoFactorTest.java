package net.hydra.panel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import net.hydra.core.Totp;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Two-factor authentication end to end: the setup screen, the code from an app, the sign-in that is not
 * finished until the code arrives, and the recovery codes for a phone that is lost.
 *
 * <p>The codes here are computed with the same RFC 6238 implementation the panel uses, from the secret the
 * setup screen just handed out - which is exactly what an authenticator app does with that secret.
 */
class TwoFactorTest {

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

    /** A code an authenticator app would show right now. */
    private static String currentCode(String base32Secret) {
        return Totp.code(Totp.fromBase32(base32Secret), System.currentTimeMillis() / 1000L);
    }

    /** Turns two-factor on for the signed-in owner and returns the recovery codes. */
    private List<String> enable() throws Exception {
        panel.get("/sanctum/csrf-cookie");
        JsonObject setup = panel.json(panel.get("/api/client/account/two-factor")).getAsJsonObject("data");
        String secret = setup.get("secret").getAsString();
        HttpResponse<String> enabled = panel.post("/api/client/account/two-factor",
                "{\"code\":\"" + currentCode(secret) + "\",\"password\":\"" + PanelTestKit.PASSWORD + "\"}");
        assertEquals(200, enabled.statusCode(), enabled.body());
        JsonArray tokens = panel.json(enabled).getAsJsonObject("attributes").getAsJsonArray("tokens");
        List<String> codes = new ArrayList<>();
        tokens.forEach(token -> codes.add(token.getAsString()));
        return codes;
    }

    private HttpResponse<String> signIn() throws Exception {
        panel.get("/sanctum/csrf-cookie");
        return panel.post("/auth/login",
                "{\"user\":\"" + PanelTestKit.OWNER + "\",\"password\":\"" + PanelTestKit.PASSWORD + "\"}");
    }

    @Test
    void theSetupScreenHandsOutAScannableCodeAndTheSecretInText(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.loginAsOwner();

        JsonObject data = panel.json(panel.get("/api/client/account/two-factor")).getAsJsonObject("data");

        assertTrue(data.get("image_url_data").getAsString().startsWith("data:image/png;base64,"),
                "the account screen draws this straight into an <img>");
        String secret = data.get("secret").getAsString();
        assertTrue(secret.length() >= 26, "a 160-bit secret in base32: " + secret);
        assertFalse(secret.contains("="), "apps dislike padding");
    }

    @Test
    void aSecondSetupScreenOffersADifferentSecret(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.loginAsOwner();

        String first = panel.json(panel.get("/api/client/account/two-factor")).getAsJsonObject("data")
                .get("secret").getAsString();
        String second = panel.json(panel.get("/api/client/account/two-factor")).getAsJsonObject("data")
                .get("secret").getAsString();

        assertNotEquals(first, second, "a secret that is reused is a secret that was leaked");
    }

    @Test
    void enablingNeedsTheCodeFromTheAppAndThePassword(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.loginAsOwner();
        panel.get("/sanctum/csrf-cookie");
        String secret = panel.json(panel.get("/api/client/account/two-factor")).getAsJsonObject("data")
                .get("secret").getAsString();

        HttpResponse<String> wrongPassword = panel.post("/api/client/account/two-factor",
                "{\"code\":\"" + currentCode(secret) + "\",\"password\":\"not the password\"}");
        assertEquals(422, wrongPassword.statusCode(), wrongPassword.body());

        HttpResponse<String> wrongCode = panel.post("/api/client/account/two-factor",
                "{\"code\":\"000000\",\"password\":\"" + PanelTestKit.PASSWORD + "\"}");
        assertEquals(422, wrongCode.statusCode(), wrongCode.body());

        HttpResponse<String> accepted = panel.post("/api/client/account/two-factor",
                "{\"code\":\"" + currentCode(secret) + "\",\"password\":\"" + PanelTestKit.PASSWORD + "\"}");
        assertEquals(200, accepted.statusCode(), accepted.body());
        assertFalse(panel.users().byUsername(PanelTestKit.OWNER).orElseThrow().twoFactorSecret().isEmpty(),
                "the confirmed secret is kept, encrypted");
    }

    @Test
    void theSecretIsNotStoredInTheClear(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.loginAsOwner();
        panel.get("/sanctum/csrf-cookie");
        String secret = panel.json(panel.get("/api/client/account/two-factor")).getAsJsonObject("data")
                .get("secret").getAsString();
        panel.post("/api/client/account/two-factor",
                "{\"code\":\"" + currentCode(secret) + "\",\"password\":\"" + PanelTestKit.PASSWORD + "\"}");

        String stored = java.nio.file.Files.readString(root.resolve("runtime/users.json"));

        assertFalse(stored.contains(secret), "anyone who reads the users file must not be able to make codes");
    }

    @Test
    void signingInStopsAtTheCheckpointOnceTwoFactorIsOn(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.loginAsOwner();
        enable();
        panel.logout();

        HttpResponse<String> answer = signIn();

        assertEquals(200, answer.statusCode(), answer.body());
        JsonObject data = panel.json(answer).getAsJsonObject("data");
        assertFalse(data.get("complete").getAsBoolean(), "the password alone is not a sign-in any more");
        assertTrue(data.get("confirmation_token").getAsString().length() > 10, "there is a token to continue with");
        assertTrue(panel.cookieValue("pterodactyl_session").isBlank(),
                "and no session was handed out before the second factor");
    }

    @Test
    void theCheckpointAcceptsTheCodeAndThenTheSessionExists(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.loginAsOwner();
        enable();
        panel.logout();
        String confirmation = panel.json(signIn()).getAsJsonObject("data").get("confirmation_token").getAsString();
        // The account's own secret, read the way an authenticator app would have it.
        String stored = panel.twoFactorSecretOf(PanelTestKit.OWNER);

        panel.get("/sanctum/csrf-cookie");
        HttpResponse<String> answer = panel.post("/auth/login/checkpoint",
                "{\"confirmation_token\":\"" + confirmation + "\",\"authentication_code\":\""
                        + currentCode(stored) + "\"}");

        assertEquals(200, answer.statusCode(), answer.body());
        assertTrue(panel.json(answer).getAsJsonObject("data").get("complete").getAsBoolean());
        assertEquals(200, panel.get("/api/client").statusCode(), "the session works");
    }

    @Test
    void aWrongCodeAtTheCheckpointLeavesTheSignInUnfinished(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.loginAsOwner();
        enable();
        panel.logout();
        String confirmation = panel.json(signIn()).getAsJsonObject("data").get("confirmation_token").getAsString();

        panel.get("/sanctum/csrf-cookie");
        HttpResponse<String> answer = panel.post("/auth/login/checkpoint",
                "{\"confirmation_token\":\"" + confirmation + "\",\"authentication_code\":\"123456\"}");

        assertEquals(422, answer.statusCode(), answer.body());
        assertTrue(panel.json(answer).getAsJsonArray("errors").get(0).getAsJsonObject().get("code").getAsString()
                .contains("TwoFactor"), answer.body());
        assertTrue(panel.cookieValue("pterodactyl_session").isBlank());
    }

    @Test
    void aConfirmationTokenIsNotASession(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.loginAsOwner();
        enable();
        panel.logout();
        String confirmation = panel.json(signIn()).getAsJsonObject("data").get("confirmation_token").getAsString();

        // Present the confirmation token as if it were a session cookie.
        assertEquals(401, panel.getWithSession(confirmation, "/api/client").statusCode(),
                "a token that only says 'the password was right' must not open the panel");
    }

    @Test
    void aRecoveryCodeSignsSomeoneInExactlyOnce(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.loginAsOwner();
        List<String> recovery = enable();
        panel.logout();
        String confirmation = panel.json(signIn()).getAsJsonObject("data").get("confirmation_token").getAsString();

        panel.get("/sanctum/csrf-cookie");
        HttpResponse<String> withCode = panel.post("/auth/login/checkpoint",
                "{\"confirmation_token\":\"" + confirmation + "\",\"authentication_code\":\"\","
                        + "\"recovery_token\":\"" + recovery.get(0) + "\"}");

        assertEquals(200, withCode.statusCode(), withCode.body());
        assertTrue(panel.cookieValue("pterodactyl_session").length() > 10, "that sign-in worked");

        panel.logout();
        String next = panel.json(signIn()).getAsJsonObject("data").get("confirmation_token").getAsString();
        panel.get("/sanctum/csrf-cookie");
        HttpResponse<String> again = panel.post("/auth/login/checkpoint",
                "{\"confirmation_token\":\"" + next + "\",\"authentication_code\":\"\","
                        + "\"recovery_token\":\"" + recovery.get(0) + "\"}");

        assertEquals(422, again.statusCode(), "a code that was spent is spent");
    }

    @Test
    void signingInIsOneStepAgainAfterTurningTwoFactorOff(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.loginAsOwner();
        enable();
        panel.get("/sanctum/csrf-cookie");

        HttpResponse<String> refused = panel.post("/api/client/account/two-factor/disable",
                "{\"password\":\"not the password\"}");
        assertEquals(422, refused.statusCode(), refused.body());

        HttpResponse<String> disabled = panel.post("/api/client/account/two-factor/disable",
                "{\"password\":\"" + PanelTestKit.PASSWORD + "\"}");
        assertEquals(204, disabled.statusCode(), disabled.body());
        panel.logout();

        JsonObject data = panel.json(signIn()).getAsJsonObject("data");

        assertTrue(data.get("complete").getAsBoolean(), "one step again");
        assertTrue(panel.cookieValue("pterodactyl_session").length() > 10);
    }

    @Test
    void anAccountWithoutTwoFactorSignsInInOneStep(@TempDir Path root) throws Exception {
        panel = start(root);

        JsonObject data = panel.json(signIn()).getAsJsonObject("data");

        assertTrue(data.get("complete").getAsBoolean());
        assertFalse(data.has("confirmation_token") && !data.get("confirmation_token").isJsonNull(),
                "nothing to confirm");
    }
}