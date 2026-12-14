package net.hydra.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import jakarta.mail.Message;
import jakarta.mail.Multipart;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Properties;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiConsumer;
import org.junit.jupiter.api.Test;

/**
 * The mail path, over a real socket conversation with a fake relay.
 *
 * <p>What matters is not that a library was called: it is that the credentials are presented, that the
 * recipient is the one we meant, and that what arrives is a message a mail client can parse with both
 * parts intact. So the fake relay captures the DATA verbatim and the test parses it back with the same
 * library a client would use.
 */
class SmtpMailerTest {

    private static CoreConfig.Smtp settings(int port, boolean withCredentials) {
        return new CoreConfig.Smtp("127.0.0.1", port, withCredentials ? "hydra" : "", withCredentials ? "hunter2" : "",
                "panel@example.com", "HYDRA Panel", CoreConfig.Smtp.Security.NONE);
    }

    /** Reads what arrived back the way a mail client would. */
    private static MimeMessage parse(String raw) throws Exception {
        return new MimeMessage(Session.getInstance(new Properties()),
                new ByteArrayInputStream(raw.getBytes(StandardCharsets.UTF_8)));
    }

    private static void parts(MimeMessage message, BiConsumer<String, String> htmlAndText) throws Exception {
        Object content = message.getContent();
        String text = "";
        String html = "";
        if (content instanceof Multipart multipart) {
            for (int i = 0; i < multipart.getCount(); i++) {
                jakarta.mail.BodyPart part = multipart.getBodyPart(i);
                if (part.isMimeType("text/html")) {
                    html = String.valueOf(part.getContent());
                } else if (part.isMimeType("text/plain")) {
                    text = String.valueOf(part.getContent());
                }
            }
        }
        htmlAndText.accept(html, text);
    }

    @Test
    void aMessageArrivesWithBothPartsAndTheRightRecipient() throws Exception {
        try (net.hydra.testing.FakeSmtpRelay relay = new net.hydra.testing.FakeSmtpRelay()) {
            EmailTemplates.Message message = EmailTemplates.passwordReset("operator",
                    "https://panel.example.com/auth/password/reset/tok123", 30);

            new SmtpMailer(settings(relay.port(), false)).send("operator@example.com", message);

            assertEquals("operator@example.com", relay.recipient(), "it must go to the person who asked");
            MimeMessage parsed = parse(relay.data());
            assertEquals(message.subject(), parsed.getSubject());
            parts(parsed, (html, text) -> {
                assertTrue(html.contains("https://panel.example.com/auth/password/reset/tok123"),
                        "the button has to carry the link");
                assertTrue(html.contains("text/html") || html.contains("Reset your password"), html);
                assertTrue(text.contains("https://panel.example.com/auth/password/reset/tok123"),
                        "a client that shows only text still has to be usable");
            });
        }
    }

    @Test
    void theCredentialsArePresentedWhenTheRelayWantsThem() throws Exception {
        try (net.hydra.testing.FakeSmtpRelay relay = new net.hydra.testing.FakeSmtpRelay()) {
            new SmtpMailer(settings(relay.port(), true)).send("operator@example.com",
                    new EmailTemplates.Message("subject", "<p>html</p>", "text"));

            assertEquals("hydra", relay.offeredUsername());
        }
    }

    @Test
    void aMessageWithoutARecipientIsRefusedBeforeAnyConnection() throws Exception {
        try (net.hydra.testing.FakeSmtpRelay relay = new net.hydra.testing.FakeSmtpRelay()) {
            SmtpMailer mailer = new SmtpMailer(settings(relay.port(), false));

            assertThrows(IOException.class,
                    () -> mailer.send("", new EmailTemplates.Message("s", "h", "t")));
        }
    }

    @Test
    void aRelayThatIsNotThereIsReportedInsteadOfSwallowed() throws Exception {
        // Port 1 on loopback: nothing is listening, and nothing should hang waiting for it.
        SmtpMailer mailer = new SmtpMailer(new CoreConfig.Smtp("127.0.0.1", 1, "", "", "panel@example.com",
                "HYDRA", CoreConfig.Smtp.Security.NONE));

        IOException error = assertThrows(IOException.class,
                () -> mailer.send("operator@example.com", new EmailTemplates.Message("s", "h", "t")));

        assertTrue(error.getMessage().contains("could not be sent"), error.getMessage());
    }

    @Test
    void settingsThatCannotSendAreRefusedUpFront() {
        assertThrows(IllegalArgumentException.class, () -> new SmtpMailer(CoreConfig.Smtp.NONE));
        assertThrows(IllegalArgumentException.class,
                () -> new SmtpMailer(new CoreConfig.Smtp("", 0, "", "", "", "", CoreConfig.Smtp.Security.NONE)));
    }

    @Test
    void anAccountNameCannotBecomeMarkupInSomebodyInbox() {
        EmailTemplates.Message message = EmailTemplates.passwordReset(
                "<script>alert('x')</script>", "https://panel.example.com/reset/tok", 30);

        assertFalse(message.html().contains("<script>"), "a username is data, never markup");
        assertTrue(message.html().contains("&lt;script&gt;"), message.html());
        assertTrue(message.text().contains("<script>alert('x')</script>"),
                "a plain-text part is not markup, so there the name appears as typed");
    }

    @Test
    void theTextPartStillNamesThePersonAndTheDeadline() {
        EmailTemplates.Message message = EmailTemplates.passwordReset("operator",
                "https://panel.example.com/reset/tok", 45);

        assertTrue(message.text().contains("operator"), message.text());
        assertTrue(message.text().contains("45 minutes"), message.text());
        assertTrue(message.text().contains("ignore this message"), "and says what to do if it was not them");
        assertEquals("Reset your HYDRA password", message.subject());
    }

    @Test
    void mailIsOnlyPossibleWhenItIsTurnedOnAndConfigured() {
        assertFalse(new CoreConfig.Email(false, settings(25, false)).canSendMail());
        assertFalse(new CoreConfig.Email(true, CoreConfig.Smtp.NONE).canSendMail(), "an address with no relay");
        assertTrue(new CoreConfig.Email(true, settings(25, false)).canSendMail());
    }
}