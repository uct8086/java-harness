package uct8086.ai.core.context;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.persistence.MessageEntity;

/**
 * Deterministic, lossless/low-loss pre-layer that runs before rolling-summary
 * compression (see docs/context-compression.md §4.1).
 *
 * <p>Only {@code role=TOOL} messages in the archivable prefix (outside the protected
 * most-recent K messages) are touched. Raw {@link MessageEntity} rows are never
 * mutated; transformed copies are returned for prompt assembly only and always carry a
 * pointer back to the original message id / tool name / tool call id.
 *
 * <ul>
 *   <li>older consumed tool results → short deterministic placeholder
 *       ({@code CLEARED});</li>
 *   <li>newer large tool results → bounded head/tail excerpt + key facts + pointer
 *       ({@code FOLDED});</li>
 *   <li>deterministic key facts (numbers/dates/permissions/...) are embedded even when
 *       the raw excerpt is dropped, so summary-time key-fact validation still sees
 *       them;</li>
 *   <li>redaction ({@link ContextRedactor}) is applied to derived text when
 *       {@code redact-enabled=true};</li>
 *   <li>purely functional and deterministic: the same messages/options always produce
 *       the same output (stable prefix/cache friendliness).</li>
 * </ul>
 */
public final class ContextToolResultPreprocessor {

    public enum Action {
        KEPT, CLEARED, FOLDED
    }

    private static final ObjectMapper MAPPER = JsonMapper.builder().findAndAddModules().build();
    private static final Pattern UNSAFE_TOKEN = Pattern.compile("[^A-Za-z0-9_.:-]");
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");
    private static final int TOOL_NAME_MAX = 64;
    private static final int TOOL_CALL_ID_MAX = 80;
    private static final int PREVIEW_MAX = 120;
    private static final int DEFAULT_MIN_TOOL_CHARS = 400;
    private static final int DEFAULT_FOLD_MAX_CHARS = 1200;
    private static final int DEFAULT_PLACEHOLDER_MAX_CHARS = 600;
    private static final int DEFAULT_MAX_PRESERVED_FACTS = 8;

    /** Priority used when picking a bounded number of facts to preserve. */
    private static final List<String> FACT_TYPE_ORDER = List.of(
            ContextKeyFactExtractor.PERMISSION,
            ContextKeyFactExtractor.CONSTRAINT,
            ContextKeyFactExtractor.DATE,
            ContextKeyFactExtractor.NUMBER,
            ContextKeyFactExtractor.ID,
            ContextKeyFactExtractor.PATH,
            ContextKeyFactExtractor.SLOT);

    private ContextToolResultPreprocessor() {
    }

