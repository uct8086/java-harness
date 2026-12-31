package uct8086.ai.skills.retrieval;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;
import uct8086.ai.common.model.TokenUsage;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.core.cost.CostTracker;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import uct8086.ai.skills.model.Skill;

/**
 * LLM reranker for skill routing (retrieve + rerank).
 *
 * <p>Given the user query (preferably the resolved multi-turn query) and coarse-recall
 * candidates, asks the LLM to pick the Top-N skills, using {@code whenNotToUse} as an
 * explicit exclusion boundary. The returned names are strictly validated against the
 * candidate set. Any failure (disabled, timeout, exception, malformed JSON, empty or
 * fully invalid selection) returns {@link Optional#empty()} so the caller degrades to
 * the recall order without failing the request.
 *
 * <p>LLM usage is recorded to {@link CostTracker} under the pseudo session
 * {@value #COST_SESSION_ID} when available.
 */
@Component
public class SkillReranker {

    private static final Logger log = LoggerFactory.getLogger(SkillReranker.class);

    public static final String COST_SESSION_ID = "skill-routing";
    private static final int MAX_FIELD_CHARS = 400;

    private static final String SYSTEM_PROMPT = """
            你是技能路由器（Skill Router）。根据用户问题，从候选技能中选出最匹配的最多 N 个技能。
            必须遵守：
            1. 只能从候选技能中选择，name 必须与候选技能的名称完全一致，禁止编造候选之外的技能名。
            2. 如果候选技能的 whenNotToUse（不适用边界）命中用户问题，必须排除该技能。
            3. 优先选择 whenToUse（触发场景）最匹配的技能；没有合适技能时 selected 返回空数组。
            4. 只输出一个严格 JSON 对象，不要输出 JSON 以外的任何文字或 Markdown 代码块。
            输出格式：
            {"selected":[{"name":"候选技能名","reason":"简短理由"}]}
            """;

    private final ChatModel chatModel;
    private final HarnessProperties properties;
    private final CostTracker costTracker;
    private final ObjectMapper objectMapper;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    public SkillReranker(@Qualifier("openAiChatModel") ChatModel chatModel,
                         HarnessProperties properties,
                         CostTracker costTracker,
                         ObjectMapper objectMapper) {
        this.chatModel = chatModel;
        this.properties = properties;
        this.costTracker = costTracker;
        this.objectMapper = objectMapper;
    }

    @PreDestroy
    public void shutdown() {
        executor.close();
    }

    public record SelectedSkill(Skill skill, String reason) {
    }

    public record RerankResult(List<SelectedSkill> selected, String modelOutput) {
    }

    /**
     * Rerank the coarse-recall candidates for {@code query}. Returns empty when rerank is
     * disabled or degraded.
     */
    public Optional<RerankResult> rerank(Long userId, String query, List<Skill> candidates) {
        HarnessProperties.Skills cfg = properties.getSkills();
        if (!cfg.isRerankEnabled() || !cfg.isRerankLlmEnabled()) {
            log.debug("[SKILL-RERANK] disabled by configuration, using recall order");
            return Optional.empty();
        }
        if (chatModel == null || candidates == null || candidates.isEmpty()) {
            return Optional.empty();
        }
        int configuredTopN = cfg.getRerankTopN() > 0 ? cfg.getRerankTopN() : 5;
        int limit = Math.min(configuredTopN, candidates.size());
        long timeoutMs = cfg.getRerankTimeoutMs() > 0 ? cfg.getRerankTimeoutMs() : 8000L;

        long start = System.currentTimeMillis();
        Prompt prompt = new Prompt(List.of(
                new SystemMessage(SYSTEM_PROMPT),
                new UserMessage(buildUserPrompt(query, candidates, limit))));
        ChatResponse response;
        Future<ChatResponse> future = executor.submit(() -> chatModel.call(prompt));
        try {
            response = future.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            log.warn("[SKILL-RERANK] LLM timeout after {}ms, falling back to recall results", timeoutMs);
            return Optional.empty();
        } catch (Exception e) {
            future.cancel(true);
            log.warn("[SKILL-RERANK] LLM call failed, falling back to recall results: {}", e.toString());
            return Optional.empty();
        }

        recordUsage(userId, response);
        String output = extractText(response);
        Optional<List<SelectedSkill>> parsed = parseResponse(output, candidates);
        if (parsed.isEmpty()) {
            log.warn("[SKILL-RERANK] invalid/empty LLM output, falling back to recall results: '{}'",
                    truncate(output == null ? "" : output, 200));
            return Optional.empty();
        }
        List<SelectedSkill> selected = parsed.get();
        if (selected.size() > limit) {
            selected = selected.subList(0, limit);
        }
        if (selected.isEmpty()) {
            return Optional.empty();
        }
        log.info("[SKILL-RERANK] userId={} selected {}/{} candidates in {}ms: {}",
                userId, selected.size(), candidates.size(), System.currentTimeMillis() - start,
                selected.stream().map(s -> s.skill().name()).toList());
        return Optional.of(new RerankResult(List.copyOf(selected), output));
    }

