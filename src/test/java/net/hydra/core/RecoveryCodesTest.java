package net.hydra.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Recovery codes for a phone that is lost, and the rules that make them safe to hand out.
 *
 * <p>They are password-equivalent, so they are stored hashed and each one works once. The alphabet
 * leaves out the characters people mistype (0/O, 1/I/L), because these get written on paper.
 */
class RecoveryCodesTest {

    @Test
    void eightCodesAreGeneratedAndNoneRepeats() {
        List<String> codes = RecoveryCodes.generate();

        assertEquals(8, codes.size());
        assertEquals(8, new HashSet<>(codes).size(), "a repeated code is one fewer way back in");
    }

    @Test
    void everyCodeIsTypableAndLongEnough() {
        for (String code : RecoveryCodes.generate()) {
            assertEquals(RecoveryCodes.LENGTH, code.length());
            for (char character : code.toCharArray()) {
                assertTrue(RecoveryCodes.ALPHABET.indexOf(character) >= 0,
                        "the alphabet leaves out characters people confuse: " + character);
            }
        }
    }

    @Test
    void differentPeopleGetDifferentCodes() {
        Set<String> all = new HashSet<>();
        for (int i = 0; i < 8; i++) {
            all.addAll(RecoveryCodes.generate());
        }
        assertTrue(all.size() > 55, "64 codes with few collisions: " + all.size());
    }

    @Test
    void theStoredFormIsAHashAndNotTheCode() {
        String code = RecoveryCodes.generate().get(0);
        String stored = RecoveryCodes.hash(code);

        assertFalse(stored.contains(code));
        assertEquals(64, stored.length(), "SHA-256 in hex");
        assertEquals(stored, RecoveryCodes.hash(code), "and it verifies the same way every time");
    }

    @Test
    void theSameCodeInDifferentCasesHasTheSameHash() {
        String code = RecoveryCodes.generate().get(0);

        assertEquals(RecoveryCodes.hash(code), RecoveryCodes.hash(code.toLowerCase(java.util.Locale.ROOT)));
    }

    @Test
    void typingItWithDashesOrSpacesStillWorks() {
        String code = RecoveryCodes.generate().get(0);
        String withSpaces = code.substring(0, 5) + "-" + code.substring(5).toLowerCase(java.util.Locale.ROOT);

        assertEquals(RecoveryCodes.hash(code), RecoveryCodes.hash(withSpaces),
                "people copy these off paper, so the harmless characters in between are ignored");
    }

    @Test
    void aDifferentCodeDoesNotShareAHash() {
        List<String> codes = RecoveryCodes.generate();

        assertNotEquals(RecoveryCodes.hash(codes.get(0)), RecoveryCodes.hash(codes.get(1)));
    }
}