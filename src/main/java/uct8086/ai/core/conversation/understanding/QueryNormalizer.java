package uct8086.ai.core.conversation.understanding;

import java.text.Normalizer;
import java.util.regex.Pattern;

/**
 * Domain-agnostic query normalization used for analysis and fast-path decisions.
 *
 * <p>Operations (pure, no business vocabulary):
 * <ul>
 *   <li>Unicode NFKC (full-width letters/digits/symbols become their canonical form);</li>
 *   <li>full-width / half-width punctuation canonicalization
 *       ({@code ？?！!。.~～,，、;；:} → {@code ? ! . ~ , , ; :});</li>
 *   <li>whitespace collapsing;</li>
 *   <li>leading/trailing whitespace and punctuation removal.</li>
 * </ul>
 *
 * <p>The caller keeps the original {@code rawQuery} for history, logs and auditing;
 * normalization never overwrites it.
 */
public final class QueryNormalizer {

    private static final Pattern WHITESPACE = Pattern.compile("[\\s\\u3000]+");
    private static final String EDGE_PUNCTUATION = "?!.~,;:，。？！、～；：…";

    private QueryNormalizer() {
    }

    /**
     * Normalize {@code raw} for understanding / fast-path analysis. Never returns
     * {@code null}; {@code null}, blank or punctuation-only input yields {@code ""}.
     */
    public static String normalize(String raw) {
        if (raw == null) {
            return "";
        }
        String nfkc = Normalizer.normalize(raw, Normalizer.Form.NFKC);
        StringBuilder mapped = new StringBuilder(nfkc.length());
        for (int i = 0; i < nfkc.length(); i++) {
            char c = nfkc.charAt(i);
            mapped.append(switch (c) {
                case '\u3000', '\t', '\n', '\r' -> ' ';
                case '。', '…' -> '.';
                case '、' -> ',';
                case '？' -> '?';
                case '！' -> '!';
                case '～' -> '~';
                case '，' -> ',';
                case '；', ';' -> ';';
                case '：', ':' -> ':';
                case '“', '”' -> '"';
                case '‘', '’' -> '\'';
                default -> c;
            });
        }
        String s = WHITESPACE.matcher(mapped.toString()).replaceAll(" ").trim();
        int start = 0;
        int end = s.length();
        while (start < end && isEdgeChar(s.charAt(start))) {
            start++;
        }
        while (end > start && isEdgeChar(s.charAt(end - 1))) {
            end--;
        }
        s = s.substring(start, end);
        return WHITESPACE.matcher(s).replaceAll(" ").trim();
    }

    private static boolean isEdgeChar(char c) {
        return Character.isWhitespace(c) || c == '\u3000'
                || EDGE_PUNCTUATION.indexOf(c) >= 0;
    }
}