    /**
     * Preprocess eligible tool results in {@code candidateMessages} and return copies
     * of the full {@code allMessages} list where transformed tool messages are replaced.
     * When nothing changes the original list is returned unchanged.
     */
    public static Result preprocess(List<MessageEntity> allMessages,
                                    List<MessageEntity> candidateMessages,
                                    int keepRecentMessages,
                                    HarnessProperties.ContextCompression cfg) {
        List<MessageEntity> full = allMessages == null ? List.of() : allMessages;
        List<MessageEntity> candidate = candidateMessages == null ? List.of() : candidateMessages;
        if (candidate.isEmpty()) {
            return new Result(full, 0, 0, 0, 0, 0L, 0L);
        }
        int minToolChars = positive(cfg == null ? 0 : cfg.getPreLayerMinToolChars(),
                DEFAULT_MIN_TOOL_CHARS);
        int foldMaxChars = positive(cfg == null ? 0 : cfg.getPreLayerFoldMaxChars(),
                DEFAULT_FOLD_MAX_CHARS);
        int placeholderMaxChars = positive(
                cfg == null ? 0 : cfg.getPreLayerPlaceholderMaxChars(),
                DEFAULT_PLACEHOLDER_MAX_CHARS);
        int maxFacts = positive(cfg == null ? 0 : cfg.getPreLayerMaxPreservedFacts(),
                DEFAULT_MAX_PRESERVED_FACTS);
        int clearWindow = cfg == null ? 8 : Math.max(0, cfg.getPreLayerClearWindowMessages());
        boolean redact = cfg != null && cfg.isRedactEnabled();

        int n = candidate.size();
        int keep = Math.max(0, Math.min(keepRecentMessages, n));
        int archivableCount = n - keep;
        int clearBoundary = Math.max(0, archivableCount - clearWindow);

        Map<String, String> toolNames = collectToolNames(full);
        IdentityHashMap<MessageEntity, MessageEntity> replacements = new IdentityHashMap<>();
        Map<Long, MessageEntity> replacementsById = new LinkedHashMap<>();

        int cleared = 0;
        int folded = 0;
        int keptTools = 0;
        int eligibleTools = 0;
        long beforeTokens = 0L;
        for (MessageEntity m : candidate) {
            beforeTokens += estimateMessageTokens(m);
        }

        for (int i = 0; i < n; i++) {
            MessageEntity m = candidate.get(i);
            if (m == null || i >= archivableCount || !isToolMessage(m)) {
                continue;
            }
            String rawContent = m.getContent() == null ? "" : m.getContent();
            if (rawContent.length() < minToolChars) {
                continue;
            }
            eligibleTools++;
            String toolName = resolveToolName(m, toolNames);
            String toolCallId = sanitizeToolCallId(m.getToolCallId());
            String source = redact
                    ? ContextRedactor.redact(rawContent).redactedText()
                    : rawContent;
            List<String> facts = preserveFacts(source, maxFacts);
            String transformed = null;
            Action action = Action.KEPT;
            if (i < clearBoundary) {
                String clearedText = buildCleared(m, rawContent.length(), toolName, toolCallId,
                        source, facts, placeholderMaxChars);
                if (clearedText.length() < rawContent.length()) {
                    transformed = clearedText;
                    action = Action.CLEARED;
                    cleared++;
                }
            } else if (rawContent.length() > foldMaxChars) {
                String foldedText = buildFolded(m, rawContent.length(), toolName, toolCallId,
                        source, facts, foldMaxChars);
                if (foldedText.length() < rawContent.length()) {
                    transformed = foldedText;
                    action = Action.FOLDED;
                    folded++;
                }
            }
            if (action == Action.KEPT) {
                keptTools++;
                continue;
            }
            MessageEntity copy = copyWithContent(m, transformed);
            replacements.put(m, copy);
            if (m.getId() != null) {
                replacementsById.put(m.getId(), copy);
            }
        }

        if (cleared == 0 && folded == 0) {
            return new Result(full, 0, 0, keptTools, eligibleTools, beforeTokens, beforeTokens);
        }

        List<MessageEntity> updated = new ArrayList<>(full.size());
        for (MessageEntity m : full) {
            MessageEntity replacement = replacements.get(m);
            if (replacement == null && m != null && m.getId() != null) {
                replacement = replacementsById.get(m.getId());
            }
            updated.add(replacement != null ? replacement : m);
        }
        long afterTokens = 0L;
        for (MessageEntity m : candidate) {
            MessageEntity replacement = replacements.get(m);
            if (replacement == null && m != null && m.getId() != null) {
                replacement = replacementsById.get(m.getId());
            }
            afterTokens += estimateMessageTokens(replacement != null ? replacement : m);
        }
        return new Result(List.copyOf(updated), cleared, folded, keptTools, eligibleTools,
                beforeTokens, afterTokens);
    }

    /** Deterministic token estimate for one raw message, matching service estimation. */
    static int estimateMessageTokens(MessageEntity m) {
        if (m == null) {
            return 0;
        }
        String content = m.getContent() == null ? "" : m.getContent();
        if (m.getToolCallsJson() != null && !m.getToolCallsJson().isBlank()) {
            content = content + " " + m.getToolCallsJson();
        }
        return TokenEstimator.MESSAGE_OVERHEAD_TOKENS + TokenEstimator.estimate(content);
    }

