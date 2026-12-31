package uct8086.ai.memory.merge;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import uct8086.ai.common.model.TokenUsage;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.core.config.ModelOptionResolver;
import uct8086.ai.core.cost.CostTracker;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import uct8086.ai.memory.model.MemoryEntry;
import uct8086.ai.memory.model.MemoryKind;
import uct8086.ai.memory.support.MemoryLlmJson;
import uct8086.ai.memory.support.MemorySanitizer;

/**
 * LLM advisor used by semantic dedupe / maintenance merge to decide whether an incoming
 * memory should be merged into an existing similar candidate ({@code SKIP}/{@code UPDATE}/
 * {@code MERGE}) or kept as new ({@code ADD}).
 *
 * <p>Contract: strict-JSON prompt, virtual-thread call bounded by
 * {@code semantic-dedupe-llm-timeout-ms}; ANY timeout/exception/invalid JSON/target-id
 * mismatch degrades to {@link Optional#empty()} so callers fall back to the safe ADD path
 * and never lose data. Never logs memory content beyond short ids/actions; usage is recorded
 * through {@link CostTracker} under the {@code memory-merge} session when available.
 */
@Component
public class MemoryMergeAdvisor {

    private static final Logger log = LoggerFactory.getLogger(MemoryMergeAdvisor.class);

    static final String COST_SESSION = "memory-merge";
    private static final int MAX_CANDIDATE_CONTENT_CHARS = 400;
    private static final int MAX_INCOMING_CONTENT_CHARS = 800;
    private static final int MAX_REASON_CHARS = 200;
    static final int MAX_TOKENS = 500;

    private final ChatModel chatModel;
    private final HarnessProperties properties;
    private final ObjectMapper objectMapper;
    private final MemorySanitizer sanitizer;
    private final CostTracker costTracker;
    private final Environment environment;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    public MemoryMergeAdvisor(@Qualifier("openAiChatModel") ChatModel chatModel,
                              HarnessProperties properties,
                              ObjectMapper objectMapper,
                              MemorySanitizer sanitizer,
                              CostTracker costTracker,
                              Environment environment) {
        this.chatModel = chatModel;
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.sanitizer = sanitizer;
        this.costTracker = costTracker;
        this.environment = environment;
    }

    @PreDestroy
    public void shutdown() {
        executor.close();
    }

    /**
     * Decide how {@code incoming} relates to {@code candidates}. Returns empty when disabled,
     * unavailable, timed out, or the LLM output is invalid (caller keeps ADD).
     */
    public Optional<MergeDecision> decide(List<MemoryEntry> candidates, MemoryEntry incoming) {
        HarnessProperties.Memory cfg = properties.getMemory();
        if (!cfg.isSemanticDedupeLlmEnabled() || chatModel == null
                || candidates == null || candidates.isEmpty()
                || incoming == null || incoming.content() == null || incoming.content().isBlank()) {
            return Optional.empty();
        }
        List<MemoryEntry> safeCandidates = new ArrayList<>();
        Set<String> validIds = new HashSet<>();
        int maxCandidates = cfg.getSemanticDedupeTopK() > 0 ? cfg.getSemanticDedupeTopK() : 5;
        for (MemoryEntry candidate : candidates) {
            if (candidate == null || candidate.id() == null || candidate.id().isBlank()
                    || candidate.content() == null || candidate.content().isBlank()) {
                continue;
            }
            if (sanitizer.containsSecret(candidate.content())) {
                continue;
            }
            if (safeCandidates.size() >= maxCandidates) {
                break;
            }
            if (validIds.add(candidate.id())) {
                safeCandidates.add(candidate);
            }
        }
        if (safeCandidates.isEmpty()) {
            return Optional.empty();
        }

        long timeoutMs = cfg.getSemanticDedupeLlmTimeoutMs() > 0
                ? cfg.getSemanticDedupeLlmTimeoutMs() : 8000L;
        String model = ModelOptionResolver.resolveModel(
                cfg.getSemanticDedupeModel(), chatModel, environment,
                properties == null ? null : properties.getModel());
        if (model == null) {
            log.warn("[MEMORY-MERGE-ADVISOR] no model resolved (semantic-dedupe-model blank and "
                    + "main model unresolved); fallback ADD");
            return Optional.empty();
        }
        String prompt = buildPrompt(safeCandidates, incoming);
        OpenAiChatOptions options = OpenAiChatOptions.builder()
                .model(model)
                .temperature(0.0)
                .maxTokens(MAX_TOKENS)
                .build();
        Prompt request = new Prompt(List.of(new UserMessage(prompt)), options);
        ChatResponse response;
        Future<ChatResponse> future = executor.submit(() -> chatModel.call(request));
        try {
            response = future.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            log.warn("[MEMORY-MERGE-ADVISOR] timeout after {}ms model={}, fallback ADD", timeoutMs, model);
            return Optional.empty();
        } catch (Exception e) {
            future.cancel(true);
            log.warn("[MEMORY-MERGE-ADVISOR] LLM call failed model={}, fallback ADD: {}",
                    model, e.getMessage());
            return Optional.empty();
        }

        Long userId = parseUserId(incoming.scopeId());
        recordUsage(userId, model, response);
        String output = extractText(response);
        Optional<MergeDecision> parsed = parseDecision(output, validIds);
        if (parsed.isEmpty()) {
            log.warn("[MEMORY-MERGE-ADVISOR] invalid/unusable LLM decision model={}, fallback ADD", model);
        }
        return parsed;
    }

