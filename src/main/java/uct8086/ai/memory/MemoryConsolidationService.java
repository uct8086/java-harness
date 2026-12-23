package uct8086.ai.memory;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import uct8086.ai.auth.entity.UserEntity;
import uct8086.ai.auth.mapper.UserMapper;
import uct8086.ai.common.model.TokenUsage;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.core.cost.CostTracker;
import uct8086.ai.persistence.MessageEntity;
import uct8086.ai.persistence.MessageMapper;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * "Dreaming-lite" memory consolidation: periodically reads each user's new messages since
 * the last watermark, asks the chat model to extract durable facts/preferences/rules, and
 * stores them through {@link MemoryService} (which normalizes, dedupes, writes history and
 * syncs the vector index).
 *
 * <p>v1 hardening over the original implementation:
 * <ul>
 *   <li>Redis {@code SET NX EX} per-user lock (skips when another run holds it);</li>
 *   <li>watermark Redis access is best-effort (falls back to 0 / logs on Redis errors);</li>
 *   <li>batch size and transcript character budget are configurable (context-window safe);</li>
 *   <li>LLM prompt requests {@code category/content/kind/importance} and tolerates invalid JSON;</li>
 *   <li>secrets are rejected and duplicate content within a batch is counted/skipped;</li>
 *   <li>LLM usage is recorded through {@link CostTracker} when available (never fully bypassed).</li>
 * </ul>
 */
@Service
public class MemoryConsolidationService {

    private static final Logger log = LoggerFactory.getLogger(MemoryConsolidationService.class);

    public static final String WATERMARK_PREFIX = "harness:memory:watermark:";
    public static final String LOCK_PREFIX = "harness:memory:consolidate:lock:";
    private static final String CONSOLIDATION_COST_SESSION = "memory-consolidation";

    private final UserMapper userMapper;
    private final MessageMapper messageMapper;
    private final MemoryService memoryService;
    private final ChatModel chatModel;
    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final HarnessProperties properties;
    private final CostTracker costTracker;
    private final MemorySanitizer sanitizer;

    public MemoryConsolidationService(UserMapper userMapper,
                                      MessageMapper messageMapper,
                                      MemoryService memoryService,
                                      @Qualifier("openAiChatModel") ChatModel chatModel,
                                      StringRedisTemplate redisTemplate,
                                      ObjectMapper objectMapper,
                                      HarnessProperties properties,
                                      CostTracker costTracker,
                                      MemorySanitizer sanitizer) {
        this.userMapper = userMapper;
        this.messageMapper = messageMapper;
        this.memoryService = memoryService;
        this.chatModel = chatModel;
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
        this.properties = properties;
        this.costTracker = costTracker;
        this.sanitizer = sanitizer;
    }

    /**
     * Periodic consolidation. Default: every hour. Override via
     * {@code uct8086.ai.memory.consolidation-cron} in application.yml.
     */
    @Scheduled(cron = "${uct8086.ai.memory.consolidation-cron:0 0 * * * *}")
    public void consolidateAllUsers() {
        if (!properties.getMemory().isEnabled()) {
            log.info("[MEMORY-CONSOLIDATE] memory disabled, skip scheduled consolidation");
            return;
        }
        log.info("[MEMORY-CONSOLIDATE] 定时记忆总结任务触发");
        List<UserEntity> users;
        try {
            users = userMapper.selectList(null);
        } catch (Exception e) {
            log.warn("[MEMORY-CONSOLIDATE] failed to list users, skip: {}", e.getMessage());
            return;
        }
        if (users == null || users.isEmpty()) {
            log.info("[MEMORY-CONSOLIDATE] 无用户，跳过");
            return;
        }
        int processed = 0;
        for (UserEntity user : users) {
            if (!user.isEnabled()) {
                continue;
            }
            try {
                consolidate(user.getId());
                processed++;
            } catch (Exception e) {
                log.warn("[MEMORY-CONSOLIDATE] failed for user {}: {}", user.getId(), e.getMessage());
            }
        }
        log.info("[MEMORY-CONSOLIDATE] 定时总结完成，处理 {} / {} 个用户", processed, users.size());
    }

    /**
     * Consolidate a single user's new messages into memories (skips when fewer than
     * {@code consolidation-min-messages} new messages are available).
     */
    public void consolidate(Long userId) {
        runConsolidation(userId, properties.getMemory().getConsolidationMinMessages());
    }

    /**
     * Force-consolidate a user now (manual API trigger); 1 new message is enough.
     */
    public int consolidateNow(Long userId) {
        return runConsolidation(userId, 1);
    }

