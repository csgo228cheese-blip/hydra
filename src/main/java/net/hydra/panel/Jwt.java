package net.hydra.panel;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.Optional;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * The token the interface passes to the console websocket.
 *
 * <p>A websocket upgrade carries no headers a browser script can set, so the credential has to
 * travel inside the first message. This is a plain HS256 JWT - the same shape the panel's own
 * daemon issues - signed with the panel's own secret, carrying who the person is, which server the
 * token is for, what they may do and when it stops working.
 *
 * <p>The algorithm in the header is checked rather than trusted: a token that says {@code alg:none}
 * is not a token we signed, and treating its payload as authenticated is how signature checks get
 * bypassed.
 */
public final class Jwt {

    private static final String HEADER = "{\"alg\":\"HS256\",\"typ\":\"JWT\"}";
    private static final String MAC_ALGORITHM = "HmacSHA256";
    private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder DECODER = Base64.getUrlDecoder();

    private Jwt() {
    }

    public static String sign(byte[] secret, JsonObject claims) {
        String header = ENCODER.encodeToString(HEADER.getBytes(StandardCharsets.UTF_8));
        String payload = ENCODER.encodeToString(claims.toString().getBytes(StandardCharsets.UTF_8));
        String signingInput = header + "." + payload;
        return signingInput + "." + ENCODER.encodeToString(hmac(secret, signingInput));
    }

    /** The claims, or empty when the token is not ours, is damaged, or has expired. */
    public static Optional<JsonObject> verify(byte[] secret, String token, long nowMillis) {
        if (token == null || secret == null) {
            return Optional.empty();
        }
        String[] parts = token.split("\\.");
        if (parts.length != 3) {
            return Optional.empty();
        }
        byte[] signature;
        byte[] header;
        byte[] payload;
        try {
            signature = DECODER.decode(parts[2]);
            header = DECODER.decode(parts[0]);
            payload = DECODER.decode(parts[1]);
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
        if (!MessageDigest.isEqual(hmac(secret, parts[0] + "." + parts[1]), signature)) {
            return Optional.empty();
        }
        try {
            JsonObject headerObject = JsonParser.parseString(new String(header, StandardCharsets.UTF_8)).getAsJsonObject();
            JsonElement algorithm = headerObject.get("alg");
            if (algorithm == null || !"HS256".equals(algorithm.getAsString())) {
                return Optional.empty();
            }
            JsonObject claims = JsonParser.parseString(new String(payload, StandardCharsets.UTF_8)).getAsJsonObject();
            JsonElement expires = claims.get("exp");
            if (expires == null || expires.getAsLong() * 1000L <= nowMillis) {
                return Optional.empty();
            }
            return Optional.of(claims);
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }

    private static byte[] hmac(byte[] secret, String input) {
        try {
            Mac mac = Mac.getInstance(MAC_ALGORITHM);
            mac.init(new SecretKeySpec(secret, MAC_ALGORITHM));
            return mac.doFinal(input.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("this JVM cannot compute " + MAC_ALGORITHM, e);
        }
    }
}
