package uct8086.ai.rag.rerank;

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
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import uct8086.ai.rag.model.KnowledgeHit;

/**
 * LLM reranker for knowledge search, following the {@code SkillReranker} pattern:
 * bounded timeout, strict validation that returned chunk ids belong to the candidate
 * set, graceful degradation to the fused order on disabled/timeout/error/invalid output,
 * a distinct valid-empty outcome ({@code {"selected":[]}} = no relevant evidence), and
 * CostTracker accounting under the configured pseudo session ({@code rag-rerank}).
 */
@Component
public class RagReranker {

    private static final Logger log = LoggerFactory.getLogger(RagReranker.class);

    public static final String DEFAULT_COST_SESSION = "rag-rerank";
    private static final int MAX_FIELD_CHARS = 400;
    private static final int RERANK_MAX_TOKENS = 512;

    private static final String SYSTEM_PROMPT = """
            你是知识库检索重排器（RAG Reranker）。根据用户问题，从候选资料片段中选出最相关的片段。
            必须遵守：
            1. 只能从候选片段中选择，chunkId 必须与候选片段完全一致，禁止编造候选之外的 chunkId。
            2. 优先选择能直接回答用户问题或提供关键事实的片段；无关片段不要选。
            3. 若候选片段能提供部分相关线索，尽量选出最相关的片段（最多选 N 个，N 见用户消息）；
               只有所有候选片段都完全不相关、无法帮助回答问题时，才返回空数组；不要轻易返回空数组。
            4. 如果确实没有任何相关片段，selected 返回空数组。
            5. 只输出一个严格 JSON 对象，不要输出 JSON 以外的任何文字或 Markdown 代码块。
            输出格式：
            {"selected":[{"chunkId":"候选片段chunkId","reason":"简短理由"}]}
            """;

    private final ChatModel chatModel;
    private final HarnessProperties properties;
    private final CostTracker costTracker;
    private final ObjectMapper objectMapper;
    private final Environment environment;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    public RagReranker(@Qualifier("openAiChatModel") ChatModel chatModel,
                       HarnessProperties properties,
                       CostTracker costTracker,
                       ObjectMapper objectMapper,
                       Environment environment) {
        this.chatModel = chatModel;
        this.properties = properties;
        this.costTracker = costTracker;
        this.objectMapper = objectMapper;
        this.environment = environment;
    }

    @PreDestroy
    public void shutdown() {
        executor.close();
    }

    /**
     * Rerank candidate hits for {@code query}.
     *
     * <p>Return semantics:
     * <ul>
     *   <li>{@code Optional.of(non-empty list)}: valid selection, in LLM order;</li>
     *   <li>{@code Optional.of(List.of())}: <b>valid empty</b> — the LLM responded with a
     *       well-formed empty selection array meaning "no candidate is relevant"; callers must
     *       treat this as no relevant evidence rather than falling back to the fused order;</li>
     *   <li>{@code Optional.empty()}: rerank disabled, timed out, threw, or produced invalid
     *       JSON / no valid candidate ids — callers keep the fused order (degraded).</li>
     * </ul>
     */
    public Optional<List<String>> rerank(Long userId, String query, List<KnowledgeHit> candidates) {
        HarnessProperties.Rag cfg = properties.getRag();
        if (!cfg.isRerankEnabled() || !cfg.isRerankLlmEnabled()) {
            log.debug("[RAG-RERANK] disabled by configuration, using fused order");
            return Optional.empty();
        }
        if (chatModel == null || candidates == null || candidates.isEmpty()) {
            return Optional.empty();
        }
        int configuredTopN = cfg.getRerankTopN() > 0 ? cfg.getRerankTopN() : 4;
        int limit = Math.min(configuredTopN, candidates.size());
        long timeoutMs = cfg.getRerankTimeoutMs() > 0 ? cfg.getRerankTimeoutMs() : 8000L;
        String model = ModelOptionResolver.resolveModel(
                cfg.getRerankModel(), chatModel, environment,
                properties == null ? null : properties.getModel());
        if (model == null) {
            log.warn("[RAG-RERANK] no rerank model resolved (uct8086.ai.rag.rerank-model is blank "
                    + "and the main model is unresolved); using fused order");
            return Optional.empty();
        }

        long start = System.currentTimeMillis();
        OpenAiChatOptions options = OpenAiChatOptions.builder()
                .model(model)
                .temperature(0.0)
                .maxTokens(RERANK_MAX_TOKENS)
                .build();
        Prompt prompt = new Prompt(List.of(
                new SystemMessage(SYSTEM_PROMPT),
                new UserMessage(buildUserPrompt(query, candidates, limit))), options);
        ChatResponse response;
        Future<ChatResponse> future = executor.submit(() -> chatModel.call(prompt));
        try {
            response = future.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            log.warn("[RAG-RERANK] LLM timeout after {}ms model={}, falling back to fused order",
                    timeoutMs, model);
            return Optional.empty();
        } catch (Exception e) {
            future.cancel(true);
            log.warn("[RAG-RERANK] LLM call failed model={}, falling back to fused order: {}",
                    model, e.toString());
            return Optional.empty();
        }

        recordUsage(userId, response);
        String output = extractText(response);
        Optional<List<String>> parsed = parseResponse(output, candidates);
        if (parsed.isEmpty()) {
            log.warn("[RAG-RERANK] invalid LLM output / no valid chunkIds model={}, "
                    + "falling back to fused order: '{}'",
                    model, truncate(output == null ? "" : output, 200));
            return Optional.empty();
        }
        List<String> selected = parsed.get();
        if (selected.isEmpty()) {
            log.info("[RAG-RERANK] userId={} model={} valid empty selection (no relevant candidates) in {}ms",
                    userId, model, System.currentTimeMillis() - start);
            return Optional.of(List.of());
        }
        if (selected.size() > limit) {
            selected = selected.subList(0, limit);
        }
        log.info("[RAG-RERANK] userId={} model={} selected {}/{} candidates in {}ms: {}",
                userId, model, selected.size(), candidates.size(),
                System.currentTimeMillis() - start, selected);
        return Optional.of(List.copyOf(selected));
    }

