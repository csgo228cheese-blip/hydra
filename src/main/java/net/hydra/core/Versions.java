package net.hydra.core;

import java.util.ArrayList;
import java.util.List;

/**
 * Ordering for Minecraft-adjacent version strings, where "1.9.4" and "1.21.4" are not ordered by
 * text: compared as strings the ten-year-old release wins, and the picker offers the operator the
 * wrong default. Numbers compare as numbers, anything else lexically, and a missing segment counts
 * as zero so {@code 1.21} and {@code 1.21.0} are the same release.
 */
public final class Versions {

    private Versions() {
    }

    /** Sorts newest first. */
    public static List<String> newestFirst(List<String> versions) {
        List<String> sorted = new ArrayList<>(versions);
        sorted.sort((left, right) -> compare(right, left));
        return sorted;
    }

    /** Compares two version strings, numeric segment by numeric segment. */
    public static int compare(String left, String right) {
        String[] a = left.split("[.\\-_+]");
        String[] b = right.split("[.\\-_+]");
        int shared = Math.max(a.length, b.length);
        for (int i = 0; i < shared; i++) {
            String one = i < a.length ? a[i] : "";
            String other = i < b.length ? b[i] : "";
            int result = compareSegment(one, other);
            if (result != 0) {
                return result;
            }
        }
        return 0;
    }

    private static int compareSegment(String left, String right) {
        Long leftNumber = number(left);
        Long rightNumber = number(right);
        if (leftNumber != null && rightNumber != null) {
            return Long.compare(leftNumber, rightNumber);
        }
        // A purely numeric segment is a "release"; a suffix like "-beta" or "pre" sorts before it,
        // so 21.1.0 loses to 21.1.0 nothing and 21.1.0-beta loses to 21.1.0.
        if (leftNumber != null) {
            return right.isEmpty() ? 0 : 1;
        }
        if (rightNumber != null) {
            return left.isEmpty() ? 0 : -1;
        }
        return left.compareTo(right);
    }

    private static Long number(String segment) {
        if (segment.isEmpty()) {
            return 0L;
        }
        for (int i = 0; i < segment.length(); i++) {
            if (!Character.isDigit(segment.charAt(i))) {
                return null;
            }
        }
        try {
            return Long.parseLong(segment);
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
