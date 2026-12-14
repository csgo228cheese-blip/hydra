package net.hydra.core;

import java.time.Duration;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * The five fields of a cron expression, and when they next come round.
 *
 * <p>Schedules are evaluated in UTC, because that is what the interface promises the operator ("Cron
 * (UTC)") and what a restart at 04:00 has to mean when the host is in another timezone.
 *
 * <p>Supported: {@code *}, a number, a range ({@code 1-5}), a list ({@code 1,3,5}), a step ({@code *}{@code /15})
 * and a range with a step ({@code 10-40/10}). Day-of-week is 0-7 with both 0 and 7 meaning Sunday, the way
 * every cron does it. Anything else is refused at the point it is written, not at 04:00 when it should have
 * run.
 */
public final class Cron {

    private final String minute;
    private final String hour;
    private final String dayOfMonth;
    private final String month;
    private final String dayOfWeek;
    private final String source;

    private Cron(String minute, String hour, String dayOfMonth, String month, String dayOfWeek, String source) {
        this.minute = minute;
        this.hour = hour;
        this.dayOfMonth = dayOfMonth;
        this.month = month;
        this.dayOfWeek = dayOfWeek;
        this.source = source;
    }

    /**
     * @throws IllegalArgumentException when a field cannot be read, naming the field so the operator can fix
     *                                  it without guessing
     */
    public static Cron of(String expression) {
        if (expression == null || expression.isBlank()) {
            throw new IllegalArgumentException("a schedule needs a cron expression");
        }
        String[] fields = expression.trim().split("\\s+");
        if (fields.length != 5) {
            throw new IllegalArgumentException(
                    "a cron expression has five fields (minute hour day-of-month month day-of-week), not "
                            + fields.length + ": <" + expression + ">");
        }
        validate(fields[0], 0, 59, "minute", expression);
        validate(fields[1], 0, 23, "hour", expression);
        validate(fields[2], 1, 31, "day-of-month", expression);
        validate(fields[3], 1, 12, "month", expression);
        validate(fields[4], 0, 7, "day-of-week", expression);
        return new Cron(fields[0], fields[1], fields[2], fields[3], fields[4], expression.trim());
    }

    public String expression() {
        return source;
    }

    /** True when this expression's fields all match the given moment, which is read in UTC. */
    public boolean matches(ZonedDateTime moment) {
        ZonedDateTime utc = moment.withZoneSameInstant(ZoneOffset.UTC);
        return fieldMatches(minute, utc.getMinute(), 0, 59)
                && fieldMatches(hour, utc.getHour(), 0, 23)
                && fieldMatches(dayOfMonth, utc.getDayOfMonth(), 1, 31)
                && fieldMatches(month, utc.getMonthValue(), 1, 12)
                && dayOfWeekMatches(utc);
    }

    /**
     * The next moment this expression matches, strictly after {@code from}, or null when it does not come
     * round within a year (which a valid expression never does, but a future one might).
     */
    public ZonedDateTime next(ZonedDateTime from) {
        ZonedDateTime candidate = from.withZoneSameInstant(ZoneOffset.UTC).plusMinutes(1).withSecond(0).withNano(0);
        ZonedDateTime limit = candidate.plusYears(1);
        while (candidate.isBefore(limit)) {
            if (matches(candidate)) {
                return candidate;
            }
            candidate = candidate.plusMinutes(1);
        }
        return null;
    }

    /** The same, from now. */
    public ZonedDateTime nextFromNow() {
        return next(ZonedDateTime.now(ZoneOffset.UTC));
    }

    /** How long until the next run, for a caller that wants to say "in 3 hours". */
    public Duration untilNext(ZonedDateTime from) {
        ZonedDateTime next = next(from);
        return next == null ? Duration.ZERO : Duration.between(from.withZoneSameInstant(ZoneOffset.UTC), next);
    }

    private boolean dayOfWeekMatches(ZonedDateTime utc) {
        // java.time numbers Monday 1 .. Sunday 7; cron numbers Sunday 0 .. Saturday 6, with 7 also Sunday.
        int cronDay = utc.getDayOfWeek().getValue() % 7;
        for (int value : expand(dayOfWeek, 0, 7)) {
            if (value == cronDay || (value == 7 && cronDay == 0)) {
                return true;
            }
        }
        return false;
    }

    private static boolean fieldMatches(String field, int value, int min, int max) {
        for (int candidate : expand(field, min, max)) {
            if (candidate == value) {
                return true;
            }
        }
        return false;
    }

    /** Every value a field can take, expanded from stars, ranges, steps and lists. */
    static List<Integer> expand(String field, int min, int max) {
        List<Integer> values = new ArrayList<>();
        for (String part : field.split(",")) {
            String piece = part.trim();
            if (piece.isEmpty()) {
                continue;
            }
            int step = 1;
            int slash = piece.indexOf('/');
            if (slash >= 0) {
                String stepText = piece.substring(slash + 1);
                piece = piece.substring(0, slash);
                step = parseNumber(stepText, "step");
            }
            int from = min;
            int to = max;
            if (!"*".equals(piece)) {
                int dash = piece.indexOf('-');
                if (dash > 0) {
                    from = parseNumber(piece.substring(0, dash), "range start");
                    to = parseNumber(piece.substring(dash + 1), "range end");
                } else {
                    from = parseNumber(piece, "value");
                    to = slash >= 0 ? max : from;
                }
            }
            for (int value = Math.max(from, min); value <= Math.min(to, max); value += Math.max(1, step)) {
                values.add(value);
            }
        }
        return values;
    }

    private static void validate(String field, int min, int max, String name, String expression) {
        List<Integer> values;
        try {
            values = expand(field, min, max);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("the " + name + " field of <" + expression + "> cannot be read: "
                    + e.getMessage(), e);
        }
        if (values.isEmpty()) {
            throw new IllegalArgumentException("the " + name + " field of <" + expression + "> matches nothing");
        }
        for (String part : field.split(",")) {
            String piece = part.contains("/") ? part.substring(0, part.indexOf('/')) : part;
            if ("*".equals(piece) || piece.isBlank()) {
                continue;
            }
            for (String bound : piece.split("-")) {
                int value = parseNumber(bound, name + " field");
                if (value < min || value > max) {
                    throw new IllegalArgumentException("the " + name + " field of <" + expression
                            + "> must be within " + min + ".." + max + ", but contains " + value);
                }
            }
        }
    }

    private static int parseNumber(String text, String what) {
        try {
            return Integer.parseInt(text.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("the " + what + " of a cron expression is not a number: <" + text + ">");
        }
    }

    @Override
    public String toString() {
        return source;
    }
}