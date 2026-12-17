package net.hydra.panel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import org.junit.jupiter.api.Test;

/**
 * The console token is the only thing standing between a websocket connection and a server's
 * console, so every way of forging or reusing one has to fail.
 */
class JwtTest {

    private static final byte[] SECRET = "0123456789abcdef0123456789abcdef".getBytes();
    private static final long NOW = 1_700_000_000_000L;

    private static JsonObject claims(long expiresInSeconds) {
        JsonObject claims = new JsonObject();
        claims.addProperty("server_uuid", "survival");
        claims.addProperty("user_uuid", "u1");
        claims.addProperty("exp", (NOW + expiresInSeconds * 1000) / 1000);
        return claims;
    }

    @Test
    void aSignedTokenCarriesItsClaimsBack() {
        String token = Jwt.sign(SECRET, claims(900));

        JsonObject verified = Jwt.verify(SECRET, token, NOW).orElseThrow();

        assertEquals("survival", verified.get("server_uuid").getAsString());
        assertEquals("u1", verified.get("user_uuid").getAsString());
    }

    @Test
    void theTokenLooksLikeTheOneTheInterfaceExpects() {
        String token = Jwt.sign(SECRET, claims(900));
        String header = new String(Base64.getUrlDecoder().decode(token.split("\\.")[0]), StandardCharsets.UTF_8);

        assertEquals(3, token.split("\\.").length);
        assertTrue(header.contains("HS256"));
        assertFalse(token.contains("="), "JWT segments are unpadded base64url");
    }

    @Test
    void anExpiredTokenIsRefused() {
        String token = Jwt.sign(SECRET, claims(60));

        assertTrue(Jwt.verify(SECRET, token, NOW + 59_000).isPresent());
        assertTrue(Jwt.verify(SECRET, token, NOW + 61_000).isEmpty());
    }

    @Test
    void aTokenSignedWithAnotherSecretIsRefused() {
        String token = Jwt.sign(SECRET, claims(900));
        assertTrue(Jwt.verify("ffffffffffffffffffffffffffffffff".getBytes(), token, NOW).isEmpty());
    }

    @Test
    void editingTheClaimsIsRefused() {
        String token = Jwt.sign(SECRET, claims(900));
        String[] parts = token.split("\\.");
        JsonObject escalated = claims(900);
        escalated.addProperty("server_uuid", "someone-elses-server");
        String forged = parts[0] + "."
                + Base64.getUrlEncoder().withoutPadding()
                        .encodeToString(escalated.toString().getBytes(StandardCharsets.UTF_8))
                + "." + parts[2];

        assertTrue(Jwt.verify(SECRET, forged, NOW).isEmpty());
    }

    @Test
    void theNoneAlgorithmIsRefused() {
        // {"alg":"none","typ":"JWT"} and a payload, with no signature at all.
        String header = Base64.getUrlEncoder().withoutPadding()
                .encodeToString("{\"alg\":\"none\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));
        String payload = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(claims(900).toString().getBytes(StandardCharsets.UTF_8));

        assertTrue(Jwt.verify(SECRET, header + "." + payload + ".", NOW).isEmpty());
        assertTrue(Jwt.verify(SECRET, header + "." + payload, NOW).isEmpty());
    }

    @Test
    void aDamagedTokenIsRefusedRatherThanThrowing() {
        for (String broken : new String[]{null, "", " ", "a.b", "a.b.c.d", "!!!.???.###", "..",
                Jwt.sign(SECRET, claims(900)) + "x"}) {
            assertTrue(Jwt.verify(SECRET, broken, NOW).isEmpty(), "must refuse: <" + broken + ">");
        }
    }

    @Test
    void aTokenThatOnlyRanOutIsStillReadableSoItCanBeToldApartFromAForgedOne() {
        String token = Jwt.sign(SECRET, claims(60));

        // The socket answers a token of ours that has run out with "token expired" - the request to replace
        // it - and anything else with the invalid-credentials error. That distinction needs the claims of a
        // token past its expiry, and the signature checked just as strictly as for a live one.
        JsonObject signed = Jwt.signedClaims(SECRET, token).orElseThrow();
        assertTrue(Jwt.expired(signed, NOW + 61_000));
        assertFalse(Jwt.expired(signed, NOW));
        assertTrue(Jwt.verify(SECRET, token, NOW + 61_000).isEmpty());

        String tampered = token.substring(0, token.length() - 1) + (token.endsWith("A") ? "B" : "A");
        assertTrue(Jwt.signedClaims(SECRET, tampered).isEmpty(), "an edited token is not merely expired");
        assertTrue(Jwt.signedClaims("ffffffffffffffffffffffffffffffff".getBytes(), token).isEmpty());
    }

    @Test
    void aTokenWithoutAnExpiryIsNotMerelyExpired() {
        JsonObject noExpiry = new JsonObject();
        noExpiry.addProperty("server_uuid", "survival");
        String token = Jwt.sign(SECRET, noExpiry);

        JsonObject signed = Jwt.signedClaims(SECRET, token).orElseThrow();
        assertFalse(Jwt.expired(signed, NOW + 86_400_000L),
                "a token that never expires is refused, not treated as one the client may replace");
        assertTrue(Jwt.verify(SECRET, token, NOW).isEmpty());
    }

    @Test
    void aTokenWithoutAnExpiryIsRefused() {
        JsonObject noExpiry = new JsonObject();
        noExpiry.addProperty("server_uuid", "survival");
        String token = Jwt.sign(SECRET, noExpiry);

        assertTrue(Jwt.verify(SECRET, token, NOW).isEmpty(),
                "a console token that never expires is a permanent way into every console");
    }
}