    private int runConsolidation(Long userId, int minMessages) {
        if (userId == null || !properties.getMemory().isEnabled()) {
            return 0;
        }
        String lockKey = LOCK_PREFIX + userId;
        String lockToken = UUID.randomUUID().toString();
        boolean locked = false;
        try {
            Boolean acquired = redisTemplate.opsForValue().setIfAbsent(
                    lockKey, lockToken,
                    Duration.ofSeconds(Math.max(5, properties.getMemory().getConsolidationLockSeconds())));
            if (Boolean.FALSE.equals(acquired)) {
                log.info("[MEMORY-CONSOLIDATE] userId={} 未获取到分布式锁，跳过本次整理", userId);
                return 0;
            }
            locked = Boolean.TRUE.equals(acquired);
        } catch (Exception e) {
            // Redis outage should not permanently disable consolidation; proceed degraded.
            log.warn("[MEMORY-CONSOLIDATE] userId={} lock unavailable, proceeding without lock: {}",
                    userId, e.getMessage());
        }

        try {
            long watermark = loadWatermark(userId);
            int batchSize = Math.max(1, properties.getMemory().getConsolidationBatchSize());
            List<MessageEntity> messages =
                    messageMapper.findByUserIdAndIdGreaterThan(userId, watermark, batchSize);
            if (messages == null || messages.isEmpty()) {
                log.info("[MEMORY-CONSOLIDATE] userId={} 无新消息 (水位线={})，跳过", userId, watermark);
                return 0;
            }
            int minRequired = Math.max(1, minMessages);
            if (messages.size() < minRequired) {
                log.info("[MEMORY-CONSOLIDATE] userId={} 新消息 {} 条(水位线={})，不足 {} 条，跳过",
                        userId, messages.size(), watermark, minRequired);
                return 0;
            }

            int maxChars = Math.max(100, properties.getMemory().getConsolidationBatchChars());
            Transcript transcript = buildTranscript(messages, maxChars);
            if (transcript.text().isBlank()) {
                log.warn("[MEMORY-CONSOLIDATE] userId={} transcript 为空，跳过", userId);
                return 0;
            }
            long nextWatermark = transcript.lastIncludedMessageId() != null
                    ? transcript.lastIncludedMessageId()
                    : messages.get(messages.size() - 1).getId();

            log.info("[MEMORY-CONSOLIDATE] userId={} 开始总结，读取新消息 {} 条(水位线={})，纳入 {} 条 / {} chars",
                    userId, messages.size(), watermark, transcript.includedCount(), transcript.text().length());

            List<ExtractedMemory> extracted = extractMemories(userId, transcript.text());
            String sourceRef = buildSourceRef(messages, transcript.includedCount(), nextWatermark);

            Set<String> seenHashes = new HashSet<>();
            int saved = 0;
            int skipped = 0;
            int duplicates = 0;
            for (ExtractedMemory memory : extracted) {
                if (memory == null || memory.content() == null || memory.content().isBlank()) {
                    continue;
                }
                MemorySanitizer.SanitizeResult sanitized = sanitizer.sanitizeOrReject(memory.content());
                if (!sanitized.accepted()) {
                    log.warn("[MEMORY-CONSOLIDATE] userId={} skipped extracted memory: {}",
                            userId, sanitized.reason());
                    skipped++;
                    continue;
                }
                if (!seenHashes.add(sanitized.contentHash())) {
                    duplicates++;
                    continue;
                }
                MemoryKind kind = MemoryKind.from(memory.kind());
                if (kind == null) {
                    kind = MemoryKind.FACT;
                }
                int importance = memory.importance() != null
                        ? MemoryEntry.clampImportance(memory.importance())
                        : properties.getMemory().getDefaultImportance();
                String category = memory.category() == null || memory.category().isBlank()
                        ? "general" : memory.category().trim();
                MemoryEntry entry = new MemoryEntry(
                        category,
                        sanitized.normalizedContent(),
                        kind.value(),
                        MemorySourceType.CONSOLIDATOR.value(),
                        importance,
                        sourceRef,
                        false);
                try {
                    memoryService.save(userId, entry, MemoryService.ACTOR_CONSOLIDATOR,
                            null, "auto consolidation");
                    saved++;
                    log.info("[MEMORY-CONSOLIDATE] userId={} 提取记忆 [{}|{}|importance={}] {}",
                            userId, category, kind.value(), importance, sanitized.normalizedContent());
                } catch (Exception e) {
                    log.warn("[MEMORY-CONSOLIDATE] userId={} save failed: {}", userId, e.getMessage());
                    skipped++;
                }
            }

            // Advance watermark even when the LLM extracted nothing/invalid JSON, mirroring the
            // original incremental semantics (avoid repeatedly re-reading the same batch).
            saveWatermark(userId, nextWatermark);
            log.info("[MEMORY-CONSOLIDATE] userId={} 总结完成: extracted={} saved={} skipped={} duplicates={} 水位线->{}",
                    userId, extracted.size(), saved, skipped, duplicates, nextWatermark);
            return saved;
        } catch (Exception e) {
            log.warn("[MEMORY-CONSOLIDATE] userId={} failed, degraded (no state mutated beyond watermark): {}",
                    userId, e.getMessage());
            return 0;
        } finally {
            if (locked) {
                try {
                    redisTemplate.delete(lockKey);
                } catch (Exception e) {
                    log.warn("[MEMORY-CONSOLIDATE] userId={} failed to release lock: {}", userId, e.getMessage());
                }
            }
        }
    }

