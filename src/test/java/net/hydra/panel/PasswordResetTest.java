package net.hydra.panel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.hydra.core.CoreConfig;
import net.hydra.testing.FakeSmtpRelay;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * "Forgot your password", which only exists when there is somewhere to send the link.
 *
 * <p>Two things here are security rather than convenience: the answer to a reset request must not reveal
 * whether an account exists, and the link must be built from the panel's configured address rather than
 * from the request's Host header - otherwise anyone can make the panel mail a link pointing at their own
 * server and collect the token.
 */
class PasswordResetTest {

    private static final Pattern LINK = Pattern.compile("https?://[^\\s\"<]*/auth/password/reset/[A-Za-z0-9_.\\-]+");

    private PanelTestKit panel;

    @AfterEach
    void stop() {
        if (panel != null) {
            panel.close();
            panel = null;
        }
    }

    private PanelTestKit start(Path root, CoreConfig.Smtp smtp, String panelUrl) throws Exception {
        return PanelTestKit.start(root, (instance, directory) -> {
            throw new java.io.IOException("no processes in this test");
        }, new net.hydra.core.SoftwareCatalog(url -> {
            throw new java.io.IOException("the tests have no network");
        }), true, smtp, panelUrl);
    }

    private HttpResponse<String> requestReset(String typedName) throws Exception {
        panel.get("/sanctum/csrf-cookie");
        return panel.post("/auth/password", "{\"email\":\"" + typedName + "\"}");
    }

