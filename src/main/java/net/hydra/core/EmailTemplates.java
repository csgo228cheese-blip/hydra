package net.hydra.core;

/**
 * The mail the panel sends, written to be read by a person and to survive a mail client.
 *
 * <p>Two rules that are easy to get wrong and expensive when you do: an HTML email needs a plain-text
 * part (some clients show only that), and anything taken from an account - a username, above all - 
 * has to be escaped, or an account name becomes markup in someone else's inbox.
 */
public final class EmailTemplates {

    /** The parts of one message. */
    public record Message(String subject, String html, String text) {
    }

    private static final String ACCENT = "#4f46e5";
    private static final String INK = "#111827";
    private static final String MUTED = "#6b7280";
    private static final String BACKGROUND = "#f3f4f6";

    private EmailTemplates() {
    }

    /** The "forgot your password" link. */
    public static Message passwordReset(String username, String link, int expiresMinutes) {
        String safeName = escapeHtml(username);
        String safeLink = escapeHtml(link);
        String subject = "Reset your HYDRA password";

        String text = "Hello " + username + ",\n"
                + "\n"
                + "Someone asked to reset the password for the HYDRA account \"" + username + "\".\n"
                + "If that was you, open this link to choose a new one:\n"
                + "\n"
                + link + "\n"
                + "\n"
                + "The link works once, and expires in " + expiresMinutes + " minutes.\n"
                + "If it was not you, nothing has changed and you can ignore this message.\n"
                + "\n"
                + " - HYDRA\n";

        String html = """
                <!doctype html>
                <html lang="en">
                <head><meta charset="utf-8"><title>Reset your HYDRA password</title></head>
                <body style="margin:0;padding:0;background:%BACKGROUND%;font-family:-apple-system,Segoe UI,Roboto,Helvetica,Arial,sans-serif;color:%INK%;">
                  <table role="presentation" width="100%%" cellpadding="0" cellspacing="0" style="background:%BACKGROUND%;padding:32px 16px;">
                    <tr><td align="center">
                      <table role="presentation" width="100%%" cellpadding="0" cellspacing="0" style="max-width:560px;background:#ffffff;border-radius:14px;overflow:hidden;">
                        <tr>
                          <td style="background:%ACCENT%;padding:22px 28px;color:#ffffff;font-size:20px;font-weight:600;letter-spacing:.04em;">
                            HYDRA
                          </td>
                        </tr>
                        <tr>
                          <td style="padding:32px 28px 8px 28px;">
                            <h1 style="margin:0 0 12px 0;font-size:22px;line-height:1.3;">Reset your password</h1>
                            <p style="margin:0 0 20px 0;font-size:15px;line-height:1.6;color:%INK%;">
                              Someone asked to reset the password for the account <strong>%NAME%</strong>.
                              If that was you, choose a new one below.
                            </p>
                            <p style="margin:0 0 26px 0;">
                              <a href="%LINK%" style="display:inline-block;background:%ACCENT%;color:#ffffff;text-decoration:none;font-weight:600;font-size:15px;padding:13px 22px;border-radius:9px;">
                                Choose a new password
                              </a>
                            </p>
                            <p style="margin:0 0 8px 0;font-size:13px;color:%MUTED%;">If the button does nothing, copy this address into your browser:</p>
                            <p style="margin:0 0 26px 0;font-size:12px;line-height:1.5;word-break:break-all;">
                              <a href="%LINK%" style="color:%ACCENT%;text-decoration:none;">%LINK%</a>
                            </p>
                            <p style="margin:0 0 24px 0;font-size:13px;line-height:1.6;color:%MUTED%;">
                              The link works once and expires in %MINUTES% minutes. If it was not you,
                              nothing has changed and you can ignore this message.
                            </p>
                          </td>
                        </tr>
                        <tr>
                          <td style="padding:18px 28px 26px 28px;border-top:1px solid #e5e7eb;font-size:12px;color:%MUTED%;">
                            HYDRA - Minecraft servers, one panel.
                          </td>
                        </tr>
                      </table>
                    </td></tr>
                  </table>
                </body>
                </html>
                """
                .replace("%BACKGROUND%", BACKGROUND)
                .replace("%ACCENT%", ACCENT)
                .replace("%INK%", INK)
                .replace("%MUTED%", MUTED)
                .replace("%NAME%", safeName)
                .replace("%LINK%", safeLink)
                .replace("%MINUTES%", String.valueOf(expiresMinutes));

        return new Message(subject, html, text);
    }

    /** Escapes the five characters that turn text into markup. */
    static String escapeHtml(String value) {
        if (value == null) {
            return "";
        }
        StringBuilder safe = new StringBuilder(value.length() + 16);
        for (int i = 0; i < value.length(); i++) {
            char character = value.charAt(i);
            switch (character) {
                case '&' -> safe.append("&amp;");
                case '<' -> safe.append("&lt;");
                case '>' -> safe.append("&gt;");
                case '"' -> safe.append("&quot;");
                case '\'' -> safe.append("&#39;");
                default -> safe.append(character);
            }
        }
        return safe.toString();
    }
}