    private String buildUserPrompt(String query, List<KnowledgeHit> candidates, int limit) {
        StringBuilder sb = new StringBuilder();
        sb.append("用户问题：\n").append(query == null ? "" : query.trim()).append("\n\n");
        sb.append("候选片段（最多选 ").append(limit)
                .append(" 个，chunkId 必须与下列完全一致）：\n");
        for (KnowledgeHit hit : candidates) {
            sb.append("- chunkId: ").append(hit.chunkId()).append('\n');
            sb.append("  title: ").append(hit.title() == null ? "" : hit.title()).append('\n');
            sb.append("  section: ").append(hit.sectionPath() == null ? "" : hit.sectionPath()).append('\n');
            sb.append("  content: ").append(truncate(hit.content(), MAX_FIELD_CHARS)).append('\n');
        }
        return sb.toString();
    }

    /**
     * Parse and validate the LLM JSON output. Accepts {"selected":[{"chunkId":...}]},
     * {"selected":["id", ...]}, {"results":[...]} / {"chunks":[...]} or a plain array.
     * Ids not present in {@code candidates} are dropped.
     *
     * <p>Returns {@code Optional.of(List.of())} when the JSON is structurally valid and the
     * selection array is empty (valid empty selection). Returns {@link Optional#empty()} when
     * parsing fails, no selection array is present, or the array is non-empty but contains no
     * valid candidate id (treated as degraded output).
     */
    Optional<List<String>> parseResponse(String raw, List<KnowledgeHit> candidates) {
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
                for (String key : List.of("selected", "results", "chunks", "hits")) {
                    if (root.has(key) && root.get(key).isArray()) {
                        array = root.get(key);
                        break;
                    }
                }
            }
            if (array == null) {
                return Optional.empty();
            }
            Set<String> validIds = new HashSet<>();
            for (KnowledgeHit hit : candidates) {
                if (hit != null && hit.chunkId() != null && !hit.chunkId().isBlank()) {
                    validIds.add(hit.chunkId());
                }
            }
            List<String> selected = new ArrayList<>();
            Set<String> seen = new HashSet<>();
            for (JsonNode item : array) {
                String chunkId = null;
                if (item.isTextual()) {
                    chunkId = item.asText().trim();
                } else if (item.isObject()) {
                    for (String field : List.of("chunkId", "id", "chunk_id")) {
                        JsonNode node = item.get(field);
                        if (node != null && node.isTextual()) {
                            chunkId = node.asText().trim();
                            break;
                        }
                    }
                }
                if (chunkId == null || chunkId.isEmpty()) {
                    continue;
                }
                if (!validIds.contains(chunkId)) {
                    log.warn("[RAG-RERANK] discarding LLM chunkId not in candidate set: '{}'", chunkId);
                    continue;
                }
                if (seen.add(chunkId)) {
                    selected.add(chunkId);
                }
            }
            if (selected.isEmpty()) {
                if (array.isEmpty()) {
                    return Optional.of(List.of());
                }
                log.warn("[RAG-RERANK] LLM returned {} item(s) but none is a valid candidate chunkId, treating as degraded",
                        array.size());
                return Optional.empty();
            }
            return Optional.of(List.copyOf(selected));
        } catch (Exception e) {
            log.warn("[RAG-RERANK] failed to parse LLM JSON: {}", e.getMessage());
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
            String costSession = properties.getRag().getRerankCostSession();
            if (costSession == null || costSession.isBlank()) {
                costSession = DEFAULT_COST_SESSION;
            }
            TokenUsage tokenUsage = TokenUsage.of(input, output);
            log.info("[RAG-RERANK] usage userId={} session={} in={} out={} cost=¥{}",
                    userId, costSession, input, output, tokenUsage.cost());
            if (costTracker != null && userId != null) {
                try {
                    costTracker.record(userId, costSession, tokenUsage);
                } catch (Exception e) {
                    log.warn("[RAG-RERANK] failed to record cost usage: {}", e.getMessage());
                }
            }
        } catch (Exception e) {
            log.warn("[RAG-RERANK] failed to read LLM usage: {}", e.getMessage());
        }
    }

    private static String extractText(ChatResponse response) {
        if (response == null || response.getResult() == null
                || response.getResult().getOutput() == null) {
            return null;
        }
        return response.getResult().getOutput().getText();
    }

    public static String stripJsonWrapper(String response) {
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
