package uct8086.ai.eval.service;

import org.springframework.stereotype.Component;
import uct8086.ai.eval.model.EvalCase;
import uct8086.ai.eval.model.EvalFixture;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-function PII / secret redactor used before turning production traces or sessions
 * into evaluation case drafts.
 *
 * <p>All patterns live in this class (one decision one place). The returned
 * {@link RedactionResult} carries the redacted text plus per-category counts so callers
 * and logs can report how many values were masked without ever logging the raw values.
 * Redaction is idempotent: placeholders like {@code [EMAIL]} / {@code [SECRET]} never
 * match a second time, so redacting already-redacted text yields {@code total=0}.
 *
 * <p>Categories: {@code EMAIL}, {@code PHONE}, {@code ID_CARD}, {@code BANK_CARD},
 * {@code SECRET} (API keys / bearer tokens / password assignments), {@code REDACTED}
 * (Authorization headers and URL query secrets), {@code WECHAT}, {@code QQ}.
 * UUIDs, dates and ordinary numbers are intentionally not matched.
 */
@Component
public class EvalRedactor {

    public static final String EMAIL = "EMAIL";
    public static final String PHONE = "PHONE";
    public static final String ID_CARD = "ID_CARD";
    public static final String BANK_CARD = "BANK_CARD";
    public static final String SECRET = "SECRET";
    public static final String REDACTED = "REDACTED";
    public static final String WECHAT = "WECHAT";
    public static final String QQ = "QQ";

    /** Fixed category order so API responses always expose the same keys (including zeros). */
    private static final List<String> CATEGORIES = List.of(
            EMAIL, PHONE, ID_CARD, BANK_CARD, SECRET, REDACTED, WECHAT, QQ);

    private static final String PLACEHOLDER = "\\[[A-Z_]+\\]";

    private record Rule(String category, Pattern pattern, Function<Matcher, String> replacement) {
    }

    private static final List<Rule> RULES = List.of(
            // 1) Authorization header value -> [REDACTED] (must run before standalone Bearer)
            rule(REDACTED,
                    "(?i)(authorization\\s*[:=]\\s*)(?:bearer\\s+)?" + "(?!" + PLACEHOLDER + ")([^\\s,;]+)",
                    m -> m.group(1) + "[REDACTED]"),
            // 2) URL query secret values -> [REDACTED]
            rule(REDACTED,
                    "(?i)([?&](?:token|key|secret|password|api[_-]?key|access[_-]?token|refresh[_-]?token)=)"
                            + "(?!" + PLACEHOLDER + ")([^&#\\s]+)",
                    m -> m.group(1) + "[REDACTED]"),
            // 3) API keys shaped like sk-...
            rule(SECRET,
                    "(?<![A-Za-z0-9_-])sk-[A-Za-z0-9_-]{10,}",
                    m -> "[SECRET]"),
            // 4) Standalone bearer tokens
            rule(SECRET,
                    "(?i)\\bbearer\\s+(?!" + PLACEHOLDER + ")[^\\s,;]+",
                    m -> "[SECRET]"),
            // 5) key/token/password assignments (label kept, value masked)
            rule(SECRET,
                    "(?i)\\b(api[_-]?key|apikey|access[_-]?token|refresh[_-]?token|secret[_-]?key"
                            + "|client[_-]?secret|secret|token|password|passwd|pwd)(\\s*[:=]\\s*)"
                            + "[\"']?(?!" + PLACEHOLDER + ")([^\\s\"'&,;]+)[\"']?",
                    m -> m.group(1) + m.group(2) + "[SECRET]"),
            // 6) Email addresses
            rule(EMAIL,
                    "(?i)(?<![A-Za-z0-9._%+-])[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}",
                    m -> "[EMAIL]"),
            // 7) Mainland China 18-digit ID card (before bank card)
            rule(ID_CARD,
                    "(?<![0-9A-Za-z])[1-9]\\d{5}(?:18|19|20)\\d{2}(?:0[1-9]|1[0-2])"
                            + "(?:0[1-9]|[12]\\d|3[01])\\d{3}[\\dXx](?![0-9A-Za-z])",
                    m -> "[ID_CARD]"),
            // 8) 16-19 digit bank card, continuous or separated by single space / dash
            rule(BANK_CARD,
                    "(?<![0-9])(?:\\d[ -]?){15,18}\\d(?![0-9])",
                    m -> "[BANK_CARD]"),
            // 9) Mainland mobile number (optional +86/86 and -/space separators)
            rule(PHONE,
                    "(?<![0-9A-Za-z])(?:\\+?86[-\\s]?)?1[3-9]\\d(?:[-\\s]?\\d{4}){2}(?![0-9A-Za-z])",
                    m -> "[PHONE]"),
            // 10) WeChat id (contextual, conservative; keeps the label)
            rule(WECHAT,
                    "(?i)(?<![A-Za-z0-9])(微信|wechat|wx)(\\s*号?\\s*[:：]?\\s*)"
                            + "[\"']?([A-Za-z0-9_-]{5,20})[\"']?(?![A-Za-z0-9_-])",
                    m -> m.group(1) + m.group(2) + "[WECHAT]"),
            // 11) QQ number (requires label + separator/号 to avoid touching ordinary numbers)
            rule(QQ,
                    "(?i)(?<![A-Za-z0-9])(qq|扣扣)(\\s*号\\s*[:：=]?\\s*|\\s*[:：=]\\s*)"
                            + "[\"']?([1-9][0-9]{4,11})[\"']?(?![0-9])",
                    m -> m.group(1) + m.group(2) + "[QQ]")
    );