    static boolean isToolMessage(MessageEntity m) {
        return m != null && m.getRole() != null && "TOOL".equalsIgnoreCase(m.getRole().trim());
    }

    private static int positive(int value, int fallback) {
        return value > 0 ? value : fallback;
    }

    private static MessageEntity copyWithContent(MessageEntity m, String content) {
        MessageEntity copy = new MessageEntity();
        copy.setId(m.getId());
        copy.setUserId(m.getUserId());
        copy.setSessionId(m.getSessionId());
        copy.setRole(m.getRole());
        copy.setContent(content);
        copy.setToolCallsJson(m.getToolCallsJson());
        copy.setToolCallId(m.getToolCallId());
        copy.setCreatedAt(m.getCreatedAt());
        return copy;
    }

    private static Map<String, String> collectToolNames(List<MessageEntity> messages) {
        Map<String, String> names = new LinkedHashMap<>();
        if (messages == null) {
            return names;
        }
        for (MessageEntity m : messages) {
            if (m == null) {
                continue;
            }
            String json = m.getToolCallsJson();
            if (json == null || json.isBlank()) {
                continue;
            }
            try {
                JsonNode root = MAPPER.readTree(json);
                if (root != null && root.isArray()) {
                    for (JsonNode call : root) {
                        String id = text(call, "id");
                        String name = text(call, "name");
                        if (name == null) {
                            JsonNode fn = call.path("function");
                            if (fn.isObject()) {
                                name = text(fn, "name");
                            }
                        }
                        if (id != null && name != null) {
                            names.putIfAbsent(id, name);
                        }
                    }
                }
            } catch (Exception ignored) {
                // malformed tool_calls_json is ignored; tool name falls back to unknown
            }
        }
        return names;
    }

    private static String text(JsonNode node, String field) {
        if (node == null) {
            return null;
        }
        JsonNode value = node.get(field);
        if (value == null || value.isNull() || !value.isTextual()) {
            return null;
        }
        String s = value.asText();
        return s == null || s.isBlank() ? null : s;
    }

    private static String resolveToolName(MessageEntity m, Map<String, String> toolNames) {
        String toolCallId = m.getToolCallId();
        if (toolCallId != null && !toolCallId.isBlank()) {
            String found = toolNames.get(toolCallId);
            if (found != null && !found.isBlank()) {
                return sanitizeToken(found, TOOL_NAME_MAX, "unknown");
            }
        }
        return "unknown";
    }

    private static String sanitizeToolCallId(String value) {
        if (value == null || value.isBlank()) {
            return "n/a";
        }
        return sanitizeToken(value, TOOL_CALL_ID_MAX, "n/a");
    }

    private static String sanitizeToken(String value, int maxChars, String fallback) {
        if (value == null) {
            return fallback;
        }
        String trimmed = value.trim();
        if (trimmed.isEmpty()) {
            return fallback;
        }
        String safe = UNSAFE_TOKEN.matcher(trimmed).replaceAll("_");
        if (safe.length() > maxChars) {
            safe = safe.substring(0, maxChars);
        }
        return safe.isEmpty() ? fallback : safe;
    }

    private static String messageRef(MessageEntity m) {
        return m.getId() == null ? "?" : String.valueOf(m.getId());
    }

