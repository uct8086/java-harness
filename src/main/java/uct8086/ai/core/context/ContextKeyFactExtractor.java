package uct8086.ai.core.context;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-function deterministic key-fact extractor and validator used before/after the
 * summary LLM call.
 *
 * <p>Heuristic boundary (documented in docs/context-compression.md): extraction is
 * regex/clause based, not semantic. It captures:
 * <ul>
 *   <li>{@code DATE}: YYYY-MM-DD / YYYY年M月D日 / M月D日 / HH:MM times; canonical
 *       {@code yyyy-MM-dd}/{@code MM-dd} forms make {@code 2027年1月18号} and
 *       {@code 2027-01-18} equivalent during validation;</li>
 *   <li>{@code NUMBER}: numbers with units / percentages / currency / counts
 *       (e.g. {@code 12.5天}, {@code 50%}, {@code ¥300}, {@code 第3条});</li>
 *   <li>{@code PERMISSION}: clauses containing permission/security keywords
 *       (权限/授权/禁止/仅限/必须/...);</li>
 *   <li>{@code CONSTRAINT}: clauses containing 口径/规则/定义/标准/约定 etc.;</li>
 *   <li>{@code ID}: UUIDs, versions, labeled ids, long digit ids;</li>
 *   <li>{@code PATH}: file paths / artifact / tool result pointers;</li>
 *   <li>{@code SLOT}: confirmed structured {@code ConversationState.slots} values.</li>
 * </ul>
 * Ordinary prose without numbers/dates/permissions/ids/paths is not extracted.
 * Extraction is bounded by {@code maxFacts} and deduplicated by normalized value.
 */
public final class ContextKeyFactExtractor {

    public static final String NUMBER = "NUMBER";
    public static final String DATE = "DATE";
    public static final String PERMISSION = "PERMISSION";
    public static final String CONSTRAINT = "CONSTRAINT";
    public static final String ID = "ID";
    public static final String PATH = "PATH";
    public static final String SLOT = "SLOT";

    /** Fact types that must always be fully retained regardless of configured ratio. */
    public static final Set<String> CRITICAL_TYPES = Set.of(NUMBER, DATE, PERMISSION);

    private static final int MAX_FACT_CHARS = 200;
    private static final int MAX_CLAUSE_CHARS = 160;

    private static final String STRIP_PUNCT = "，,。；;、:：!！?？()（）[]【】{}<>《》\"“”'‘’`*";