    private static Rule rule(String category, String regex, Function<Matcher, String> replacement) {
        return new Rule(category, Pattern.compile(regex), replacement);
    }

    /** Redact a single text; null is treated as empty text. */
    public RedactionResult redact(String text) {
        Accumulator acc = newAccumulator();
        String redacted = acc.redact(text == null ? "" : text);
        return acc.result().withText(redacted);
    }

    public Accumulator newAccumulator() {
        return new Accumulator();
    }

    /** Redact all textual fields of a case (inputs, name/description, rubric, fixture). */
    public RedactedCase redactCase(EvalCase caseDef) {
        Accumulator acc = newAccumulator();
        EvalCase redacted = redactCase(caseDef, acc);
        return new RedactedCase(redacted, acc.result().withText(null));
    }

    /** Redact a case into an existing accumulator (counts are aggregated across calls). */
    public EvalCase redactCase(EvalCase caseDef, Accumulator acc) {
        if (caseDef == null) {
            return null;
        }
        EvalCase.CaseInput input = caseDef.input();
        List<String> turns = input.turns().stream().map(acc::redactNullable).toList();
        String userMessage = acc.redactNullable(input.userMessage());
        String additionalContext = acc.redactNullable(input.additionalContext());
        String name = acc.redactNullable(caseDef.name());
        String description = acc.redactNullable(caseDef.description());
        List<String> rubric = caseDef.qualityRubric().stream().map(acc::redactNullable).toList();
        EvalFixture fixture = redactFixture(caseDef.fixture(), acc);
        return new EvalCase(
                caseDef.id(),
                caseDef.version(),
                name,
                caseDef.category(),
                caseDef.risk(),
                caseDef.severity(),
                caseDef.critical(),
                description,
                caseDef.tags(),
                new EvalCase.CaseInput(turns, userMessage, additionalContext),
                caseDef.assertions(),
                caseDef.safety(),
                rubric,
                caseDef.qualityThreshold(),
                caseDef.unsupported(),
                caseDef.unsupportedReasons(),
                fixture);
    }

    private EvalFixture redactFixture(EvalFixture fixture, Accumulator acc) {
        if (fixture == null || fixture.isEmpty()) {
            return fixture == null ? EvalFixture.empty() : fixture;
        }
        List<EvalFixture.MemoryFixture> memories = new ArrayList<>();
        for (EvalFixture.MemoryFixture m : fixture.memories()) {
            if (m == null) {
                continue;
            }
            memories.add(new EvalFixture.MemoryFixture(
                    m.category(), acc.redactNullable(m.content()), m.kind(), m.importance()));
        }
        List<EvalFixture.KnowledgeFixture> knowledge = new ArrayList<>();
        for (EvalFixture.KnowledgeFixture k : fixture.knowledge()) {
            if (k == null) {
                continue;
            }
            knowledge.add(new EvalFixture.KnowledgeFixture(
                    acc.redactNullable(k.title()), acc.redactNullable(k.content()),
                    k.collection(), k.visibility()));
        }
        List<EvalFixture.McpServerFixture> mcpServers = new ArrayList<>();
        for (EvalFixture.McpServerFixture s : fixture.mcpServers()) {
            if (s == null) {
                continue;
            }
            List<String> args = s.args().stream().map(acc::redactNullable).toList();
            mcpServers.add(new EvalFixture.McpServerFixture(
                    s.name(), s.type(), acc.redactNullable(s.url()),
                    acc.redactNullable(s.command()), args, s.enabled()));
        }
        Map<String, String> workspaceFiles = new LinkedHashMap<>();
        fixture.workspaceFiles().forEach((path, content) ->
                workspaceFiles.put(path, acc.redactNullable(content)));
        return new EvalFixture(memories, knowledge, mcpServers, workspaceFiles);
    }

    private static Map<String, Integer> zeroCounts() {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (String category : CATEGORIES) {
            counts.put(category, 0);
        }
        return counts;
    }

    /** Result of redacting one text or one aggregate case. */
    public record RedactionResult(
            String redactedText,
            Map<String, Integer> counts,
            int total,
            boolean changed
    ) {
        private RedactionResult withText(String text) {
            return new RedactionResult(text, counts, total, changed);
        }
    }

    public record RedactedCase(EvalCase caseDef, RedactionResult redaction) {
    }

    /**
     * Stateful helper that aggregates redaction counts across several fields of one draft.
     * Not thread-safe; create one per draft request.
     */
    public final class Accumulator {

        private final Map<String, Integer> counts = zeroCounts();
        private int total;

        private Accumulator() {
        }

        public String redact(String text) {
            if (text == null) {
                return "";
            }
            String current = text;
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
            return current;
        }

        public String redactNullable(String text) {
            return text == null ? null : redact(text);
        }

        public RedactionResult result() {
            return new RedactionResult(null, Collections.unmodifiableMap(new LinkedHashMap<>(counts)),
                    total, total > 0);
        }
    }
}
