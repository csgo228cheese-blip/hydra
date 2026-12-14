package net.hydra.core;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.Optional;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Panel sessions: a signed, expiring bearer token, so the panel needs no session table and no
 * cookie jar.
 *
 * <p>The format is {@code v1.<base64url payload>.<base64url HMAC-SHA256>}. The payload is not
 * encrypted - it carries only a user id, a name, a role and an expiry - and it is pointless to
 * edit: any change invalidates the signature. Verification is constant-time and fails closed, so
 * a token we cannot prove we issued is treated as no token at all.
 *
 * <p>The signing secret lives in its own file with a stable name. A new secret on every boot
 * would log every user out on every restart, which is the kind of detail that makes a panel feel
 * broken even when it works.
 */
public final class PanelTokens {

    private static final String PREFIX = "v1";
    private static final String CONFIRMATION_PREFIX = "hcf1";
    private static final String RESET_PREFIX = "hrs1";
    private static final String MAC_ALGORITHM = "HmacSHA256";
    private static final int SECRET_BYTES = 32;
    private static final int MIN_SECRET_BYTES = 16;
    private static final SecureRandom RANDOM = new SecureRandom();

    /** A verified session. */
    public record Session(String userId, String username, UserStore.Role role, long expiresAtMillis) {
        public boolean isAdmin() {
            return role == UserStore.Role.ADMIN;
        }
    }

    private final byte[] secret;
    private final Duration lifetime;

    public PanelTokens(byte[] secret, Duration lifetime) {
        if (secret == null || secret.length < MIN_SECRET_BYTES) {
            throw new IllegalArgumentException(
                    "a signing secret must be at least " + MIN_SECRET_BYTES + " bytes");
        }
        if (lifetime == null || lifetime.isZero() || lifetime.isNegative()) {
            throw new IllegalArgumentException("a session lifetime must be positive");
        }
        this.secret = secret.clone();
        this.lifetime = lifetime;
    }

    public String issue(UserStore.User user, long nowMillis) {
        long expiresAtMillis = nowMillis + lifetime.toMillis();
        String payload = "{\"sub\":\"" + user.id() + "\",\"name\":\"" + user.username()
                + "\",\"role\":\"" + user.role() + "\",\"exp\":" + (expiresAtMillis / 1000L) + "}";
        Base64.Encoder encoder = Base64.getUrlEncoder().withoutPadding();
        String encoded = encoder.encodeToString(payload.getBytes(StandardCharsets.UTF_8));
        return PREFIX + "." + encoded + "." + encoder.encodeToString(sign(encoded));
    }

    /** What a reset token proves: which account, and which password it was issued against. */
    public record Reset(String userId, String passwordFingerprint) {
    }

    /**
     * A password-reset token. It carries a fingerprint of the password it was issued against, so it dies
     * the moment the password changes - single use without a table to clean up.
     */
    public String issueReset(String userId, String passwordHash, long nowMillis, Duration ttl) {
        long expiresAtMillis = nowMillis + ttl.toMillis();
        String payload = "{\"sub\":\"" + userId + "\",\"pw\":\"" + fingerprint(passwordHash)
                + "\",\"exp\":" + (expiresAtMillis / 1000L) + "}";
        String encoded = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(payload.getBytes(StandardCharsets.UTF_8));
        return RESET_PREFIX + "." + encoded + "."
                + Base64.getUrlEncoder().withoutPadding().encodeToString(sign("reset:" + encoded));
    }

