package net.hydra.core;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The way back in when the phone is gone.
 *
 * <p>These are password-equivalent, so they are stored as hashes and each one is spent when it is used.
 * They are short enough to write down, and the alphabet leaves out the characters people confuse when
 * reading their own handwriting back: no 0 or O, no 1, I or L.
 *
 * <p>A fast hash is enough here for the same reason it is enough for an API token: the codes are random
 * and long, so there is nothing to guess offline that a slow hash would protect.
 */
public final class RecoveryCodes {

    public static final int COUNT = 8;
    public static final int LENGTH = 10;
    public static final String ALPHABET = "ABCDEFGHJKMNPQRSTUVWXYZ23456789";

    private static final SecureRandom RANDOM = new SecureRandom();

    private RecoveryCodes() {
    }

    /** A fresh set of codes, to be shown once and stored only as hashes. */
    public static List<String> generate() {
        List<String> codes = new ArrayList<>(COUNT);
        for (int i = 0; i < COUNT; i++) {
            StringBuilder code = new StringBuilder(LENGTH);
            for (int character = 0; character < LENGTH; character++) {
                code.append(ALPHABET.charAt(RANDOM.nextInt(ALPHABET.length())));
            }
            codes.add(code.toString());
        }
        return codes;
    }

    /** What gets stored: the hash of the normalised code, never the code. */
    public static String hash(String code) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hashed = digest.digest(normalise(code).getBytes(StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(hashed);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("this JVM has no SHA-256", e);
        }
    }

    /**
     * Codes are copied off paper, so case and the characters in between are not the user's problem.
     */
    public static String normalise(String code) {
        if (code == null) {
            return "";
        }
        StringBuilder clean = new StringBuilder(code.length());
        for (char character : code.toUpperCase(Locale.ROOT).toCharArray()) {
            if (ALPHABET.indexOf(character) >= 0) {
                clean.append(character);
            }
        }
        return clean.toString();
    }
}