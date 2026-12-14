package net.hydra.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/**
 * A two-factor secret has to be read back to check a code, so it cannot be hashed - which makes the
 * encryption the only thing between a copied users file and an attacker who can generate valid codes.
 */
class SecretBoxTest {

    private static final byte[] KEY = "a master secret for the tests".getBytes(StandardCharsets.UTF_8);

    @Test
    void asecretSurvivesTheRoundTrip() {
        SecretBox box = new SecretBox(KEY);

        assertEquals("JBSWY3DPEHPK3PXP", box.open(box.seal("JBSWY3DPEHPK3PXP")));
    }

    @Test
    void theSealedValueDoesNotContainTheSecret() {
        String sealed = new SecretBox(KEY).seal("JBSWY3DPEHPK3PXP");

        assertFalse(sealed.contains("JBSWY3DPEHPK3PXP"), "the whole point is that it is not readable");
        assertFalse(sealed.contains("JBSWY"), sealed);
    }

    @Test
    void sealingTheSameSecretTwiceGivesDifferentValues() {
        SecretBox box = new SecretBox(KEY);

        assertNotEquals(box.seal("same"), box.seal("same"), "a nonce that repeats would leak equality");
        assertEquals("same", box.open(box.seal("same")));
        assertEquals("same", box.open(box.seal("same")));
    }

    @Test
    void anotherKeyCannotOpenIt() {
        String sealed = new SecretBox(KEY).seal("JBSWY3DPEHPK3PXP");

        SecretBox other = new SecretBox("a different panel secret".getBytes(StandardCharsets.UTF_8));

        assertThrows(IllegalArgumentException.class, () -> other.open(sealed));
    }

    @Test
    void tamperingIsDetectedRatherThanDecryptedIntoNonsense() {
        SecretBox box = new SecretBox(KEY);
        String sealed = box.seal("JBSWY3DPEHPK3PXP");
        String tampered = sealed.substring(0, sealed.length() - 4) + "AAAA";

        assertThrows(IllegalArgumentException.class, () -> box.open(tampered));
    }

    @Test
    void somethingThatWasNeverSealedIsRefused() {
        SecretBox box = new SecretBox(KEY);

        assertThrows(IllegalArgumentException.class, () -> box.open("not base64 at all"));
        assertThrows(IllegalArgumentException.class, () -> box.open(""));
        assertThrows(IllegalArgumentException.class, () -> box.open("AAAA"));
    }

    @Test
    void anEmptySecretCanStillBeSealedAndOpened() {
        SecretBox box = new SecretBox(KEY);
        assertEquals("", box.open(box.seal("")));
    }
}