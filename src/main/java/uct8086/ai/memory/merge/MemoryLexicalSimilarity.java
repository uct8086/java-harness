package uct8086.ai.memory.merge;

import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Deterministic lexical similarity for maintenance candidate supplement.
 *
 * <p>Normalizes text (lowercase, strips whitespace/punctuation/symbols), then represents
 * CJK runs as overlapping character bigrams (single CJK character kept as-is) and
 * Latin/digit runs as lowercase tokens (length &gt;= 2). Similarity is the Dice coefficient
 * {@code 2*|A∩B| / (|A|+|B|)} over those feature sets. Pure helper, no Spring dependencies.
 */
public final class MemoryLexicalSimilarity {

    private MemoryLexicalSimilarity() {
    }

    public static Set<String> features(String text) {
        Set<String> features = new HashSet<>();
        if (text == null || text.isBlank()) {
            return features;
        }
        String lower = text.toLowerCase(Locale.ROOT);
        StringBuilder cjkRun = new StringBuilder();
        StringBuilder wordRun = new StringBuilder();
        for (int i = 0; i < lower.length(); i++) {
            char c = lower.charAt(i);
            if (isCjk(c)) {
                flushWord(wordRun, features);
                cjkRun.append(c);
            } else if (Character.isLetterOrDigit(c)) {
                flushCjk(cjkRun, features);
                wordRun.append(c);
            } else {
                flushCjk(cjkRun, features);
                flushWord(wordRun, features);
            }
        }
        flushCjk(cjkRun, features);
        flushWord(wordRun, features);
        return features;
    }

    /**
     * Dice similarity of the normalized feature sets in {@code 0..1}; null/blank/unrelated
     * texts return {@code 0.0}.
     */
    public static double dice(String a, String b) {
        return dice(features(a), features(b));
    }

    public static double dice(Set<String> fa, Set<String> fb) {
        if (fa == null || fb == null || fa.isEmpty() || fb.isEmpty()) {
            return 0.0;
        }
        int intersection = 0;
        for (String feature : fa) {
            if (fb.contains(feature)) {
                intersection++;
            }
        }
        if (intersection == 0) {
            return 0.0;
        }
        return (2.0 * intersection) / (fa.size() + fb.size());
    }

    private static void flushCjk(StringBuilder run, Set<String> features) {
        int len = run.length();
        if (len <= 0) {
            return;
        }
        if (len == 1) {
            features.add("c:" + run.charAt(0));
        } else {
            for (int i = 0; i + 2 <= len; i++) {
                features.add("c:" + run.substring(i, i + 2));
            }
        }
        run.setLength(0);
    }

    private static void flushWord(StringBuilder run, Set<String> features) {
        int len = run.length();
        if (len >= 2) {
            features.add("w:" + run);
        }
        run.setLength(0);
    }

    private static boolean isCjk(char c) {
        return c >= '\u4e00' && c <= '\u9fff';
    }
}
