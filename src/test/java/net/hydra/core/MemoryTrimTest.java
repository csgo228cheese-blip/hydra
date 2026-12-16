package net.hydra.core;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import org.junit.jupiter.api.Test;

/**
 * When a quiet panel is allowed to give its heap back.
 *
 * <p>A collection is a pause. It is worth paying when nobody is there, and it is not worth paying over a running
 * server's work or over an operator who is clicking. The numbers here are the whole policy, so they are pinned.
 */
class MemoryTrimTest {

    private static final long MB = 1024L * 1024L;
    private static final long QUIET = Duration.ofMinutes(10).toMillis();

    @Test
    void aQuietPanelHoldingSeveralTimesItsLiveSetIsTrimmed() {
        assertTrue(MemoryTrim.shouldTrim(15 * MB, 300 * MB, 0, QUIET));
    }

    @Test
    void aRunningServerIsNeverCollectedFor() {
        assertFalse(MemoryTrim.shouldTrim(15 * MB, 300 * MB, 1, QUIET),
                "the pause would be paid out of a running server's time");
    }

    @Test
    void aPanelSomebodyIsUsingIsNotTrimmed() {
        assertFalse(MemoryTrim.shouldTrim(15 * MB, 300 * MB, 0, Duration.ofMinutes(1).toMillis()));
    }

    @Test
    void aHeapThatIsAlreadySmallIsLeftAlone() {
        // 15 MB live, four times that plus the spare is 124 MB: 60 MB committed is not worth a pause.
        assertFalse(MemoryTrim.shouldTrim(15 * MB, 60 * MB, 0, QUIET));
    }

    @Test
    void anEmptyHeapIsNotTrimmed() {
        assertFalse(MemoryTrim.shouldTrim(0, 900 * MB, 0, QUIET));
    }

    @Test
    void theQuietWindowIsTheOneTheLauncherWaits() {
        assertTrue(MemoryTrim.shouldTrim(1 * MB, 900 * MB, 0, MemoryTrim.QUIET_MILLIS));
        assertFalse(MemoryTrim.shouldTrim(1 * MB, 900 * MB, 0, MemoryTrim.QUIET_MILLIS - 1));
    }

    @Test
    void trimmingAnswersWhatItGaveBack() {
        // The real JVM: this must run, and whatever it gives back is a number, not an exception.
        assertTrue(MemoryTrim.trim() >= 0);
        assertTrue(MemoryTrim.heap().getUsed() > 0);
    }
}