    private static final Pattern DATE_PATTERN = Pattern.compile(
            "(?:\\d{4}\\s*[-/.年]\\s*\\d{1,2}\\s*[-/.月]\\s*\\d{1,2}\\s*[日号]?"
                    + "|\\d{4}\\s*年\\s*\\d{1,2}\\s*月"
                    + "|\\d{1,2}\\s*月\\s*\\d{1,2}\\s*[日号])");
    private static final Pattern TIME_PATTERN = Pattern.compile(
            "(?<!\\d)\\d{1,2}:\\d{2}(?::\\d{2})?(?!\\d)");
    private static final Pattern NUMBER_PATTERN = Pattern.compile(
            "(?:[¥￥$]\\s*\\d+(?:\\.\\d+)?"
                    + "|(?<![A-Za-z0-9_.])\\d+(?:\\.\\d+)?\\s*(?:%|％|天|日|小时|分钟|秒钟|周|个月|月|年"
                    + "|元|万元|块|次|个|条|人|份|页|GB|MB|KB|ms|s|公里|km|kg|g|mg|ml|L)(?![A-Za-z0-9_])"
                    + "|第\\s*\\d+\\s*[条章节项])",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern PERMISSION_KEYWORDS = Pattern.compile(
            "(?i)(权限|授权|禁止|不得|不允许|只能|仅限|仅可|必须|安全规则|安全约束|敏感信息|脱敏"
                    + "|permission|forbidden|must not|not allowed|read[-_ ]?only|deny"
                    + "|whitelist|blacklist|白名单|黑名单)");
    private static final Pattern CONSTRAINT_KEYWORDS = Pattern.compile(
            "(?i)(口径|规则|定义|标准|约定|默认|统一按|不得修改|不得更改|必须按)");
    private static final Pattern SENTENCE_SPLIT = Pattern.compile("[。！？!?;；\\n\\r]+");

    private static final List<Pattern> ID_PATTERNS = List.of(
            Pattern.compile("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}"),
            Pattern.compile("(?i)(?:版本|version)\\s*[:=：]?\\s*v?\\d+(?:\\.\\d+)*"),
            Pattern.compile("\\b[A-Z]{2,10}[-_]\\d{2,}(?:[-_]\\d+)*\\b"),
            Pattern.compile("(?i)(?:\\b(?:id|no\\.?)\\b|工单号|订单号|编号)\\s*[:：#=]?\\s*([A-Za-z0-9_-]{3,})"),
            Pattern.compile("\\bv\\d+\\.\\d+(?:\\.\\d+)*\\b"),
            Pattern.compile("(?<!\\d)\\d{6,}(?!\\d)"));

    private static final List<Pattern> PATH_PATTERNS = List.of(
            Pattern.compile("[A-Za-z]:\\\\[^\\s，。；;、\"'<>|]+"),
            Pattern.compile("(?:^|[\\s(（\\[【\"'`])((?:\\.{0,2}/)?[A-Za-z0-9_.-]+(?:/[A-Za-z0-9_.-]+)+)"),
            Pattern.compile("\\b[\\w.-]+\\.(?:java|md|ya?ml|json|sql|txt|js|ts|vue|py|sh|ps1|xml|html|css|properties)\\b"),
            Pattern.compile("\\b(?:artifact|tool|file|trace|message|session):[A-Za-z0-9_./:#-]+"));

    private static final Pattern CANON_DATE = Pattern.compile(
            "(\\d{4})\\s*[-/.年]\\s*(\\d{1,2})(?:\\s*[-/.月]\\s*(\\d{1,2})\\s*[日号]?)?");
    private static final Pattern CANON_MD = Pattern.compile("(\\d{1,2})\\s*月\\s*(\\d{1,2})\\s*[日号]");

    private ContextKeyFactExtractor() {
    }

    /**
     * Extract deterministic key facts in a stable priority order:
     * previous pinned facts, structured state slots, new archive messages, previous
     * summary text. Deduplicated by normalized value and capped at {@code maxFacts}.
     */
    public static List<ContextKeyFact> extract(List<String> archiveTexts,
                                               List<String> previousPinnedFacts,
                                               String previousSummaryText,
                                               List<String> slotValues,
                                               int maxFacts) {
        int cap = maxFacts <= 0 ? 40 : maxFacts;
        LinkedHashMap<String, ContextKeyFact> facts = new LinkedHashMap<>();
        if (previousPinnedFacts != null) {
            for (String pinned : previousPinnedFacts) {
                addTextFacts(pinned, facts, cap);
                if (facts.size() >= cap) {
                    break;
                }
            }
        }
        if (facts.size() < cap && slotValues != null) {
            for (String slotValue : slotValues) {
                addFact(facts, cap, SLOT, slotValue, null);
                if (facts.size() >= cap) {
                    break;
                }
            }
        }
        if (facts.size() < cap && archiveTexts != null) {
            for (String text : archiveTexts) {
                addTextFacts(text, facts, cap);
                if (facts.size() >= cap) {
                    break;
                }
            }
        }
        if (facts.size() < cap && previousSummaryText != null && !previousSummaryText.isBlank()) {
            addTextFacts(previousSummaryText, facts, cap);
        }
        return List.copyOf(facts.values());
    }

    /**
     * Validate that the summary retained the extracted key facts.
     *
     * <p>Match rule: normalized containment in summary text/json/pinned facts, or
     * canonical date equality. Critical types ({@code NUMBER/DATE/PERMISSION}) must be
     * 100% retained; overall retention must be at least {@code minRatio}.
     */
    public static ValidationResult validate(List<ContextKeyFact> expected,
                                            String summaryText,
                                            String summaryJson,
                                            List<String> pinnedFacts,
                                            double minRatio) {
        if (expected == null || expected.isEmpty()) {
            return new ValidationResult(true, 1.0, 0, 0, List.of());
        }
        StringBuilder joined = new StringBuilder();
        if (summaryText != null) {
            joined.append(summaryText).append('\n');
        }
        if (summaryJson != null) {
            joined.append(summaryJson).append('\n');
        }
        if (pinnedFacts != null) {
            for (String pinned : pinnedFacts) {
                joined.append(pinned).append('\n');
            }
        }
        String blob = normalize(joined.toString());
        Set<String> summaryDates = canonicalDates(joined.toString());
        List<ContextKeyFact> missing = new ArrayList<>();
        int retained = 0;
        boolean criticalMissing = false;
        for (ContextKeyFact fact : expected) {
            boolean present = !fact.normalized().isEmpty() && blob.contains(fact.normalized());
            if (!present && fact.canonical() != null) {
                present = summaryDates.contains(fact.canonical());
            }
            if (present) {
                retained++;
            } else {
                missing.add(fact);
                if (fact.critical()) {
                    criticalMissing = true;
                }
            }
        }
        double ratio = (double) retained / (double) expected.size();
        double threshold = minRatio > 0.0 && minRatio <= 1.0 ? minRatio : 1.0;
        boolean passed = !criticalMissing && ratio + 1e-9 >= threshold;
        return new ValidationResult(passed, ratio, expected.size(), retained, List.copyOf(missing));
    }

    /** Public normalization used for containment matching (NFKC, lowercase, no spaces/punctuation). */
    public static String normalize(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        String normalized = Normalizer.normalize(text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        StringBuilder sb = new StringBuilder(normalized.length());
        for (int i = 0; i < normalized.length(); i++) {
            char c = normalized.charAt(i);
            if (Character.isWhitespace(c)) {
                continue;
            }
            if (STRIP_PUNCT.indexOf(c) >= 0) {
                continue;
            }
            sb.append(c);
        }
        return sb.toString();
    }

    public static String canonicalDate(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        Matcher full = CANON_DATE.matcher(text);
        if (full.find()) {
            int y = Integer.parseInt(full.group(1));
            int m = Integer.parseInt(full.group(2));
            if (full.group(3) != null) {
                int d = Integer.parseInt(full.group(3));
                return String.format(Locale.ROOT, "%04d-%02d-%02d", y, m, d);
            }
            return String.format(Locale.ROOT, "%04d-%02d", y, m);
        }
        Matcher md = CANON_MD.matcher(text);
        if (md.find()) {
            int m = Integer.parseInt(md.group(1));
            int d = Integer.parseInt(md.group(2));
            return String.format(Locale.ROOT, "%02d-%02d", m, d);
        }
        return null;
    }

    private static Set<String> canonicalDates(String text) {
        if (text == null || text.isBlank()) {
            return Set.of();
        }
        Set<String> dates = new LinkedHashSet<>();
        Matcher full = CANON_DATE.matcher(text);
        while (full.find()) {
            int y = Integer.parseInt(full.group(1));
            int m = Integer.parseInt(full.group(2));
            if (full.group(3) != null) {
                int d = Integer.parseInt(full.group(3));
                dates.add(String.format(Locale.ROOT, "%04d-%02d-%02d", y, m, d));
            } else {
                dates.add(String.format(Locale.ROOT, "%04d-%02d", y, m));
            }
        }
        Matcher md = CANON_MD.matcher(text);
        while (md.find()) {
            int m = Integer.parseInt(md.group(1));
            int d = Integer.parseInt(md.group(2));
            dates.add(String.format(Locale.ROOT, "%02d-%02d", m, d));
        }
        return dates;
    }

    private static void addTextFacts(String text, LinkedHashMap<String, ContextKeyFact> facts, int cap) {
        if (text == null || text.isBlank() || facts.size() >= cap) {
            return;
        }
        // 1) dates + times (masked before numeric extraction so date parts are not re-counted)
        StringBuilder masked = new StringBuilder(text);
        Matcher dateMatcher = DATE_PATTERN.matcher(text);
        while (dateMatcher.find() && facts.size() < cap) {
            String value = dateMatcher.group().trim();
            addFact(facts, cap, DATE, value, canonicalDate(value));
            blank(masked, dateMatcher.start(), dateMatcher.end());
        }
        Matcher timeMatcher = TIME_PATTERN.matcher(text);
        while (timeMatcher.find() && facts.size() < cap) {
            if (isBlankRange(masked, timeMatcher.start(), timeMatcher.end())) {
                continue;
            }
            addFact(facts, cap, DATE, timeMatcher.group().trim(), null);
            blank(masked, timeMatcher.start(), timeMatcher.end());
        }
        String withoutDates = masked.toString();

        // 2) numbers with units / percentages / amounts
        Matcher numberMatcher = NUMBER_PATTERN.matcher(withoutDates);
        while (numberMatcher.find() && facts.size() < cap) {
            addFact(facts, cap, NUMBER, numberMatcher.group().trim(), null);
        }

        // 3) permission / constraint sentences (original text)
        for (String sentence : SENTENCE_SPLIT.split(text)) {
            String trimmed = sentence.trim();
            if (trimmed.startsWith("- ") || trimmed.startsWith("* ")) {
                trimmed = trimmed.substring(2).trim();
            }
            if (trimmed.isEmpty() || facts.size() >= cap) {
                continue;
            }
            Matcher permission = PERMISSION_KEYWORDS.matcher(trimmed);
            if (permission.find()) {
                addFact(facts, cap, PERMISSION,
                        clauseAround(trimmed, permission.start(), permission.end()), null);
                continue;
            }
            Matcher constraint = CONSTRAINT_KEYWORDS.matcher(trimmed);
            if (constraint.find()) {
                addFact(facts, cap, CONSTRAINT,
                        clauseAround(trimmed, constraint.start(), constraint.end()), null);
            }
        }

        // 4) ids / versions
        for (Pattern pattern : ID_PATTERNS) {
            Matcher matcher = pattern.matcher(withoutDates);
            while (matcher.find() && facts.size() < cap) {
                String value = matcher.groupCount() >= 1 && matcher.group(1) != null
                        ? matcher.group(1).trim() : matcher.group().trim();
                if (!value.isEmpty()) {
                    addFact(facts, cap, ID, value, null);
                }
            }
        }

        // 5) paths / artifact pointers
        for (Pattern pattern : PATH_PATTERNS) {
            Matcher matcher = pattern.matcher(text);
            while (matcher.find() && facts.size() < cap) {
                String value = matcher.groupCount() >= 1 && matcher.group(1) != null
                        ? matcher.group(1) : matcher.group();
                value = value.trim();
                if (!value.isEmpty()) {
                    addFact(facts, cap, PATH, value, null);
                }
            }
        }
    }

    private static boolean isBlankRange(StringBuilder sb, int start, int end) {
        for (int i = start; i < end && i < sb.length(); i++) {
            if (!Character.isWhitespace(sb.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    private static void blank(StringBuilder sb, int start, int end) {
        for (int i = start; i < end && i < sb.length(); i++) {
            if (sb.charAt(i) != '\n' && sb.charAt(i) != '\r') {
                sb.setCharAt(i, ' ');
            }
        }
    }

    private static String clauseAround(String sentence, int keywordStart, int keywordEnd) {
        if (sentence.length() <= MAX_CLAUSE_CHARS) {
            return sentence;
        }
        int start = Math.max(0, keywordStart - 60);
        int end = Math.min(sentence.length(), Math.max(keywordEnd + 80, start + MAX_CLAUSE_CHARS));
        if (end - start > MAX_CLAUSE_CHARS) {
            end = start + MAX_CLAUSE_CHARS;
        }
        return sentence.substring(start, end).trim();
    }

    private static void addFact(LinkedHashMap<String, ContextKeyFact> facts, int cap,
                                String type, String rawValue, String canonical) {
        if (facts.size() >= cap || rawValue == null) {
            return;
        }
        String value = rawValue.trim();
        if (value.isEmpty()) {
            return;
        }
        if (value.length() > MAX_FACT_CHARS) {
            value = value.substring(0, MAX_FACT_CHARS);
        }
        String normalized = normalize(value);
        if (normalized.isEmpty() || facts.containsKey(normalized)) {
            return;
        }
        facts.put(normalized, new ContextKeyFact(type, value, normalized, canonical));
    }

    /**
     * Validation outcome.
     *
     * @param passed         true when critical types are retained and ratio meets threshold
     * @param retentionRate  retained / total
     * @param total          extracted key fact count
     * @param retained       retained key fact count
     * @param missing        missing key facts
     */
    public record ValidationResult(boolean passed, double retentionRate, int total,
                                   int retained, List<ContextKeyFact> missing) {
        public ValidationResult {
            missing = missing == null ? List.of() : List.copyOf(missing);
        }
    }
}