    private String buildUserPrompt(String query, List<Skill> candidates, int limit) {
        StringBuilder sb = new StringBuilder();
        sb.append("用户问题：\n").append(query == null ? "" : query.trim()).append("\n\n");
        sb.append("候选技能（最多选 ").append(limit).append(" 个，name 必须与下列名称完全一致）：\n");
        for (Skill skill : candidates) {
            sb.append("- name: ").append(skill.name()).append('\n');
            sb.append("  category: ").append(skill.category())
                    .append(" / ").append(skill.subcategory()).append('\n');
            sb.append("  description: ").append(truncate(skill.description(), MAX_FIELD_CHARS)).append('\n');
            sb.append("  whenToUse: ").append(truncate(skill.whenToUse(), MAX_FIELD_CHARS)).append('\n');
            sb.append("  whenNotToUse（排除依据）: ")
                    .append(skill.whenNotToUse() == null
                            ? "未指定" : truncate(skill.whenNotToUse(), MAX_FIELD_CHARS))
                    .append('\n');
        }
        return sb.toString();
    }

    /**
     * Parse and validate the LLM JSON output. Accepts
     * {@code {"selected":[{"name":...,"reason":...}]}}, {@code {"skills":[...]}} or a
     * plain array of names/objects. Names not present in {@code candidates} are dropped.
     */
    Optional<List<SelectedSkill>> parseResponse(String raw, List<Skill> candidates) {
        if (raw == null || raw.isBlank() || candidates == null || candidates.isEmpty()) {
            return Optional.empty();
        }
        String json = stripJsonWrapper(raw);
        try {
            JsonNode root = objectMapper.readTree(json);
            JsonNode array = null;
            if (root != null && root.isArray()) {
                array = root;
            } else if (root != null && root.isObject()) {
                if (root.has("selected") && root.get("selected").isArray()) {
                    array = root.get("selected");
                } else if (root.has("skills") && root.get("skills").isArray()) {
                    array = root.get("skills");
                } else if (root.has("names") && root.get("names").isArray()) {
                    array = root.get("names");
                }
            }
            if (array == null) {
                return Optional.empty();
            }
            Map<String, Skill> byName = new LinkedHashMap<>();
            for (Skill skill : candidates) {
                byName.putIfAbsent(skill.name(), skill);
            }
            List<SelectedSkill> selected = new ArrayList<>();
            Set<String> seen = new HashSet<>();
            for (JsonNode item : array) {
                String name = null;
                String reason = "";
                if (item.isTextual()) {
                    name = item.asText().trim();
                } else if (item.isObject()) {
                    JsonNode nameNode = item.get("name");
                    if (nameNode == null || !nameNode.isTextual()) {
                        continue;
                    }
                    name = nameNode.asText().trim();
                    JsonNode reasonNode = item.get("reason");
                    if (reasonNode != null && reasonNode.isTextual()) {
                        reason = truncate(reasonNode.asText().trim(), 200);
                    }
                }
                if (name == null || name.isEmpty()) {
                    continue;
                }
                Skill matched = byName.get(name);
                if (matched == null) {
                    log.warn("[SKILL-RERANK] discarding LLM name not in candidate set: '{}'", name);
                    continue;
                }
                if (seen.add(name)) {
                    selected.add(new SelectedSkill(matched, reason));
                }
            }
            return selected.isEmpty() ? Optional.empty() : Optional.of(List.copyOf(selected));
        } catch (Exception e) {
            log.warn("[SKILL-RERANK] failed to parse LLM JSON: {}", e.getMessage());
            return Optional.empty();
        }
    }

    private void recordUsage(Long userId, ChatResponse response) {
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
            log.info("[SKILL-RERANK] usage userId={} session={} in={} out={} cost=¥{}",
                    userId, COST_SESSION_ID, input, output, tokenUsage.cost());
            if (costTracker != null && userId != null) {
                try {
                    costTracker.record(userId, COST_SESSION_ID, tokenUsage);
                } catch (Exception e) {
                    log.warn("[SKILL-RERANK] failed to record cost usage: {}", e.getMessage());
                }
            }
        } catch (Exception e) {
            log.warn("[SKILL-RERANK] failed to read LLM usage: {}", e.getMessage());
        }
    }

    private static String extractText(ChatResponse response) {
        if (response == null || response.getResult() == null
                || response.getResult().getOutput() == null) {
            return null;
        }
        return response.getResult().getOutput().getText();
    }

    static String stripJsonWrapper(String response) {
        String s = response == null ? "" : response.trim();
        if (s.startsWith("```")) {
            int firstNewline = s.indexOf('\n');
            if (firstNewline >= 0) {
                s = s.substring(firstNewline + 1);
            } else {
                s = s.substring(3);
            }
            s = s.trim();
            if (s.endsWith("```")) {
                s = s.substring(0, s.length() - 3);
            }
            s = s.trim();
        }
        int start = s.indexOf('{');
        int arrayStart = s.indexOf('[');
        if (start < 0 || (arrayStart >= 0 && arrayStart < start)) {
            int end = s.lastIndexOf(']');
            if (arrayStart >= 0 && end > arrayStart) {
                return s.substring(arrayStart, end + 1);
            }
        }
        int end = s.lastIndexOf('}');
        if (start >= 0 && end > start && (start > 0 || end < s.length() - 1)) {
            return s.substring(start, end + 1);
        }
        return s;
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return "";
        }
        String trimmed = value.trim();
        return trimmed.length() <= max ? trimmed : trimmed.substring(0, max) + "…";
    }
}