    private static String buildCleared(MessageEntity m, int originalChars, String toolName,
                                       String toolCallId, String source, List<String> facts,
                                       int maxChars) {
        String ref = messageRef(m);
        String header = "[tool result cleared | tool=" + toolName
                + " | tool_call_id=" + toolCallId
                + " | msg #" + ref
                + " | original_chars=" + originalChars
                + " | pointer=harness_message #" + ref + "]\n"
                + "re-read full original from harness_message #" + ref
                + " (or re-invoke tool " + toolName + ") if needed.";
        StringBuilder sb = new StringBuilder(header);
        int budget = Math.max(1, maxChars);
        String preview = preview(source);
        String previewPrefix = "\npreview:\n- ";
        if (!preview.isEmpty()) {
            int remaining = budget - sb.length();
            if (remaining > previewPrefix.length() + 8) {
                sb.append(previewPrefix)
                        .append(truncatePlain(preview, remaining - previewPrefix.length()));
            }
        }
        if (!facts.isEmpty()) {
            int remaining = budget - sb.length();
            if (remaining > 16) {
                String line = formatFacts(facts, remaining - 1);
                if (!line.isEmpty()) {
                    sb.append('\n').append(line);
                }
            }
        }
        return sb.length() > budget ? sb.substring(0, budget) : sb.toString();
    }

    private static String buildFolded(MessageEntity m, int originalChars, String toolName,
                                      String toolCallId, String source, List<String> facts,
                                      int maxChars) {
        String ref = messageRef(m);
        String header = "[tool result folded | tool=" + toolName
                + " | tool_call_id=" + toolCallId
                + " | msg #" + ref
                + " | original_chars=" + originalChars
                + " | pointer=harness_message #" + ref + "]\n";
        String footer = "\n[... folded/truncated; full original preserved in harness_message #"
                + ref + "; re-read message #" + ref + " or re-call tool " + toolName
                + " if needed ...]";
        int budget = Math.max(1, maxChars);
        if (budget <= header.length()) {
            return truncatePlain(header, budget);
        }
        int remaining = budget - header.length();
        boolean includeFooter = remaining >= footer.length() + 60;
        String footerPart = includeFooter ? footer : "";
        int availableForBody = remaining - footerPart.length();
        String factsLine = "";
        if (!facts.isEmpty() && availableForBody > 40) {
            int factsBudget = Math.min(400, Math.max(20, availableForBody / 2));
            factsLine = formatFacts(facts, factsBudget);
        }
        String headPrefix = "head:\n- ";
        String tailPrefix = "\ntail:\n- ";
        int excerptBudget = availableForBody
                - (factsLine.isEmpty() ? 0 : factsLine.length() + 1)
                - headPrefix.length() - tailPrefix.length();
        if (excerptBudget < 0) {
            excerptBudget = 0;
            factsLine = "";
        }
        int headLen = (int) Math.floor(excerptBudget * 0.6);
        int tailLen = excerptBudget - headLen;
        StringBuilder sb = new StringBuilder(header);
        if (headLen > 0 && !source.isEmpty()) {
            sb.append(headPrefix).append(source, 0, Math.min(source.length(), headLen))
                    .append('\n');
        }
        if (!factsLine.isEmpty()) {
            sb.append(factsLine).append('\n');
        }
        if (tailLen > 0 && source.length() > 0) {
            int start = Math.max(0, source.length() - tailLen);
            if (start < source.length()) {
                sb.append(tailPrefix).append(source.substring(start)).append('\n');
            }
        }
        if (!footerPart.isEmpty()) {
            sb.append(footerPart.stripLeading());
        }
        if (sb.length() > budget) {
            return truncatePlain(sb.toString(), budget);
        }
        return sb.toString().trim();
    }

