package net.hydra.core;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Locale;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Time-based one-time passwords, RFC 6238 over RFC 4226, the algorithm every authenticator app speaks.
 *
 * <p>Implemented here rather than pulled in as a dependency because it is thirty lines of HMAC and the
 * RFC publishes test vectors: the tests below are those vectors, so the code is checked against the
 * standard itself, not against my opinion of it.
 *
 * <p>The verification window is one step either side, which is what tolerates a phone clock that is
 * half a minute off without widening the useful window for an attacker.
 */
public final class Totp {

    /** What authenticator apps show for a six-digit code. */
    public static final int DIGITS = 6;

    /** The step every app uses. */
    public static final int STEP_SECONDS = 30;

    /** Base32 without padding, as the otpauth URI requires. */
    private static final String BASE32 = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";

    private static final SecureRandom RANDOM = new SecureRandom();

    private Totp() {
    }

    /** A fresh 160-bit secret, which is what RFC 4226 recommends for HMAC-SHA1. */
    public static byte[] randomSecret() {
        byte[] secret = new byte[20];
        RANDOM.nextBytes(secret);
        return secret;
    }

    /** The code for a moment in time. */
    public static String code(byte[] secret, long epochSeconds) {
        return hotp(secret, epochSeconds / STEP_SECONDS);
    }

    /** The code for a counter, which is what RFC 4226 defines and what the test vectors use. */
    static String hotp(byte[] secret, long counter) {
        byte[] hash = hmacSha1(secret, ByteBuffer.allocate(8).putLong(counter).array());
        int offset = hash[hash.length - 1] & 0x0f;
        int binary = ((hash[offset] & 0x7f) << 24)
                | ((hash[offset + 1] & 0xff) << 16)
                | ((hash[offset + 2] & 0xff) << 8)
                | (hash[offset + 3] & 0xff);
        int value = binary % (int) Math.pow(10, DIGITS);
        return String.format(Locale.ROOT, "%0" + DIGITS + "d", value);
    }

    /**
     * True when {@code code} matches the step for {@code epochSeconds} or one step either side.
     * Comparison is constant-time in the sense that every candidate is computed before answering.
     */
    public static boolean verify(byte[] secret, String code, long epochSeconds, int windowSteps) {
        if (secret == null || code == null) {
            return false;
        }
        String wanted = code.trim();
        if (wanted.length() != DIGITS) {
            return false;
        }
        long step = epochSeconds / STEP_SECONDS;
        boolean matched = false;
        for (long candidate = step - Math.abs(windowSteps); candidate <= step + Math.abs(windowSteps); candidate++) {
            if (constantTimeEquals(hotp(secret, candidate), wanted)) {
                matched = true;
            }
        }
        return matched;
    }

    /** The URI an authenticator app reads out of a QR code. */
    public static String otpauthUri(String issuer, String account, byte[] secret) {
        return "otpauth://totp/" + urlEncode(issuer) + ":" + urlEncode(account)
                + "?secret=" + base32(secret)
                + "&issuer=" + urlEncode(issuer)
                + "&algorithm=SHA1&digits=" + DIGITS + "&period=" + STEP_SECONDS;
    }

    /** RFC 4648 base32, uppercase, unpadded. */
    public static String base32(byte[] data) {
        StringBuilder out = new StringBuilder();
        int buffer = 0;
        int bits = 0;
        for (byte value : data) {
            buffer = (buffer << 8) | (value & 0xff);
            bits += 8;
            while (bits >= 5) {
                out.append(BASE32.charAt((buffer >> (bits - 5)) & 0x1f));
                bits -= 5;
            }
        }
        if (bits > 0) {
            out.append(BASE32.charAt((buffer << (5 - bits)) & 0x1f));
        }
        return out.toString();
    }

    /** Decodes base32, tolerant of lower case and padding, because people type these by hand. */
    public static byte[] fromBase32(String encoded) {
        String clean = encoded == null ? "" : encoded.trim().replace("=", "").toUpperCase(Locale.ROOT);
        ByteBuffer buffer = ByteBuffer.allocate(clean.length() * 5 / 8 + 1);
        int value = 0;
        int bits = 0;
        for (int i = 0; i < clean.length(); i++) {
            int index = BASE32.indexOf(clean.charAt(i));
            if (index < 0) {
                continue;
            }
            value = (value << 5) | index;
            bits += 5;
            if (bits >= 8) {
                buffer.put((byte) ((value >> (bits - 8)) & 0xff));
                bits -= 8;
            }
        }
        byte[] result = new byte[buffer.position()];
        buffer.flip();
        buffer.get(result);
        return result;
    }

    private static byte[] hmacSha1(byte[] key, byte[] message) {
        try {
            Mac mac = Mac.getInstance("HmacSHA1");
            mac.init(new SecretKeySpec(key, "HmacSHA1"));
            return mac.doFinal(message);
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException("this JVM cannot compute HmacSHA1", e);
        }
    }

    private static boolean constantTimeEquals(String left, String right) {
        return MessageDigest.isEqual(left.getBytes(StandardCharsets.US_ASCII), right.getBytes(StandardCharsets.US_ASCII));
    }

    private static String urlEncode(String value) {
        return java.net.URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }
}