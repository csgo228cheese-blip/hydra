package net.hydra.core;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Encrypts the few secrets we have to read back later, with a key derived from one file on disk.
 *
 * <p>A two-factor secret cannot be hashed: verifying a code means reading the secret again. Storing it
 * as written in the users file would mean that anyone who reads that file can generate valid codes
 * forever - a backup, a copied volume, or the panel's own file manager. So it is encrypted with
 * AES-GCM under a key that lives in the panel's secret file, and the ciphertext carries its own nonce
 * and tag: tampering with it is detected rather than decrypted into nonsense.
 */
public final class SecretBox {

    private static final String TRANSFORMATION = "AES/GCM/NoPadding";
    private static final int NONCE_BYTES = 12;
    private static final int TAG_BITS = 128;

    private final SecretKeySpec key;

    public SecretBox(byte[] masterSecret) {
        this.key = new SecretKeySpec(deriveKey(masterSecret), "AES");
    }

    /** Encrypts, returning base64 of nonce+ciphertext so it survives a JSON round trip as text. */
    public String seal(String plaintext) {
        try {
            byte[] nonce = new byte[NONCE_BYTES];
            new SecureRandom().nextBytes(nonce);
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, nonce));
            byte[] sealed = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
            byte[] combined = new byte[nonce.length + sealed.length];
            System.arraycopy(nonce, 0, combined, 0, nonce.length);
            System.arraycopy(sealed, 0, combined, nonce.length, sealed.length);
            return Base64.getEncoder().encodeToString(combined);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("this JVM cannot encrypt", e);
        }
    }

    /**
     * Decrypts what {@link #seal(String)} produced.
     *
     * @throws IllegalArgumentException when the value was not produced by this key, which is what a
     *                                  changed secret file or a hand-edited users file looks like
     */
    public String open(String sealedValue) {
        try {
            byte[] combined = Base64.getDecoder().decode(sealedValue);
            if (combined.length <= NONCE_BYTES) {
                throw new IllegalArgumentException("not a sealed value");
            }
            byte[] nonce = new byte[NONCE_BYTES];
            System.arraycopy(combined, 0, nonce, 0, NONCE_BYTES);
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, nonce));
            byte[] plain = cipher.doFinal(combined, NONCE_BYTES, combined.length - NONCE_BYTES);
            return new String(plain, StandardCharsets.UTF_8);
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            throw new IllegalArgumentException("this value was not sealed with this panel's key", e);
        }
    }

    /**
     * The key is a hash of the master secret rather than the secret itself: the secret file also signs
     * session tokens, and the two uses should not share key material.
     */
    private static byte[] deriveKey(byte[] masterSecret) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update("hydra/secret-box/v1".getBytes(StandardCharsets.UTF_8));
            digest.update(masterSecret);
            return java.util.Arrays.copyOf(digest.digest(), 32);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("this JVM has no SHA-256", e);
        }
    }
}