    /** The account and fingerprint inside a reset token, or empty when it is not ours or expired. */
    public Optional<Reset> verifyReset(String token, long nowMillis) {
        if (token == null) {
            return Optional.empty();
        }
        String[] parts = token.split("\\.");
        if (parts.length != 3 || !RESET_PREFIX.equals(parts[0])) {
            return Optional.empty();
        }
        byte[] provided;
        byte[] payload;
        try {
            provided = Base64.getUrlDecoder().decode(parts[2]);
            payload = Base64.getUrlDecoder().decode(parts[1]);
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
        if (!MessageDigest.isEqual(sign("reset:" + parts[1]), provided)) {
            return Optional.empty();
        }
        try {
            JsonObject parsed = JsonParser.parseString(new String(payload, StandardCharsets.UTF_8)).getAsJsonObject();
            String userId = string(parsed, "sub");
            String fingerprint = string(parsed, "pw");
            long expiresAtMillis = parsed.get("exp").getAsLong() * 1000L;
            if (userId == null || fingerprint == null || nowMillis / 1000L >= expiresAtMillis / 1000L) {
                return Optional.empty();
            }
            return Optional.of(new Reset(userId, fingerprint));
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }

    /**
     * A fingerprint of the password state: twelve hex characters of a digest, not of the hash itself.
     *
     * <p>The stored hash begins with the same algorithm marker for every account, so taking its prefix
     * would make every token look valid forever. A digest of the whole value changes exactly when the
     * password does, and reveals nothing about the hash.
     */
    public static String fingerprint(String passwordHash) {
        try {
            byte[] hashed = MessageDigest.getInstance("SHA-256")
                    .digest((passwordHash == null ? "" : passwordHash).getBytes(StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(hashed).substring(0, 12);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("this JVM has no SHA-256", e);
        }
    }

    /**
     * A short-lived token that proves one thing only: "this password was correct". It carries no role and
     * no name, has its own prefix, and its signature is domain-separated, so it can never be presented as
     * a session - the two are not interchangeable by construction.
     */
    public String issueConfirmation(String userId, long nowMillis, Duration ttl) {
        long expiresAtMillis = nowMillis + ttl.toMillis();
        String payload = "{\"sub\":\"" + userId + "\",\"exp\":" + (expiresAtMillis / 1000L) + "}";
        String encoded = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(payload.getBytes(StandardCharsets.UTF_8));
        return CONFIRMATION_PREFIX + "." + encoded + "."
                + Base64.getUrlEncoder().withoutPadding().encodeToString(sign("confirmation:" + encoded));
    }

    /** The user id inside a confirmation token, or empty when it is not ours, expired or a session. */
    public Optional<String> verifyConfirmation(String token, long nowMillis) {
        if (token == null) {
            return Optional.empty();
        }
        String[] parts = token.split("\\.");
        if (parts.length != 3 || !CONFIRMATION_PREFIX.equals(parts[0])) {
            return Optional.empty();
        }
        byte[] provided;
        byte[] payload;
        try {
            provided = Base64.getUrlDecoder().decode(parts[2]);
            payload = Base64.getUrlDecoder().decode(parts[1]);
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
        if (!MessageDigest.isEqual(sign("confirmation:" + parts[1]), provided)) {
            return Optional.empty();
        }
        try {
            JsonObject parsed = JsonParser.parseString(new String(payload, StandardCharsets.UTF_8)).getAsJsonObject();
            String userId = string(parsed, "sub");
            long expiresAtMillis = parsed.get("exp").getAsLong() * 1000L;
            if (userId == null || nowMillis / 1000L >= expiresAtMillis / 1000L) {
                return Optional.empty();
            }
            return Optional.of(userId);
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }

    /** The session, or empty for anything we cannot prove is ours and still valid. */
    public Optional<Session> verify(String token, long nowMillis) {
        if (token == null) {
            return Optional.empty();
        }
        String[] parts = token.split("\\.");
        if (parts.length != 3 || !PREFIX.equals(parts[0])) {
            return Optional.empty();
        }
        byte[] provided;
        byte[] payload;
        try {
            provided = Base64.getUrlDecoder().decode(parts[2]);
            payload = Base64.getUrlDecoder().decode(parts[1]);
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
        if (!MessageDigest.isEqual(sign(parts[1]), provided)) {
            return Optional.empty();
        }
        try {
            JsonObject parsed = JsonParser.parseString(new String(payload, StandardCharsets.UTF_8)).getAsJsonObject();
            String userId = string(parsed, "sub");
            String username = string(parsed, "name");
            UserStore.Role role = UserStore.Role.valueOf(string(parsed, "role"));
            long expiresAtMillis = parsed.get("exp").getAsLong() * 1000L;
            if (userId == null || username == null) {
                return Optional.empty();
            }
            if (nowMillis / 1000L >= expiresAtMillis / 1000L) {
                return Optional.empty();
            }
            return Optional.of(new Session(userId, username, role, expiresAtMillis));
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }

    private static String string(JsonObject object, String field) {
        JsonElement value = object.get(field);
        return value == null || value.isJsonNull() ? null : value.getAsString();
    }

    /**
     * Reads the signing secret, creating it on first use. A file that is not a full-length secret
     * is replaced: sessions end, and the panel keeps working, instead of refusing to start.
     */
    public static byte[] loadOrCreateSecret(Path file) throws IOException {
        if (Files.isRegularFile(file)) {
            byte[] existing = Files.readAllBytes(file);
            if (existing.length == SECRET_BYTES) {
                return existing;
            }
        }
        byte[] fresh = new byte[SECRET_BYTES];
        RANDOM.nextBytes(fresh);
        AtomicFile.write(file, fresh);
        return fresh;
    }

    private byte[] sign(String payload) {
        try {
            Mac mac = Mac.getInstance(MAC_ALGORITHM);
            mac.init(new SecretKeySpec(secret, MAC_ALGORITHM));
            return mac.doFinal(payload.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("this JVM cannot compute " + MAC_ALGORITHM, e);
        }
    }
}