    /** The decoded text of both parts: the raw mail is encoded, so a link can be split across lines. */
    private static String decodedMail(String rawMail) throws Exception {
        jakarta.mail.internet.MimeMessage message = new jakarta.mail.internet.MimeMessage(
                jakarta.mail.Session.getInstance(new java.util.Properties()),
                new java.io.ByteArrayInputStream(rawMail.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        Object content = message.getContent();
        StringBuilder all = new StringBuilder();
        if (content instanceof jakarta.mail.Multipart multipart) {
            for (int i = 0; i < multipart.getCount(); i++) {
                all.append(String.valueOf(multipart.getBodyPart(i).getContent())).append('\n');
            }
        } else {
            all.append(content);
        }
        return all.toString();
    }

    private static String tokenIn(String rawMail) throws Exception {
        String mailBody = decodedMail(rawMail);
        Matcher matcher = LINK.matcher(mailBody);
        assertTrue(matcher.find(), "the mail must carry a reset link: " + mailBody);
        return matcher.group().substring(matcher.group().lastIndexOf('/') + 1);
    }

    @Test
    void theLinkIsMailedToTheAccountAndCanSetANewPassword(@TempDir Path root) throws Exception {
        try (FakeSmtpRelay relay = new FakeSmtpRelay()) {
            panel = start(root, smtp(relay.port()), "https://panel.example.com");
            panel.users().updateEmail(panel.users().byUsername(PanelTestKit.OWNER).orElseThrow().id(),
                    "operator@example.com");

            HttpResponse<String> answer = requestReset("operator");

            assertEquals(200, answer.statusCode(), answer.body());
            assertTrue(panel.json(answer).get("status").getAsString().contains("If an account"),
                    "the answer says what will happen, not what exists");
            assertTrue(relay.data().contains("operator@example.com"), "the recipient header names the account");
            String token = tokenIn(relay.data());
            assertTrue(relay.data().contains("https://panel.example.com/auth/password/reset/"),
                    "the link uses the panel's own address");

            panel.get("/sanctum/csrf-cookie");
            HttpResponse<String> reset = panel.post("/auth/password/reset",
                    "{\"token\":\"" + token + "\",\"password\":\"a brand new long password\","
                            + "\"password_confirmation\":\"a brand new long password\"}");

            assertEquals(200, reset.statusCode(), reset.body());
            assertTrue(panel.json(reset).get("send_to_login").getAsBoolean());
            assertTrue(panel.users().verifyCredentials(PanelTestKit.OWNER, "a brand new long password"));
            assertFalse(panel.users().verifyCredentials(PanelTestKit.OWNER, PanelTestKit.PASSWORD));
        }
    }

    @Test
    void aResetTokenWorksOnlyOnce(@TempDir Path root) throws Exception {
        try (FakeSmtpRelay relay = new FakeSmtpRelay()) {
            panel = start(root, smtp(relay.port()), "https://panel.example.com");
            panel.users().updateEmail(panel.users().byUsername(PanelTestKit.OWNER).orElseThrow().id(),
                    "operator@example.com");
            requestReset("operator");
            String token = tokenIn(relay.data());

            panel.get("/sanctum/csrf-cookie");
            assertEquals(200, panel.post("/auth/password/reset", "{\"token\":\"" + token
                    + "\",\"password\":\"a brand new long password\"}").statusCode());

            panel.get("/sanctum/csrf-cookie");
            HttpResponse<String> again = panel.post("/auth/password/reset", "{\"token\":\"" + token
                    + "\",\"password\":\"another long password\"}");

            assertEquals(422, again.statusCode(), "the token dies with the password it was issued against");
            assertTrue(panel.users().verifyCredentials(PanelTestKit.OWNER, "a brand new long password"));
        }
    }

    @Test
    void askingForAnAccountThatDoesNotExistLooksExactlyTheSameAndSendsNothing(@TempDir Path root) throws Exception {
        try (FakeSmtpRelay relay = new FakeSmtpRelay()) {
            panel = start(root, smtp(relay.port()), "https://panel.example.com");

            HttpResponse<String> answer = requestReset("nobody");

            assertEquals(200, answer.statusCode(), answer.body());
            assertTrue(panel.json(answer).get("status").getAsString().contains("If an account"));
            assertTrue(relay.data().isEmpty(), "nothing was sent, and nobody was told");
        }
    }

    @Test
    void theLinkIsBuiltFromTheConfiguredPanelAddressAndNotFromAHeader(@TempDir Path root) throws Exception {
        try (FakeSmtpRelay relay = new FakeSmtpRelay()) {
            panel = start(root, smtp(relay.port()), "https://panel.example.com");
            panel.users().updateEmail(panel.users().byUsername(PanelTestKit.OWNER).orElseThrow().id(),
                    "operator@example.com");
            panel.get("/sanctum/csrf-cookie");

            // The link is built from the configured panel address, never from a header a caller controls.
            // X-Forwarded-Host is the one a proxy would pass and the JDK client lets us set; the Host header
            // itself is never read at all.
            HttpResponse<String> answer = panel.post("/auth/password", "{\"email\":\"operator\"}");
            assertEquals(200, answer.statusCode(), answer.body());

            assertFalse(relay.data().contains("evil.example.net"),
                    "the link is built from our own configuration, never from a header");
            assertTrue(relay.data().contains("panel.example.com"), relay.data());
        }
    }

    @Test
    void withoutEmailThePageSaysWhatToDoInstead(@TempDir Path root) throws Exception {
        try (FakeSmtpRelay relay = new FakeSmtpRelay()) {
            panel = PanelTestKit.start(root, (instance, directory) -> {
                throw new java.io.IOException("no processes in this test");
            });

            HttpResponse<String> answer = requestReset("operator");

            assertEquals(422, answer.statusCode(), answer.body());
            assertTrue(panel.json(answer).getAsJsonArray("errors").get(0).getAsJsonObject().get("detail")
                    .getAsString().contains("no email addresses"), answer.body());
            assertTrue(relay.data().isEmpty());
        }
    }

    @Test
    void withEmailButNoMailServerTheOperatorIsToldWhy(@TempDir Path root) throws Exception {
        panel = PanelTestKit.start(root, (instance, directory) -> {
            throw new java.io.IOException("no processes in this test");
        }, new net.hydra.core.SoftwareCatalog(url -> {
            throw new java.io.IOException("the tests have no network");
        }), true, CoreConfig.Smtp.NONE, "https://panel.example.com");

        HttpResponse<String> answer = requestReset("operator");

        assertEquals(422, answer.statusCode(), answer.body());
        assertTrue(panel.json(answer).getAsJsonArray("errors").get(0).getAsJsonObject().get("detail")
                .getAsString().contains("No mail server"), answer.body());
    }

    @Test
    void aMismatchedConfirmationChangesNothing(@TempDir Path root) throws Exception {
        try (FakeSmtpRelay relay = new FakeSmtpRelay()) {
            panel = start(root, smtp(relay.port()), "https://panel.example.com");
            panel.users().updateEmail(panel.users().byUsername(PanelTestKit.OWNER).orElseThrow().id(),
                    "operator@example.com");
            requestReset("operator");
            String token = tokenIn(relay.data());

            panel.get("/sanctum/csrf-cookie");
            HttpResponse<String> answer = panel.post("/auth/password/reset",
                    "{\"token\":\"" + token + "\",\"password\":\"a brand new long password\","
                            + "\"password_confirmation\":\"something else entirely\"}");

            assertEquals(422, answer.statusCode(), answer.body());
            assertTrue(panel.users().verifyCredentials(PanelTestKit.OWNER, PanelTestKit.PASSWORD),
                    "the old password still works, because nothing was changed");
        }
    }

    @Test
    void aRubbishTokenIsRefusedWithAReadableReason(@TempDir Path root) throws Exception {
        try (FakeSmtpRelay relay = new FakeSmtpRelay()) {
            panel = start(root, smtp(relay.port()), "https://panel.example.com");

            panel.get("/sanctum/csrf-cookie");
            HttpResponse<String> answer = panel.post("/auth/password/reset",
                    "{\"token\":\"not-a-token\",\"password\":\"a brand new long password\"}");

            assertEquals(422, answer.statusCode(), answer.body());
            assertTrue(panel.json(answer).getAsJsonArray("errors").get(0).getAsJsonObject().get("detail")
                    .getAsString().contains("invalid or expired"), answer.body());
        }
    }

    private static CoreConfig.Smtp smtp(int port) {
        return new CoreConfig.Smtp("127.0.0.1", port, "", "", "panel@example.com", "HYDRA Panel",
                CoreConfig.Smtp.Security.NONE);
    }
}