    private static List<String> preserveFacts(String source, int maxFacts) {
        if (source == null || source.isBlank() || maxFacts <= 0) {
            return List.of();
        }
        int extractCap = Math.max(40, maxFacts * 5);
        List<ContextKeyFact> extracted = ContextKeyFactExtractor.extract(
                List.of(source), List.of(), null, List.of(), extractCap);
        if (extracted.isEmpty()) {
            return List.of();
        }
        Map<String, List<String>> byType = new LinkedHashMap<>();
        for (ContextKeyFact fact : extracted) {
            if (fact == null || fact.value() == null || fact.value().isBlank()) {
                continue;
            }
            String type = fact.type() == null ? "" : fact.type();
            byType.computeIfAbsent(type, k -> new ArrayList<>()).add(fact.value());
        }
        LinkedHashSet<String> chosen = new LinkedHashSet<>();
        boolean progress = true;
        while (chosen.size() < maxFacts && progress) {
            progress = false;
            for (String type : FACT_TYPE_ORDER) {
                List<String> values = byType.get(type);
                if (values == null || values.isEmpty()) {
                    continue;
                }
                addUnique(chosen, values.remove(0), maxFacts);
                progress = true;
                if (chosen.size() >= maxFacts) {
                    break;
                }
            }
        }
        for (List<String> values : byType.values()) {
            if (chosen.size() >= maxFacts) {
                break;
            }
            for (String value : values) {
                addUnique(chosen, value, maxFacts);
                if (chosen.size() >= maxFacts) {
                    break;
                }
            }
        }
        return List.copyOf(chosen);
    }

    private static void addUnique(LinkedHashSet<String> chosen, String value, int max) {
        if (value == null || chosen.size() >= max) {
            return;
        }
        String cleaned = WHITESPACE.matcher(value).replaceAll(" ").trim();
        if (!cleaned.isEmpty()) {
            chosen.add(cleaned);
        }
    }

    private static String formatFacts(List<String> facts, int maxChars) {
        if (facts == null || facts.isEmpty() || maxChars <= 12) {
            return "";
        }
        StringBuilder sb = new StringBuilder("key_facts:");
        for (String fact : facts) {
            if (fact == null || fact.isBlank()) {
                continue;
            }
            String cleaned = WHITESPACE.matcher(fact).replaceAll(" ").trim();
            if (cleaned.isEmpty()) {
                continue;
            }
            String separator = "\n- ";
            if (sb.length() + separator.length() + cleaned.length() > maxChars) {
                int room = maxChars - sb.length() - separator.length();
                if (room > 4) {
                    sb.append(separator).append(cleaned, 0, Math.min(cleaned.length(), room));
                }
                break;
            }
            sb.append(separator).append(cleaned);
        }
        return sb.length() <= "key_facts:".length() ? "" : sb.toString();
    }

    private static String preview(String source) {
        if (source == null || source.isBlank()) {
            return "";
        }
        for (String line : source.split("\\r?\\n")) {
            String cleaned = WHITESPACE.matcher(line).replaceAll(" ").trim();
            if (!cleaned.isEmpty()) {
                return truncatePlain(cleaned, PREVIEW_MAX);
            }
        }
        return "";
    }

    private static String truncatePlain(String value, int maxChars) {
        if (value == null) {
            return "";
        }
        if (maxChars <= 0) {
            return "";
        }
        if (value.length() <= maxChars) {
            return value;
        }
        if (maxChars == 1) {
            return "…";
        }
        return value.substring(0, maxChars - 1) + "…";
    }

    /**
     * Preprocessing outcome.
     *
     * @param messages          full message list with transformed copies substituted
     * @param clearedCount      older tool results replaced by placeholders
     * @param foldedCount       newer large tool results folded/truncated
     * @param keptToolCount     eligible tool results left untouched (small recent ones)
     * @param eligibleToolCount tool results evaluated (archivable, role=TOOL, >= min chars)
     * @param beforeTokens      deterministic token estimate of candidate messages before
     * @param afterTokens       deterministic token estimate of candidate messages after
     */
    public record Result(List<MessageEntity> messages, int clearedCount, int foldedCount,
                         int keptToolCount, int eligibleToolCount,
                         long beforeTokens, long afterTokens) {
        public Result {
            messages = messages == null ? List.of()
                    : messages.stream().filter(java.util.Objects::nonNull).toList();
        }

        public boolean changed() {
            return clearedCount > 0 || foldedCount > 0;
        }

        public long savedTokens() {
            return Math.max(0L, beforeTokens - afterTokens);
        }
    }
}
