package net.hydra.core;

import jakarta.mail.Authenticator;
import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.Multipart;
import jakarta.mail.PasswordAuthentication;
import jakarta.mail.Session;
import jakarta.mail.Transport;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeBodyPart;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.internet.MimeMultipart;
import java.io.IOException;
import java.util.Properties;

/**
 * Sends one message through the operator's own SMTP server.
 *
 * <p>The alternative - a hosted mail API - would mean another account, another key and another vendor
 * for something every operator already has. What is here is the protocol half: a host, a port, a
 * username, a password, and a choice of TLS, with a hard timeout so a broken mail server cannot hold a
 * password reset (or the request that triggered it) open forever.
 */
public final class SmtpMailer {

    /** Long enough for a slow relay, short enough that nobody waits on a dead one. */
    private static final int TIMEOUT_MILLIS = 15_000;

    private final CoreConfig.Smtp settings;

    public SmtpMailer(CoreConfig.Smtp settings) {
        if (settings == null || !settings.isConfigured()) {
            throw new IllegalArgumentException("this panel has no usable SMTP settings");
        }
        this.settings = settings;
    }

    /** Throws when the message did not reach the relay, so a caller can tell the operator the truth. */
    public void send(String to, EmailTemplates.Message message) throws IOException {
        if (to == null || to.isBlank()) {
            throw new IOException("a message needs a recipient");
        }
        Session session = Session.getInstance(settings(), authenticator());
        try {
            MimeMessage mime = new MimeMessage(session);
            mime.setFrom(new InternetAddress(settings.from(), settings.fromName(), "UTF-8"));
            mime.setRecipient(Message.RecipientType.TO, new InternetAddress(to.trim()));
            mime.setSubject(message.subject(), "UTF-8");

            MimeBodyPart text = new MimeBodyPart();
            text.setText(message.text(), "UTF-8");
            MimeBodyPart html = new MimeBodyPart();
            html.setContent(message.html(), "text/html; charset=UTF-8");
            Multipart both = new MimeMultipart("alternative");
            both.addBodyPart(text);
            both.addBodyPart(html);
            mime.setContent(both);

            Transport.send(mime);
        } catch (MessagingException e) {
            throw new IOException("the mail could not be sent through " + settings.host() + ": "
                    + reasonOf(e), e);
        }
    }

    private Properties settings() {
        Properties properties = new Properties();
        properties.put("mail.smtp.host", settings.host());
        properties.put("mail.smtp.port", String.valueOf(settings.port()));
        properties.put("mail.smtp.connectiontimeout", String.valueOf(TIMEOUT_MILLIS));
        properties.put("mail.smtp.timeout", String.valueOf(TIMEOUT_MILLIS));
        properties.put("mail.smtp.writetimeout", String.valueOf(TIMEOUT_MILLIS));
        properties.put("mail.smtp.auth", String.valueOf(settings.needsAuthentication()));
        if (settings.security() == CoreConfig.Smtp.Security.SSL) {
            properties.put("mail.smtp.ssl.enable", "true");
        } else if (settings.security() == CoreConfig.Smtp.Security.STARTTLS) {
            properties.put("mail.smtp.starttls.enable", "true");
            properties.put("mail.smtp.starttls.required", "true");
        }
        return properties;
    }

    private Authenticator authenticator() {
        if (!settings.needsAuthentication()) {
            return null;
        }
        return new Authenticator() {
            @Override
            protected PasswordAuthentication getPasswordAuthentication() {
                return new PasswordAuthentication(settings.username(), settings.password());
            }
        };
    }

    private static String reasonOf(Exception e) {
        String message = e.getMessage();
        return message == null || message.isBlank() ? e.getClass().getSimpleName() : message;
    }
}