    private String buildPrompt(List<MemoryEntry> candidates, MemoryEntry incoming) {
        StringBuilder sb = new StringBuilder();
        sb.append("""
                你是一个长期记忆去重/合并助手。下面给出「已有候选记忆」与「新记忆」。
                请判断新记忆是否与某个候选是同一件事或同一主题（同一用户、同主题、内容重复/重叠/补充/冲突）。
                只能从候选列表中选择 targetId；不得编造 id。
                输出严格 JSON 对象（不要 markdown 代码围栏），字段：
                {"action":"SKIP|UPDATE|MERGE|ADD","targetId":"候选id或空","mergedContent":"合并后的完整内容",
                 "category":"分类","kind":"fact|preference|rule|summary","importance":1-5,"reason":"简短理由"}
                语义：
                - SKIP: 新记忆已被候选完整覆盖，无需改动内容（只合并元数据）；
                - UPDATE/MERGE: 合并到 targetId 对应候选，mergedContent 必须包含双方不冲突的完整信息（保持简洁中文）；
                - ADD: 候选都不相关，应新增一条记忆；
                - 冲突时以新记忆为准，同时保留仍有价值的旧信息；绝不输出密码/密钥/令牌等敏感内容。
                新记忆：
                """);
        sb.append("- category: ").append(nullSafe(incoming.category())).append('\n');
        sb.append("- kind: ").append(MemoryKind.normalize(incoming.kind(), MemoryKind.FACT)).append('\n');
        sb.append("- importance: ").append(MemoryEntry.clampImportance(incoming.importance())).append('\n');
        sb.append("- source: ").append(nullSafe(incoming.sourceType())).append('\n');
        sb.append("- content: ")
                .append(truncate(incoming.content(), MAX_INCOMING_CONTENT_CHARS)).append('\n');
        sb.append("\n已有候选记忆（id 必须来自以下列表）：\n");
        for (MemoryEntry candidate : candidates) {
            sb.append("- id: ").append(candidate.id()).append('\n');
            sb.append("  category: ").append(nullSafe(candidate.category())).append('\n');
            sb.append("  kind: ").append(MemoryKind.normalize(candidate.kind(), MemoryKind.FACT)).append('\n');
            sb.append("  importance: ").append(MemoryEntry.clampImportance(candidate.importance())).append('\n');
            sb.append("  content: ")
                    .append(truncate(candidate.content(), MAX_CANDIDATE_CONTENT_CHARS)).append('\n');
        }
        return sb.toString();
    }

