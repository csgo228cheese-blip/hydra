package net.hydra.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Cron expressions, which a schedule lives or dies by.
 *
 * <p>The interface tells the operator "Cron (UTC)", so the tests are all in UTC, and the cases that matter
 * are the ones people actually write: every N minutes, a fixed time of day, a day of the week.
 */
class CronTest {

    private static ZonedDateTime utc(int year, int month, int day, int hour, int minute) {
        return ZonedDateTime.of(year, month, day, hour, minute, 0, 0, ZoneOffset.UTC);
    }

    @Test
    void everyFiveMinutesMatchesTheRightMinutes() {
        Cron cron = Cron.of("*/5 * * * *");

        assertTrue(cron.matches(utc(2026, 12, 12, 4, 15)));
        assertTrue(cron.matches(utc(2026, 12, 12, 4, 0)));
        assertFalse(cron.matches(utc(2026, 12, 12, 4, 17)));
    }

    @Test
    void aFixedTimeOfDayMatchesOnceADay() {
        Cron cron = Cron.of("0 4 * * *");

        assertTrue(cron.matches(utc(2026, 12, 12, 4, 0)), "04:00 UTC, as the operator wrote it");
        assertFalse(cron.matches(utc(2026, 12, 12, 4, 1)));
        assertFalse(cron.matches(utc(2026, 12, 12, 5, 0)));
    }

    @Test
    void theFirstOfTheMonthAndMondaysAreSupported() {
        assertTrue(Cron.of("30 3 1 * *").matches(utc(2027, 1, 1, 3, 30)));
        assertFalse(Cron.of("30 3 1 * *").matches(utc(2027, 1, 2, 3, 30)));
        // 2026-12-14 is a Monday: java.time says 1, cron says 1 as well (Sunday is 0).
        assertTrue(Cron.of("0 0 * * 1").matches(utc(2026, 12, 14, 0, 0)));
        assertFalse(Cron.of("0 0 * * 1").matches(utc(2026, 12, 15, 0, 0)));
    }

    @Test
    void sundayCanBeWrittenAsZeroOrAsSeven() {
        // 2026-12-13 is a Sunday.
        assertTrue(Cron.of("0 12 * * 0").matches(utc(2026, 12, 13, 12, 0)));
        assertTrue(Cron.of("0 12 * * 7").matches(utc(2026, 12, 13, 12, 0)));
        assertFalse(Cron.of("0 12 * * 0").matches(utc(2026, 12, 14, 12, 0)));
    }

    @Test
    void listsRangesAndStepsAllExpand() {
        assertEquals(List.of(0, 15, 30, 45), Cron.expand("*/15", 0, 59));
        assertEquals(List.of(1, 3, 5), Cron.expand("1,3,5", 0, 59));
        assertEquals(List.of(10, 20, 30), Cron.expand("10-30/10", 0, 59));
        assertEquals(List.of(0, 1, 2), Cron.expand("0-2", 0, 59));
        assertEquals(60, Cron.expand("*", 0, 59).size());
    }

    @Test
    void aStepInsideARangeStopsAtTheRangeNotAtTheMaximum() {
        assertEquals(List.of(45, 52), Cron.expand("45-52/7", 0, 59));
    }

    @Test
    void theNextRunIsStrictlyAfterTheMomentItIsAskedFrom() {
        Cron cron = Cron.of("0 4 * * *");

        ZonedDateTime next = cron.next(utc(2026, 12, 12, 4, 0));

        assertEquals(utc(2026, 12, 13, 4, 0), next, "a schedule that has just run waits for tomorrow");
        assertEquals(Duration.ofHours(24), cron.untilNext(utc(2026, 12, 12, 4, 0)));
        assertNotNull(cron.nextFromNow());
    }

    @Test
    void aWeekdayISayIsTwoDaysAway() {
        Cron cron = Cron.of("0 9 * * 3");

        ZonedDateTime next = cron.next(utc(2026, 12, 14, 12, 0));

        assertEquals(java.time.DayOfWeek.WEDNESDAY, next.getDayOfWeek());
        assertEquals(utc(2026, 12, 16, 9, 0), next);
    }

    @Test
    void anExpressionTheOperatorGotWrongIsRefusedWithTheFieldNamed() {
        IllegalArgumentException wrongFields = assertThrows(IllegalArgumentException.class, () -> Cron.of("0 4 *"));
        assertTrue(wrongFields.getMessage().contains("five fields"), wrongFields.getMessage());

        IllegalArgumentException outOfRange = assertThrows(IllegalArgumentException.class,
                () -> Cron.of("0 99 * * *"));
        assertTrue(outOfRange.getMessage().contains("hour"), outOfRange.getMessage());

        IllegalArgumentException notANumber = assertThrows(IllegalArgumentException.class,
                () -> Cron.of("0 four * * *"));
        assertTrue(notANumber.getMessage().contains("hour"), notANumber.getMessage());

        assertThrows(IllegalArgumentException.class, () -> Cron.of(""));
        assertThrows(IllegalArgumentException.class, () -> Cron.of(null));
    }

    @Test
    void everyMinuteIsTheCommonCaseForATestOrAQuickJob() {
        Cron cron = Cron.of("* * * * *");

        assertTrue(cron.matches(utc(2026, 12, 12, 0, 0)));
        assertTrue(cron.matches(utc(2026, 12, 12, 23, 59)));
        assertEquals(utc(2026, 12, 12, 4, 1), cron.next(utc(2026, 12, 12, 4, 0)));
    }
}