    /**
     * Ask the chat model to extract durable memories from the (already truncated) transcript.
     * Any LLM/JSON failure degrades to an empty list (logged, never thrown).
     */
    protected List<ExtractedMemory> extractMemories(Long userId, String transcript) {
        String prompt = """
                你是一个记忆提取器。请阅读下面的对话，提取「未来会话仍然有价值」的稳定事实、用户偏好和规则
                （例如：姓名、职业、技术栈偏好、项目背景、沟通习惯、长期规则等）。
                不要提取：对话过程、临时问题、一次性信息、易变状态、助手已经知道的一般性内容，以及任何密码/密钥/令牌等敏感信息。
                如果没有值得长期记住的内容，输出空数组 []。

                只输出严格的 JSON 数组，每个元素包含 category、content、kind、importance 字段：
                - category: 简短分类（如 preference / profile / rule / project）
                - content: 一句话记忆内容（使用中文或用户原语言）
                - kind: fact | preference | rule | summary
                - importance: 1-5 的整数（长期重要规则/偏好用 4-5）

                示例：
                [{"category":"preference","content":"用户偏好用中文回答","kind":"preference","importance":4}]

                对话如下：
                %s
                """.formatted(transcript);

        try {
            ChatResponse chatResponse = chatModel.call(new Prompt(prompt));
            String response = extractText(chatResponse);
            recordUsage(userId, chatResponse);
            if (response == null || response.isBlank()) {
                return List.of();
            }
            String json = extractJson(response);
            return parseExtractedMemories(json);
        } catch (Exception e) {
            log.warn("[MEMORY-CONSOLIDATE] userId={} memory extraction failed: {}", userId, e.getMessage());
            return List.of();
        }
    }

    private static String extractText(ChatResponse chatResponse) {
        if (chatResponse == null) {
            return null;
        }
        Generation generation = chatResponse.getResult();
        if (generation == null || generation.getOutput() == null) {
            return null;
        }
        return generation.getOutput().getText();
    }

    /**
     * Best-effort usage accounting so consolidation LLM calls are visible to cost tracking
     * instead of completely bypassing {@link CostTracker}.
     */
    private void recordUsage(Long userId, ChatResponse chatResponse) {
        try {
            if (chatResponse == null || chatResponse.getMetadata() == null) {
                return;
            }
            var usage = chatResponse.getMetadata().getUsage();
            if (usage == null || usage.getPromptTokens() == null) {
                return;
            }
            long input = usage.getPromptTokens();
            long output = usage.getCompletionTokens() != null ? usage.getCompletionTokens() : 0L;
            TokenUsage tokenUsage = TokenUsage.of(input, output);
            log.info("[MEMORY-CONSOLIDATE] userId={} LLM usage in={} out={} cost=¥{}",
                    userId, input, output, tokenUsage.cost());
            if (costTracker != null) {
                costTracker.record(userId, CONSOLIDATION_COST_SESSION, tokenUsage);
            }
        } catch (Exception e) {
            log.debug("[MEMORY-CONSOLIDATE] usage recording skipped: {}", e.getMessage());
        }
    }