    Optional<MergeDecision> parseDecision(String raw, Set<String> validTargetIds) {
        if (raw == null || raw.isBlank()) {
            return Optional.empty();
        }
        String json = MemoryLlmJson.stripWrapper(raw);
        try {
            JsonNode root = objectMapper.readTree(json);
            if (root == null || !root.isObject()) {
                return Optional.empty();
            }
            String action = text(root, "action");
            if (action == null) {
                return Optional.empty();
            }
            action = action.trim().toUpperCase(Locale.ROOT);
            if (!Set.of(MergeDecision.ACTION_SKIP, MergeDecision.ACTION_UPDATE,
                    MergeDecision.ACTION_MERGE, MergeDecision.ACTION_ADD).contains(action)) {
                return Optional.empty();
            }
            String targetId = text(root, "targetId");
            targetId = targetId == null || targetId.isBlank() ? null : targetId.trim();
            if (MergeDecision.ACTION_ADD.equals(action)) {
                return Optional.of(MergeDecision.add(cleanReason(text(root, "reason"))));
            }
            if (targetId == null || validTargetIds == null || !validTargetIds.contains(targetId)) {
                return Optional.empty();
            }

            String mergedContent = text(root, "mergedContent");
            if (mergedContent == null || mergedContent.isBlank()) {
                mergedContent = null;
            } else {
                MemorySanitizer.SanitizeResult sanitized = sanitizer.sanitizeOrReject(mergedContent);
                if (!sanitized.accepted()) {
                    log.warn("[MEMORY-MERGE-ADVISOR] mergedContent rejected ({}), fallback ADD",
                            sanitized.reason());
                    return Optional.empty();
                }
                mergedContent = sanitized.normalizedContent();
            }

            String category = text(root, "category");
            category = category == null || category.isBlank() ? null : truncate(category.trim(), 64);
            String kindRaw = text(root, "kind");
            MemoryKind kind = MemoryKind.from(kindRaw);
            Integer importance = parseImportance(root.get("importance"));
            String reason = cleanReason(text(root, "reason"));
            return Optional.of(new MergeDecision(action, targetId, mergedContent,
                    category, kind == null ? null : kind.value(), importance, reason));
        } catch (Exception e) {
            log.warn("[MEMORY-MERGE-ADVISOR] failed to parse LLM JSON: {}", e.getMessage());
            return Optional.empty();
        }
    }

    private static Integer parseImportance(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (node.isNumber()) {
            return MemoryEntry.clampImportance(node.asInt());
        }
        if (node.isTextual()) {
            try {
                return MemoryEntry.clampImportance(Integer.parseInt(node.asText().trim()));
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private static String cleanReason(String reason) {
        return reason == null || reason.isBlank() ? null : truncate(reason.trim(), MAX_REASON_CHARS);
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || value.isNull() ? null : value.asText();
    }

    private static String nullSafe(String value) {
        return value == null ? "" : value;
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return "";
        }
        String trimmed = value.trim();
        return trimmed.length() <= max ? trimmed : trimmed.substring(0, max) + "…";
    }

    private static Long parseUserId(String scopeId) {
        if (scopeId == null || scopeId.isBlank()) {
            return null;
        }
        try {
            return Long.parseLong(scopeId.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private void recordUsage(Long userId, String model, ChatResponse response) {
        try {
            if (response == null || response.getMetadata() == null) {
                return;
            }
            Usage usage = response.getMetadata().getUsage();
            if (usage == null) {
                return;
            }
            long input = usage.getPromptTokens() == null ? 0L : usage.getPromptTokens();
            long output = usage.getCompletionTokens() == null ? 0L : usage.getCompletionTokens();
            if (input == 0L && output == 0L) {
                return;
            }
            TokenUsage tokenUsage = TokenUsage.of(input, output);
            log.info("[MEMORY-MERGE-ADVISOR] usage userId={} model={} session={} in={} out={} cost=¥{}",
                    userId, model, COST_SESSION, input, output, tokenUsage.cost());
            if (costTracker != null && userId != null) {
                try {
                    costTracker.record(userId, COST_SESSION, tokenUsage);
                } catch (Exception e) {
                    log.warn("[MEMORY-MERGE-ADVISOR] failed to record cost usage: {}", e.getMessage());
                }
            }
        } catch (Exception e) {
            log.debug("[MEMORY-MERGE-ADVISOR] usage recording skipped: {}", e.getMessage());
        }
    }

    private static String extractText(ChatResponse response) {
        if (response == null || response.getResult() == null
                || response.getResult().getOutput() == null) {
            return null;
        }
        return response.getResult().getOutput().getText();
    }
}
