package net.hydra.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/**
 * The published test vectors of RFC 4226 and RFC 6238, which are the only way to know that this
 * implementation agrees with the authenticator app in someone's pocket rather than merely with itself.
 */
class TotpTest {

    /** The ASCII secret both RFCs use for their vectors. */
    private static final byte[] RFC_SECRET = "12345678901234567890".getBytes(StandardCharsets.US_ASCII);

    @Test
    void theHotpVectorsFromRfc4226AllMatch() {
        String[] expected = {"755224", "287082", "359152", "969429", "338314", "254676", "287922", "162583",
                "399871", "520489"};
        for (int counter = 0; counter < expected.length; counter++) {
            assertEquals(expected[counter], Totp.hotp(RFC_SECRET, counter),
                    "RFC 4226 vector for counter " + counter);
        }
    }

    @Test
    void theTotpVectorsFromRfc6238MatchAsSixDigits() {
        // The RFC publishes eight digits; a six-digit code is the same value without its last two.
        assertEquals("287082", Totp.code(RFC_SECRET, 59));
        assertEquals("081804", Totp.code(RFC_SECRET, 1_111_111_109L));
        assertEquals("050471", Totp.code(RFC_SECRET, 1_111_111_111L));
        assertEquals("005924", Totp.code(RFC_SECRET, 1_234_567_890L));
        assertEquals("279037", Totp.code(RFC_SECRET, 2_000_000_000L));
        assertEquals("353130", Totp.code(RFC_SECRET, 20_000_000_000L));
    }

    @Test
    void aCodeIsAcceptedForOneStepEitherSideAndNotBeyond() {
        long now = 1_700_000_000L;
        String code = Totp.code(RFC_SECRET, now);

        assertTrue(Totp.verify(RFC_SECRET, code, now, 1));
        assertTrue(Totp.verify(RFC_SECRET, Totp.code(RFC_SECRET, now - 30), now, 1), "a phone that is behind");
        assertTrue(Totp.verify(RFC_SECRET, Totp.code(RFC_SECRET, now + 30), now, 1), "a phone that is ahead");
        assertFalse(Totp.verify(RFC_SECRET, Totp.code(RFC_SECRET, now - 90), now, 1));
        assertFalse(Totp.verify(RFC_SECRET, Totp.code(RFC_SECRET, now + 90), now, 1));
    }

    @Test
    void awrongOrMalformedCodeIsRefused() {
        long now = 1_700_000_000L;
        assertFalse(Totp.verify(RFC_SECRET, "000000", now, 1));
        assertFalse(Totp.verify(RFC_SECRET, "", now, 1));
        assertFalse(Totp.verify(RFC_SECRET, "12345", now, 1), "five digits is not a code");
        assertFalse(Totp.verify(RFC_SECRET, null, now, 1));
        assertFalse(Totp.verify(null, "123456", now, 1));
    }

    @Test
    void aSecretSurvivesTheRoundTripThroughBase32() {
        assertEquals("GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ", Totp.base32(RFC_SECRET));

        byte[] again = Totp.fromBase32("gezdgnbvgy3tqojqgezdgnbvgy3tqojq");
        assertEquals("12345678901234567890", new String(again, StandardCharsets.US_ASCII),
                "apps show the secret in upper case; people type it in lower case");
    }

    @Test
    void theUriAnAuthenticatorReadsCarriesEverythingItNeeds() {
        String uri = Totp.otpauthUri("HYDRA", "operator", RFC_SECRET);

        assertEquals("otpauth://totp/HYDRA:operator?secret=GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ"
                + "&issuer=HYDRA&algorithm=SHA1&digits=6&period=30", uri);
    }

    @Test
    void aFreshSecretIsLongEnoughAndDifferentEveryTime() {
        byte[] first = Totp.randomSecret();
        byte[] second = Totp.randomSecret();

        assertEquals(20, first.length);
        assertFalse(java.util.Arrays.equals(first, second), "a secret that repeats is not a secret");
        assertFalse(Totp.base32(first).contains("="), "apps dislike padding in the secret field");
    }
}