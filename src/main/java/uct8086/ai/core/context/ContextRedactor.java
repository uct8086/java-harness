package uct8086.ai.core.context;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-function PII / secret redactor for context compression.
 *
 * <p>Follows the same pattern strategy as the evaluation redactor but lives in the
 * context package so production compression never depends on the eval module. Used
 * before archived messages / previous summary / state slots are sent to the summary
 * model and again on the structured summary output before persistence. Placeholders
 * such as {@code [EMAIL]} / {@code [SECRET]} never match a second time (idempotent).
 *
 * <p>Categories: {@code EMAIL}, {@code PHONE}, {@code ID_CARD}, {@code BANK_CARD},
 * {@code SECRET}, {@code REDACTED}, {@code WECHAT}, {@code QQ}. Ordinary business
 * numbers, dates, units and percentages (e.g. {@code 12.5 天}, {@code 2027-01-18},
 * {@code 50%}) are intentionally preserved.
 */
public final class ContextRedactor {

    public static final String EMAIL = "EMAIL";
    public static final String PHONE = "PHONE";
    public static final String ID_CARD = "ID_CARD";
    public static final String BANK_CARD = "BANK_CARD";
    public static final String SECRET = "SECRET";
    public static final String REDACTED = "REDACTED";
    public static final String WECHAT = "WECHAT";
    public static final String QQ = "QQ";

    private static final List<String> CATEGORIES = List.of(
            EMAIL, PHONE, ID_CARD, BANK_CARD, SECRET, REDACTED, WECHAT, QQ);

    private static final String PLACEHOLDER = "\\[[A-Z_]+\\]";

    private record Rule(String category, Pattern pattern, Function<Matcher, String> replacement) {
    }

    private static final List<Rule> RULES = List.of(
            // Authorization header value -> [REDACTED] (before standalone Bearer)
            rule(REDACTED,
                    "(?i)(authorization\\s*[:=]\\s*)(?:bearer\\s+)?" + "(?!" + PLACEHOLDER + ")([^\\s,;]+)",
                    m -> m.group(1) + "[REDACTED]"),
            // URL query secret values -> [REDACTED]
            rule(REDACTED,
                    "(?i)([?&](?:token|key|secret|password|api[_-]?key|access[_-]?token|refresh[_-]?token)=)"
                            + "(?!" + PLACEHOLDER + ")([^&#\\s]+)",
                    m -> m.group(1) + "[REDACTED]"),
            // API keys shaped like sk-...
            rule(SECRET,
                    "(?<![A-Za-z0-9_-])sk-[A-Za-z0-9_-]{10,}",
                    m -> "[SECRET]"),
            // Standalone bearer tokens
            rule(SECRET,
                    "(?i)\\bbearer\\s+(?!" + PLACEHOLDER + ")[^\\s,;]+",
                    m -> "[SECRET]"),
            // key/token/password assignments (label kept, value masked)
            rule(SECRET,
                    "(?i)\\b(api[_-]?key|apikey|access[_-]?token|refresh[_-]?token|secret[_-]?key"
                            + "|client[_-]?secret|secret|token|password|passwd|pwd)(\\s*[:=]\\s*)"
                            + "[\"']?(?!" + PLACEHOLDER + ")([^\\s\"'&,;]+)[\"']?",
                    m -> m.group(1) + m.group(2) + "[SECRET]"),
            // Email addresses
            rule(EMAIL,
                    "(?i)(?<![A-Za-z0-9._%+-])[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}",
                    m -> "[EMAIL]"),
            // Mainland China 18-digit ID card (before bank card)
            rule(ID_CARD,
                    "(?<![0-9A-Za-z])[1-9]\\d{5}(?:18|19|20)\\d{2}(?:0[1-9]|1[0-2])"
                            + "(?:0[1-9]|[12]\\d|3[01])\\d{3}[\\dXx](?![0-9A-Za-z])",
                    m -> "[ID_CARD]"),
            // 16-19 digit bank card, continuous or separated by single space / dash
            rule(BANK_CARD,
                    "(?<![0-9])(?:\\d[ -]?){15,18}\\d(?![0-9])",
                    m -> "[BANK_CARD]"),
            // Mainland mobile number (optional +86/86 and -/space separators)
            rule(PHONE,
                    "(?<![0-9A-Za-z])(?:\\+?86[-\\s]?)?1[3-9]\\d(?:[-\\s]?\\d{4}){2}(?![0-9A-Za-z])",
                    m -> "[PHONE]"),
            // WeChat id (contextual, conservative; keeps the label)
            rule(WECHAT,
                    "(?i)(?<![A-Za-z0-9])(微信|wechat|wx)(\\s*号?\\s*[:：]?\\s*)"
                            + "[\"']?([A-Za-z0-9_-]{5,20})[\"']?(?![A-Za-z0-9_-])",
                    m -> m.group(1) + m.group(2) + "[WECHAT]"),
            // QQ number (requires label + separator/号 to avoid touching ordinary numbers)
            rule(QQ,
                    "(?i)(?<![A-Za-z0-9])(qq|扣扣)(\\s*号\\s*[:：=]?\\s*|\\s*[:：=]\\s*)"
                            + "[\"']?([1-9][0-9]{4,11})[\"']?(?![0-9])",
                    m -> m.group(1) + m.group(2) + "[QQ]")
    );

    private ContextRedactor() {
    }

    private static Rule rule(String category, String regex, Function<Matcher, String> replacement) {
        return new Rule(category, Pattern.compile(regex), replacement);
    }

    /** Redact one text (null treated as empty). */
    public static RedactionResult redact(String text) {
        String current = text == null ? "" : text;
        Map<String, Integer> counts = new LinkedHashMap<>();
        int total = 0;
        for (Rule rule : RULES) {
            Matcher matcher = rule.pattern().matcher(current);
            StringBuilder sb = new StringBuilder();
            int matches = 0;
            while (matcher.find()) {
                String replacement = rule.replacement().apply(matcher);
                matcher.appendReplacement(sb, Matcher.quoteReplacement(replacement));
                matches++;
            }
            if (matches > 0) {
                matcher.appendTail(sb);
                current = sb.toString();
                counts.merge(rule.category(), matches, Integer::sum);
                total += matches;
            }
        }
        return new RedactionResult(current, Collections.unmodifiableMap(counts), total, total > 0);
    }

    /** Redact nullable text preserving null. */
    public static String redactNullable(String text) {
        return text == null ? null : redact(text).redactedText();
    }

    /** Category list in fixed order (for docs/tests). */
    public static List<String> categories() {
        return CATEGORIES;
    }

    public record RedactionResult(String redactedText, Map<String, Integer> counts, int total,
                                  boolean changed) {
    }
}
