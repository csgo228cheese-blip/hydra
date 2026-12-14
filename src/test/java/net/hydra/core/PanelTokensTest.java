package net.hydra.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import net.hydra.core.UserStore.Role;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A panel session is a bearer token, so the whole security of the panel rests on it being
 * unreadable, unforgeable and short-lived. Everything here fails closed: a token we cannot prove
 * we issued is not a token.
 */
class PanelTokensTest {

    private static final byte[] SECRET = "0123456789abcdef0123456789abcdef".getBytes();
    private static final Duration TTL = Duration.ofHours(12);

    private static UserStore.User user(Role role) {
        return new UserStore.User("u1", "admin", "pbkdf2$sha256$1$x$y", role, 1_000L);
    }

    @Test
    void aFreshTokenIdentifiesItsUser(@TempDir Path dir) {
        PanelTokens tokens = new PanelTokens(SECRET, TTL);
        String token = tokens.issue(user(Role.ADMIN), 10_000L);

        PanelTokens.Session session = tokens.verify(token, 10_001L).orElseThrow();

        assertEquals("u1", session.userId());
        assertEquals("admin", session.username());
        assertEquals(Role.ADMIN, session.role());
        assertTrue(session.isAdmin());
    }

    @Test
    void theTokenExpires(@TempDir Path dir) {
        PanelTokens tokens = new PanelTokens(SECRET, Duration.ofMinutes(30));
        String token = tokens.issue(user(Role.USER), 10_000L);

        assertTrue(tokens.verify(token, 10_000L + 29 * 60_000L).isPresent());
        assertTrue(tokens.verify(token, 10_000L + 31 * 60_000L).isEmpty(), "an expired token is not a token");
    }

    @Test
    void aTokenSignedWithAnotherSecretIsRefused() {
        String token = new PanelTokens(SECRET, TTL).issue(user(Role.ADMIN), 1L);
        PanelTokens other = new PanelTokens("ffffffffffffffffffffffffffffffff".getBytes(), TTL);

        assertTrue(other.verify(token, 2L).isEmpty());
    }

    @Test
    void editingThePayloadIsRefused() {
        PanelTokens tokens = new PanelTokens(SECRET, TTL);
        String token = tokens.issue(user(Role.USER), 1L);
        String[] parts = token.split("\\.");
        String payload = new String(Base64.getUrlDecoder().decode(parts[1]));
        String escalated = payload.replace("\"USER\"", "\"ADMIN\"");
        assertNotEquals(payload, escalated, "the test must actually change the payload");
        String forged = parts[0] + "." + Base64.getUrlEncoder().withoutPadding()
                .encodeToString(escalated.getBytes()) + "." + parts[2];

        assertTrue(tokens.verify(forged, 2L).isEmpty(),
                "promoting yourself to administrator must not be a matter of editing a string");
    }

    @Test
    void aDamagedTokenIsRefusedRatherThanThrowing() {
        PanelTokens tokens = new PanelTokens(SECRET, TTL);
        for (String broken : new String[]{"", " ", "garbage", "v1", "v1.", "v1..", "v1.a.b.c",
                "v1.!!!.???", "v2." + Base64.getUrlEncoder().encodeToString("{}".getBytes()) + ".x"}) {
            assertTrue(tokens.verify(broken, 2L).isEmpty(), "must refuse: <" + broken + ">");
            assertTrue(tokens.verify(null, 2L).isEmpty());
        }
    }

    @Test
    void theTokenDoesNotCarryThePasswordRecord() {
        PanelTokens tokens = new PanelTokens(SECRET, TTL);
        String token = tokens.issue(user(Role.ADMIN), 1L);

        assertFalse(new String(Base64.getUrlDecoder().decode(token.split("\\.")[1])).contains("pbkdf2"));
    }

    @Test
    void aSecretIsCreatedOnceAndReused(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("runtime").resolve("panel.key");

        byte[] first = PanelTokens.loadOrCreateSecret(file);
        byte[] second = PanelTokens.loadOrCreateSecret(file);

        assertEquals(32, first.length);
        assertEquals(java.util.Arrays.toString(first), java.util.Arrays.toString(second),
                "a new secret on every boot would log every user out on every restart");
        String token = new PanelTokens(first, TTL).issue(user(Role.ADMIN), 1L);
        assertTrue(new PanelTokens(second, TTL).verify(token, 2L).isPresent());
    }

    @Test
    void aDamagedSecretFileIsReplacedRatherThanBrickingThePanel(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("panel.key");
        Files.write(file, new byte[]{1, 2, 3});

        byte[] secret = PanelTokens.loadOrCreateSecret(file);

        assertEquals(32, secret.length);
        assertEquals(32, Files.readAllBytes(file).length, "and the replacement is persisted");
    }

    @Test
    void theLifetimeMustBePositive() {
        assertThrows(IllegalArgumentException.class, () -> new PanelTokens(SECRET, Duration.ZERO));
        assertThrows(IllegalArgumentException.class, () -> new PanelTokens(SECRET, Duration.ofMinutes(-5)));
        assertThrows(IllegalArgumentException.class, () -> new PanelTokens(new byte[0], TTL));
    }
}
