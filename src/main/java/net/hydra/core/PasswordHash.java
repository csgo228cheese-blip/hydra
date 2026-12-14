package net.hydra.core;

import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

/**
 * Password hashing for the panel, using only what the JDK ships.
 *
 * <p>PBKDF2-HMAC-SHA256 with a random 16-byte salt per password. The iteration count is part of
 * the stored record, so it can be raised later without invalidating existing accounts - the
 * alternative (a compile-time constant only) means every hash has to be recreated when the
 * recommendation moves.
 *
 * <p>A record that cannot be parsed verifies as <em>false</em> instead of throwing: a damaged
 * line in a state file must not be able to crash a login, and it must never be treated as a
 * match.
 */
public final class PasswordHash {

    /** OWASP's floor for PBKDF2-HMAC-SHA256 at the time of writing. Hashing is rare, so this is cheap. */
    static final int DEFAULT_ITERATIONS = 210_000;

    private static final String ALGORITHM = "PBKDF2WithHmacSHA256";
    private static final String ID = "pbkdf2";
    private static final String DIGEST = "sha256";
    private static final int SALT_BYTES = 16;
    private static final int KEY_BITS = 256;

    /** No 0/O/1/l/I: a generated password gets read off a console and typed in by a human. */
    private static final char[] ALPHABET =
            "abcdefghijkmnpqrstuvwxyzABCDEFGHJKLMNPQRSTUVWXYZ23456789".toCharArray();

    private static final SecureRandom RANDOM = new SecureRandom();

    private PasswordHash() {
    }

    public static String hash(String password) {
        return hash(password, DEFAULT_ITERATIONS);
    }

    static String hash(String password, int iterations) {
        byte[] salt = new byte[SALT_BYTES];
        RANDOM.nextBytes(salt);
        byte[] key = derive(password == null ? "" : password, salt, iterations, KEY_BITS);
        Base64.Encoder encoder = Base64.getEncoder();
        return ID + "$" + DIGEST + "$" + iterations + "$"
                + encoder.encodeToString(salt) + "$" + encoder.encodeToString(key);
    }

    public static boolean verify(String password, String record) {
        if (password == null || record == null) {
            return false;
        }
        String[] parts = record.split("\\$");
        if (parts.length != 5 || !ID.equals(parts[0]) || !DIGEST.equals(parts[1])) {
            return false;
        }
        int iterations;
        try {
            iterations = Integer.parseInt(parts[2]);
        } catch (NumberFormatException e) {
            return false;
        }
        if (iterations < 1) {
            return false;
        }
        byte[] salt;
        byte[] expected;
        try {
            salt = Base64.getDecoder().decode(parts[3]);
            expected = Base64.getDecoder().decode(parts[4]);
        } catch (IllegalArgumentException e) {
            return false;
        }
        if (salt.length == 0 || expected.length == 0) {
            return false;
        }
        byte[] actual = derive(password, salt, iterations, expected.length * 8);
        return MessageDigest.isEqual(expected, actual);
    }

    /** A password a human can transcribe from the console the hosting panel shows. */
    public static String generate(int length) {
        if (length < 8) {
            throw new IllegalArgumentException("a generated password must be at least 8 characters, was " + length);
        }
        StringBuilder password = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            password.append(ALPHABET[RANDOM.nextInt(ALPHABET.length)]);
        }
        return password.toString();
    }

    private static byte[] derive(String password, byte[] salt, int iterations, int keyBits) {
        PBEKeySpec spec = new PBEKeySpec(password.toCharArray(), salt, iterations, keyBits);
        try {
            return SecretKeyFactory.getInstance(ALGORITHM).generateSecret(spec).getEncoded();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("this JVM cannot derive PBKDF2-HMAC-SHA256", e);
        } finally {
            spec.clearPassword();
        }
    }
}
