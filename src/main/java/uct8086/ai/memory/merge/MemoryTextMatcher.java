package uct8086.ai.memory.merge;

import java.util.Locale;

/**
 * Deterministic text helpers for semantic dedupe/merge: compact comparison (ignoring
 * whitespace/punctuation/symbols) and containment decision.
 */
public final class MemoryTextMatcher {

    private static final int MIN_CONTAINMENT_CHARS = 2;

    private MemoryTextMatcher() {
    }

    /**
     * Lowercase and strip whitespace, punctuation and symbols so "出生于 1992 年。" and
     * "出生于1992年" compare equal.
     */
    public static String compact(String text) {
        if (text == null) {
            return "";
        }
        String lower = text.toLowerCase(Locale.ROOT);
        StringBuilder sb = new StringBuilder(lower.length());
        for (int i = 0; i < lower.length(); i++) {
            char c = lower.charAt(i);
            if (Character.isLetterOrDigit(c)) {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    /**
     * Whether either compacted text contains the other. Very short strings (a single
     * character / empty) never count as containment so "男" cannot swallow unrelated facts.
     */
    public static boolean containsEither(String a, String b) {
        String ca = compact(a);
        String cb = compact(b);
        if (ca.isEmpty() || cb.isEmpty()) {
            return false;
        }
        if (Math.min(ca.length(), cb.length()) < MIN_CONTAINMENT_CHARS) {
            return false;
        }
        return ca.contains(cb) || cb.contains(ca);
    }

    /**
     * Choose the more complete raw content of two candidates that contain each other: prefer
     * the longer raw text (ties keep {@code first}).
     */
    public static String richerContent(String first, String second) {
        if (first == null) {
            return second;
        }
        if (second == null) {
            return first;
        }
        return second.length() > first.length() ? second : first;
    }

    public static String truncate(String value, int max) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.length() <= max ? trimmed : trimmed.substring(0, max);
    }
}