    /**
     * Parse the LLM JSON array into {@link ExtractedMemory} records. Tolerates unknown fields
     * and numeric/string importance; malformed JSON degrades to an empty list.
     */
    protected List<ExtractedMemory> parseExtractedMemories(String json) {
        List<ExtractedMemory> result = new ArrayList<>();
        try {
            JsonNode root = objectMapper.readTree(json);
            if (root == null || !root.isArray()) {
                return result;
            }
            for (JsonNode node : root) {
                if (node == null || !node.isObject()) {
                    continue;
                }
                String content = text(node, "content");
                if (content == null || content.isBlank()) {
                    continue;
                }
                String category = text(node, "category");
                String kind = text(node, "kind");
                Integer importance = null;
                JsonNode importanceNode = node.get("importance");
                if (importanceNode != null && importanceNode.isNumber()) {
                    importance = importanceNode.asInt();
                } else if (importanceNode != null && importanceNode.isTextual()) {
                    try {
                        importance = Integer.parseInt(importanceNode.asText().trim());
                    } catch (NumberFormatException ignored) {
                        // keep default
                    }
                }
                result.add(new ExtractedMemory(category, content, kind, importance));
            }
        } catch (Exception e) {
            log.warn("[MEMORY-CONSOLIDATE] failed to parse LLM JSON, skip: {}", e.getMessage());
            return List.of();
        }
        return result;
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || value.isNull() ? null : value.asText();
    }

    /** Strip markdown code fences / surrounding text to isolate the JSON array. */
    private String extractJson(String response) {
        String s = response.trim();
        int start = s.indexOf('[');
        int end = s.lastIndexOf(']');
        if (start >= 0 && end > start) {
            return s.substring(start, end + 1);
        }
        return "[]";
    }

    /**
     * Build a bounded transcript (oldest first) and remember the last included message id so
     * the watermark never advances past content that was truncated away.
     */
    protected Transcript buildTranscript(List<MessageEntity> messages, int maxChars) {
        StringBuilder sb = new StringBuilder();
        Long lastIncludedId = null;
        int included = 0;
        if (messages == null) {
            return new Transcript("", null, 0);
        }
        for (MessageEntity m : messages) {
            if (sb.length() >= maxChars) {
                break;
            }
            String role;
            if ("user".equalsIgnoreCase(m.getRole())) {
                role = "用户";
            } else if ("assistant".equalsIgnoreCase(m.getRole())) {
                role = "助手";
            } else {
                role = m.getRole() == null ? "未知" : m.getRole();
            }
            String content = m.getContent() == null ? "" : m.getContent();
            String line = role + ": " + content + "\n";
            if (sb.length() + line.length() > maxChars) {
                int remaining = maxChars - sb.length();
                if (remaining > 20) {
                    sb.append(line, 0, remaining).append("…\n");
                    lastIncludedId = m.getId();
                    included++;
                }
                break;
            }
            sb.append(line);
            lastIncludedId = m.getId();
            included++;
        }
        return new Transcript(sb.toString(), lastIncludedId, included);
    }

    private String buildSourceRef(List<MessageEntity> messages, int includedCount, long lastId) {
        int limit = Math.min(messages.size(), Math.max(1, includedCount));
        Set<String> sessions = new LinkedHashSet<>();
        Long firstId = null;
        for (int i = 0; i < limit; i++) {
            MessageEntity m = messages.get(i);
            if (firstId == null) {
                firstId = m.getId();
            }
            if (m.getSessionId() != null && !m.getSessionId().isBlank()) {
                sessions.add(m.getSessionId());
            }
            if (sessions.size() >= 3) {
                break;
            }
        }
        StringBuilder sb = new StringBuilder();
        if (!sessions.isEmpty()) {
            sb.append("session=").append(String.join(",", sessions)).append(';');
        }
        sb.append("msg=").append(firstId == null ? "?" : firstId).append('-').append(lastId);
        String ref = sb.toString();
        return ref.length() <= 255 ? ref : ref.substring(0, 255);
    }

    private long loadWatermark(Long userId) {
        try {
            String raw = redisTemplate.opsForValue().get(WATERMARK_PREFIX + userId);
            if (raw == null || raw.isBlank()) {
                return 0L;
            }
            return Long.parseLong(raw);
        } catch (Exception e) {
            log.warn("[MEMORY-CONSOLIDATE] userId={} failed to read watermark, fallback 0: {}",
                    userId, e.getMessage());
            return 0L;
        }
    }

    private void saveWatermark(Long userId, long messageId) {
        try {
            redisTemplate.opsForValue().set(WATERMARK_PREFIX + userId, String.valueOf(messageId));
        } catch (Exception e) {
            log.warn("[MEMORY-CONSOLIDATE] userId={} failed to persist watermark {}: {}",
                    userId, messageId, e.getMessage());
        }
    }

    /**
     * A single extracted memory as requested from the LLM.
     */
    public record ExtractedMemory(String category, String content, String kind, Integer importance) {
    }

    /**
     * Bounded transcript plus the last message id actually included.
     */
    public record Transcript(String text, Long lastIncludedMessageId, int includedCount) {
    }
}
