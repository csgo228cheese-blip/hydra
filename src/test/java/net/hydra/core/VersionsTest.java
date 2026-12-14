package net.hydra.core;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Version pickers offer the newest release as the default, and "newest" is not a string comparison:
 * as text, 1.9.4 beats 1.21.4 and a ten-year-old server becomes the recommended choice.
 */
class VersionsTest {

    @Test
    void aMinorOfTwentyOneIsNewerThanAMinorOfNine() {
        assertEquals(1, Integer.signum(Versions.compare("1.21.4", "1.9.4")));
        assertEquals(-1, Integer.signum(Versions.compare("1.9.4", "1.21.4")));
    }

    @Test
    void twoIsNewerThanTenIsWrongSoNumbersCompareAsNumbers() {
        assertEquals(1, Integer.signum(Versions.compare("1.20.10", "1.20.2")));
    }

    @Test
    void aMissingTrailingZeroIsTheSameRelease() {
        assertEquals(0, Versions.compare("1.21", "1.21.0"));
    }

    @Test
    void aPrereleaseSortsBeforeTheReleaseItPrecedes() {
        assertEquals(-1, Integer.signum(Versions.compare("21.1.0-beta", "21.1.0")));
        assertEquals(1, Integer.signum(Versions.compare("21.1.0", "21.1.0-beta")));
    }

    @Test
    void newestFirstPutsTheHighestVersionAtTheFront() {
        assertEquals(List.of("1.21.4", "1.21.1", "1.20.10", "1.20.2", "1.9.4"),
                Versions.newestFirst(List.of("1.9.4", "1.20.2", "1.21.4", "1.20.10", "1.21.1")));
    }

    @Test
    void theOriginalListIsNotModified() {
        List<String> versions = new java.util.ArrayList<>(List.of("1.9.4", "1.21.4"));
        Versions.newestFirst(versions);
        assertEquals(List.of("1.9.4", "1.21.4"), versions);
    }
}