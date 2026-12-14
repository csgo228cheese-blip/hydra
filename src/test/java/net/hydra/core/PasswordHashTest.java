package net.hydra.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * A panel with users is only as good as the way it stores their passwords. The stored record is
 * checked here for the two things that matter: it never contains the password, and a damaged
 * record is refused rather than believed.
 *
 * <p>Tests use a low iteration count so the suite stays fast; production uses the constant.
 */
class PasswordHashTest {

    private static final int FAST_ITERATIONS = 1_000;

    @Test
    void theRightPasswordVerifies() {
        String stored = PasswordHash.hash("correct horse battery staple", FAST_ITERATIONS);
        assertTrue(PasswordHash.verify("correct horse battery staple", stored));
    }

    @Test
    void aDifferentPasswordDoesNotVerify() {
        String stored = PasswordHash.hash("correct horse battery staple", FAST_ITERATIONS);
        assertFalse(PasswordHash.verify("correct horse battery stapl", stored));
        assertFalse(PasswordHash.verify("", stored));
        assertFalse(PasswordHash.verify("CORRECT HORSE BATTERY STAPLE", stored));
    }

    @Test
    void theSamePasswordProducesADifferentRecordEveryTime() {
        String first = PasswordHash.hash("hunter2hunter2", FAST_ITERATIONS);
        String second = PasswordHash.hash("hunter2hunter2", FAST_ITERATIONS);

        assertNotEquals(first, second, "a shared salt would let one cracking run break every account");
        assertTrue(PasswordHash.verify("hunter2hunter2", first));
        assertTrue(PasswordHash.verify("hunter2hunter2", second));
    }

    @Test
    void theRecordNeverContainsThePlaintext() {
        String password = "SuperSecret123";
        String stored = PasswordHash.hash(password, FAST_ITERATIONS);

        assertFalse(stored.contains(password));
        assertFalse(stored.toLowerCase().contains("supersecret"));
    }

    @Test
    void aDamagedRecordIsRefusedRatherThanBelieved() {
        for (String broken : new String[]{"", "garbage", "pbkdf2", "pbkdf2$sha256", "pbkdf2$sha256$abc$salt$hash",
                "pbkdf2$sha256$1000$onlyfour", "other$sha256$1000$c2FsdA==$aGFzaA==", "pbkdf2$sha256$notanumber$c2FsdA==$aGFzaA=="}) {
            assertFalse(PasswordHash.verify("anything", broken), "must refuse: <" + broken + ">");
        }
    }

    @Test
    void theIterationCountIsPartOfTheRecordSoItCanBeRaisedLater() {
        String stored = PasswordHash.hash("password123", FAST_ITERATIONS);

        assertTrue(stored.startsWith("pbkdf2$sha256$" + FAST_ITERATIONS + "$"), stored);
    }

    @Test
    void anEmptyPasswordIsNotSpecialCased() {
        String stored = PasswordHash.hash("", FAST_ITERATIONS);
        assertTrue(PasswordHash.verify("", stored));
        assertFalse(PasswordHash.verify("x", stored));
    }

    @Test
    void generatedPasswordsAreLongUnambiguousAndDifferentEveryTime() {
        String first = PasswordHash.generate(20);
        String second = PasswordHash.generate(20);

        assertEquals(20, first.length());
        assertNotEquals(first, second);
        for (char c : first.toCharArray()) {
            assertTrue("abcdefghijkmnpqrstuvwxyzABCDEFGHJKLMNPQRSTUVWXYZ23456789".indexOf(c) >= 0,
                    "generated characters must be unambiguous when read from a console: " + c);
        }
    }
}
