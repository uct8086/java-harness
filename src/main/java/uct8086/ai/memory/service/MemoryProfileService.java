package uct8086.ai.memory.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import org.springframework.stereotype.Service;
import uct8086.ai.common.model.TokenUsage;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.core.config.ModelOptionResolver;
import uct8086.ai.core.cost.CostTracker;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import uct8086.ai.memory.model.MemoryEntry;
import uct8086.ai.memory.model.MemoryKind;
import uct8086.ai.memory.support.MemoryLlmJson;
import uct8086.ai.memory.support.MemoryProfileRules;
import uct8086.ai.memory.support.MemorySanitizer;
import uct8086.ai.memory.model.MemorySourceType;
import uct8086.ai.memory.model.MemoryStatus;

/**
 * Aggregated user profile summary management.
 *
 * <p>A profile summary is an active memory with a category from
 * {@code uct8086.ai.memory.profile-categories} and {@code kind=summary}. It is the single
 * structured, readable profile text (name/birthday/birth time/gender/job/location/...)
 * merged from scattered profile facts. The service can:
 * <ul>
 *   <li>find the active profile summary (or all active summaries) for a user;</li>
 *   <li>synthesize/rebuild the summary from active profile facts through the chat model
 *       (strict JSON, any failure degrades to no-op);</li>
 *   <li>upsert a summary proposed by consolidation and merge scattered profile facts into it
 *       via {@link MemoryService#mergeDuplicate} (history + vector sync preserved).</li>
 * </ul>
 */
@Service
public class MemoryProfileService {

    private static final Logger log = LoggerFactory.getLogger(MemoryProfileService.class);

    static final String COST_SESSION = "memory-profile";
    private static final int MAX_SUMMARY_CONTENT_CHARS = 2000;
    private static final int MAX_FACT_CONTENT_CHARS = 500;
    private static final int MAX_EXISTING_SUMMARY_CHARS = 2500;
    private static final int MAX_REASON_CHARS = 200;
    static final int MAX_TOKENS = 1200;

    private final MemoryService memoryService;
    private final ChatModel chatModel;
    private final ObjectMapper objectMapper;
    private final HarnessProperties properties;
    private final MemorySanitizer sanitizer;
    private final CostTracker costTracker;
    private final Environment environment;

    public MemoryProfileService(MemoryService memoryService,
                                @Qualifier("openAiChatModel") ChatModel chatModel,
                                ObjectMapper objectMapper,
                                HarnessProperties properties,
                                MemorySanitizer sanitizer,
                                CostTracker costTracker,
                                Environment environment) {
        this.memoryService = memoryService;
        this.chatModel = chatModel;
        this.objectMapper = objectMapper;
        this.properties = properties;
        this.sanitizer = sanitizer;
        this.costTracker = costTracker;
        this.environment = environment;
    }

    // ========== Reads ==========

    public List<MemoryEntry> listActiveProfileSummaries(Long userId) {
        if (userId == null) {
            return List.of();
        }
        Set<String> profileCategories = MemoryProfileRules.profileCategories(properties);
        List<MemoryEntry> active;
        try {
            active = memoryService.listActive(userId);
        } catch (Exception e) {
            log.warn("[MEMORY-PROFILE] userId={} failed to list active memories: {}", userId, e.getMessage());
            return List.of();
        }
        if (active == null || active.isEmpty()) {
            return List.of();
        }
        return active.stream()
                .filter(entry -> MemoryProfileRules.isProfileSummary(entry, profileCategories))
                .filter(this::isUsable)
                .sorted(Comparator
                        .comparing((MemoryEntry e) -> Boolean.TRUE.equals(e.verified()), Comparator.reverseOrder())
                        .thenComparing(e -> e.importance() == null ? 0 : e.importance(), Comparator.reverseOrder())
                        .thenComparing(e -> e.updatedAt() == null ? Instant.EPOCH : e.updatedAt(),
                                Comparator.reverseOrder())
                        .thenComparing(e -> e.createdAt() == null ? Instant.EPOCH : e.createdAt(),
                                Comparator.reverseOrder()))
                .toList();
    }

    public Optional<MemoryEntry> findActiveProfileSummary(Long userId) {
        List<MemoryEntry> summaries = listActiveProfileSummaries(userId);
        return summaries.isEmpty() ? Optional.empty() : Optional.of(summaries.get(0));
    }

    private List<MemoryEntry> activeProfileFacts(Long userId, int maxFacts) {
        Set<String> profileCategories = MemoryProfileRules.profileCategories(properties);
        List<MemoryEntry> active;
        try {
            active = memoryService.listActive(userId);
        } catch (Exception e) {
            log.warn("[MEMORY-PROFILE] userId={} failed to list active memories: {}", userId, e.getMessage());
            return List.of();
        }
        if (active == null || active.isEmpty()) {
            return List.of();
        }
        return active.stream()
                .filter(entry -> MemoryProfileRules.isProfileFact(entry, profileCategories))
                .filter(this::isUsable)
                .sorted(Comparator
                        .comparing((MemoryEntry e) -> Boolean.TRUE.equals(e.verified()), Comparator.reverseOrder())
                        .thenComparing(e -> e.importance() == null ? 0 : e.importance(), Comparator.reverseOrder())
                        .thenComparing(e -> e.updatedAt() == null ? Instant.EPOCH : e.updatedAt(),
                                Comparator.reverseOrder())
                        .thenComparing(e -> e.createdAt() == null ? Instant.EPOCH : e.createdAt(),
                                Comparator.reverseOrder()))
                .limit(Math.max(1, maxFacts))
                .toList();
    }

    private boolean isUsable(MemoryEntry entry) {
        return entry != null && entry.id() != null && !entry.id().isBlank()
                && entry.content() != null && !entry.content().isBlank()
                && entry.isActive() && !sanitizer.containsSecret(entry.content());
    }

    // ========== Apply (shared by consolidation + synthesis) ==========

    /**
     * Create or update the user's primary profile summary and merge any additional old
     * active summaries into it.
     *
     * @return result containing the summary id and change flags; {@code summaryId} is null
     *         when content is blank/rejected or profile summary is disabled
     */
    public ProfileUpsertResult upsertProfileSummary(Long userId, String content, Integer importance,
                                                    String actor, String sourceRef, String reason) {
        HarnessProperties.Memory cfg = properties.getMemory();
        if (userId == null || !cfg.isEnabled() || !cfg.isProfileSummaryEnabled()) {
            return new ProfileUpsertResult(null, false, false, 0);
        }
        MemorySanitizer.SanitizeResult sanitized = sanitizer.sanitizeOrReject(content);
        if (!sanitized.accepted()) {
            log.warn("[MEMORY-PROFILE] userId={} profile summary rejected: {}", userId, sanitized.reason());
            return new ProfileUpsertResult(null, false, false, 0);
        }
        String summaryContent = truncate(sanitized.normalizedContent(), MAX_SUMMARY_CONTENT_CHARS);
        String canonicalCategory = MemoryProfileRules.profileCategories(properties).iterator().next();
        String summaryKind = MemoryKind.SUMMARY.value();
        Instant now = Instant.now();

        List<MemoryEntry> summaries = listActiveProfileSummaries(userId);
        MemoryEntry primary = summaries.isEmpty() ? null : summaries.get(0);
        MemoryEntry saved;
        boolean created = false;
        boolean updated = false;
        if (primary != null) {
            int imp = importance != null ? MemoryEntry.clampImportance(importance)
                    : MemoryEntry.clampImportance(primary.importance());
            String sourceType = primary.sourceType() != null && !primary.sourceType().isBlank()
                    ? primary.sourceType() : MemorySourceType.CONSOLIDATOR.value();
            String ref = primary.sourceRef() != null && !primary.sourceRef().isBlank()
                    ? primary.sourceRef() : sourceRef;
            MemoryEntry entry = new MemoryEntry(
                    primary.id(), canonicalCategory, summaryContent, primary.createdAt(), now,
                    "user", String.valueOf(userId), summaryKind, MemoryStatus.ACTIVE.value(),
                    sourceType, ref, imp, Boolean.TRUE.equals(primary.verified()),
                    primary.confidence(), primary.supersedesId(), sanitizer.hash(summaryContent),
                    primary.accessCount(), primary.lastAccessedAt(),
                    primary.validFrom() != null ? primary.validFrom() : now, null, null);
            saved = memoryService.update(userId, entry, actor, null,
                    reason == null || reason.isBlank() ? "profile summary update" : reason);
            updated = true;
        } else {
            int imp = importance != null ? MemoryEntry.clampImportance(importance)
                    : MemoryEntry.MAX_IMPORTANCE;
            MemoryEntry entry = new MemoryEntry(
                    canonicalCategory, summaryContent, summaryKind,
                    MemorySourceType.CONSOLIDATOR.value(), imp, sourceRef, false);
            saved = memoryService.save(userId, entry, actor, null,
                    reason == null || reason.isBlank() ? "profile summary create" : reason);
            created = true;
        }

        int extraMerged = 0;
        if (saved != null && saved.id() != null) {
            for (int i = 1; i < summaries.size(); i++) {
                String extraId = summaries.get(i).id();
                if (extraId == null || extraId.equals(saved.id())) {
                    continue;
                }
                try {
                    if (memoryService.mergeDuplicate(userId, saved.id(), extraId, actor,
                            "merged duplicate profile summary")) {
                        extraMerged++;
                    }
                } catch (Exception e) {
                    log.warn("[MEMORY-PROFILE] userId={} failed to merge summary {} into {}: {}",
                            userId, extraId, saved.id(), e.getMessage());
                }
            }
        }
        log.info("[MEMORY-PROFILE] userId={} profileSummary id={} created={} updated={} extraSummariesMerged={}",
                userId, saved == null ? null : saved.id(), created, updated, extraMerged);
        return new ProfileUpsertResult(saved == null ? null : saved.id(), created, updated, extraMerged);
    }

    /**
     * Merge validated profile facts into the profile summary via
     * {@link MemoryService#mergeDuplicate} (superseded + history + vector removal).
     *
     * @param allowedIds optional allow-list (from the facts shown to the LLM); when non-null
     *                   ids outside it are ignored with a warning
     * @return number of facts merged
     */
    public int mergeProfileFactsIntoSummary(Long userId, String summaryId,
                                            Collection<String> sourceMemoryIds,
                                            Set<String> allowedIds, String actor, String reason) {
        return mergeProfileFactsIntoSummaryDetailed(userId, summaryId, sourceMemoryIds,
                allowedIds, actor, reason).merged();
    }

    /**
     * Detailed variant returning the ids actually merged (for maintenance/API merge-pair
     * reporting).
     */
    public ProfileFactMergeResult mergeProfileFactsIntoSummaryDetailed(
            Long userId, String summaryId, Collection<String> sourceMemoryIds,
            Set<String> allowedIds, String actor, String reason) {
        if (userId == null || summaryId == null || summaryId.isBlank()
                || sourceMemoryIds == null || sourceMemoryIds.isEmpty()) {
            return new ProfileFactMergeResult(0, List.of());
        }
        Set<String> seen = new LinkedHashSet<>();
        List<String> mergedIds = new ArrayList<>();
        for (String rawId : sourceMemoryIds) {
            if (rawId == null || rawId.isBlank()) {
                continue;
            }
            String sourceId = rawId.trim();
            if (sourceId.equals(summaryId) || !seen.add(sourceId)) {
                continue;
            }
            if (allowedIds != null && !allowedIds.contains(sourceId)) {
                log.warn("[MEMORY-PROFILE] userId={} ignored sourceMemoryId not in profile facts: {}",
                        userId, sourceId);
                continue;
            }
            try {
                if (memoryService.mergeDuplicate(userId, summaryId, sourceId, actor,
                        reason == null || reason.isBlank() ? "merged into profile summary" : reason)) {
                    mergedIds.add(sourceId);
                }
            } catch (Exception e) {
                log.warn("[MEMORY-PROFILE] userId={} failed to merge fact {} into summary {}: {}",
                        userId, sourceId, summaryId, e.getMessage());
            }
        }
        return new ProfileFactMergeResult(mergedIds.size(), List.copyOf(mergedIds));
    }

    // ========== Synthesis (maintenance / consolidation fallback / future API) ==========

    /**
     * Synthesize (or rebuild) the user's profile summary from active profile facts through
     * the chat model. Returns the total change count (summary create/update + merged facts).
     */
    public int synthesizeProfileSummary(Long userId, String actor, String sourceRef) {
        return synthesizeProfileSummaryResult(userId, actor, sourceRef).totalChanges();
    }

    /**
     * Detailed variant used by maintenance/API stats.
     */
    public ProfileSynthesisResult synthesizeProfileSummaryResult(Long userId, String actor, String sourceRef) {
        return synthesizeProfileSummaryOutcome(userId, actor, sourceRef).result();
    }

    /**
     * Detailed synthesis variant exposing the summary id and the fact ids actually merged
     * (used by maintenance merge-pair reporting).
     */
    public ProfileSynthesisOutcome synthesizeProfileSummaryOutcome(Long userId, String actor, String sourceRef) {
        SynthesisPlan plan = prepareSynthesis(userId);
        if (plan == null) {
            return ProfileSynthesisOutcome.empty();
        }
        SynthesisDraft draft = plan.draft();
        ProfileUpsertResult upsert = upsertProfileSummary(userId, draft.content(), draft.importance(),
                actor, sourceRef, draft.reason());
        if (upsert.summaryId() == null) {
            return ProfileSynthesisOutcome.empty();
        }
        ProfileFactMergeResult mergeResult = mergeProfileFactsIntoSummaryDetailed(
                userId, upsert.summaryId(), plan.validSourceIds(), plan.validIds(),
                actor, "merged into profile summary");
        int totalFactsMerged = mergeResult.merged() + upsert.extraSummariesMerged();
        boolean summaryUpdated = upsert.created() || upsert.updated();
        int totalChanges = (summaryUpdated ? 1 : 0) + totalFactsMerged;
        log.info("[MEMORY-PROFILE] userId={} synthesis done: summaryId={} created={} updated={} "
                        + "factsMerged={} extraSummariesMerged={} sourceIds={}",
                userId, upsert.summaryId(), upsert.created(), upsert.updated(),
                mergeResult.merged(), upsert.extraSummariesMerged(), plan.validSourceIds().size());
        ProfileSynthesisResult result = new ProfileSynthesisResult(summaryUpdated, totalFactsMerged,
                upsert.extraSummariesMerged(), totalChanges);
        return new ProfileSynthesisOutcome(result, upsert.summaryId(),
                mergeResult.mergedIds(), upsert.extraSummariesMerged());
    }

    /**
     * Dry-run preview: calls the synthesis LLM (if facts exist) and returns the proposed
     * summary content/source ids without writing anything to MySQL/history/vector.
     * Returns {@code null} when disabled, no facts, or LLM/parse failure.
     */
    public ProfileSynthesisPreview previewSynthesis(Long userId) {
        SynthesisPlan plan = prepareSynthesis(userId);
        if (plan == null) {
            return null;
        }
        SynthesisDraft draft = plan.draft();
        Integer importance = draft.importance() != null
                ? MemoryEntry.clampImportance(draft.importance()) : MemoryEntry.MAX_IMPORTANCE;
        return new ProfileSynthesisPreview(draft.content(), importance,
                plan.validSourceIds(), draft.reason());
    }

    private SynthesisPlan prepareSynthesis(Long userId) {
        HarnessProperties.Memory cfg = properties.getMemory();
        if (userId == null || !cfg.isEnabled() || !cfg.isProfileSummaryEnabled() || chatModel == null) {
            return null;
        }
        int maxFacts = cfg.getProfileSummaryMaxFacts() > 0 ? cfg.getProfileSummaryMaxFacts() : 40;
        List<MemoryEntry> facts = activeProfileFacts(userId, maxFacts);
        if (facts.isEmpty()) {
            log.info("[MEMORY-PROFILE] userId={} no active profile facts, skip synthesis", userId);
            return null;
        }
        List<MemoryEntry> summaries = listActiveProfileSummaries(userId);
        MemoryEntry existingSummary = summaries.isEmpty() ? null : summaries.get(0);
        String prompt = buildSynthesisPrompt(facts, existingSummary);
        String model = ModelOptionResolver.resolveModel(
                cfg.getSemanticDedupeModel(), chatModel, environment,
                properties == null ? null : properties.getModel());
        if (model == null) {
            log.warn("[MEMORY-PROFILE] userId={} no model resolved (semantic-dedupe-model blank and "
                    + "main model unresolved), skip synthesis", userId);
            return null;
        }
        OpenAiChatOptions options = OpenAiChatOptions.builder()
                .model(model)
                .temperature(0.0)
                .maxTokens(MAX_TOKENS)
                .build();

        SynthesisDraft draft;
        try {
            ChatResponse response = chatModel.call(new Prompt(List.of(new UserMessage(prompt)), options));
            recordUsage(userId, model, response);
            String output = extractText(response);
            draft = parseSynthesis(output);
        } catch (Exception e) {
            log.warn("[MEMORY-PROFILE] userId={} synthesis LLM failed model={}, degrade to no-op: {}",
                    userId, model, e.getMessage());
            return null;
        }
        if (draft == null) {
            log.warn("[MEMORY-PROFILE] userId={} synthesis returned empty/invalid output model={}, "
                    + "degrade to no-op", userId, model);
            return null;
        }
        Set<String> validIds = new LinkedHashSet<>();
        for (MemoryEntry fact : facts) {
            validIds.add(fact.id());
        }
        List<String> validSourceIds = draft.sourceMemoryIds().stream()
                .filter(validIds::contains)
                .distinct()
                .toList();
        long invalidSourceCount = draft.sourceMemoryIds().stream()
                .filter(id -> !validIds.contains(id))
                .count();
        if (invalidSourceCount > 0) {
            log.warn("[MEMORY-PROFILE] userId={} ignored {} sourceMemoryIds not in profile facts",
                    userId, invalidSourceCount);
        }
        return new SynthesisPlan(draft, validIds, validSourceIds);
    }

    private String buildSynthesisPrompt(List<MemoryEntry> facts, MemoryEntry existingSummary) {
        StringBuilder sb = new StringBuilder();
        sb.append("""
                你是一个用户档案整理助手。请根据下面的「现有档案摘要」（可能为空）和「用户档案事实」，
                合成一条完整、简洁、可读的中文用户档案文本（把姓名、生日、出生时间、性别、职业、所在地、
                联系方式等可用信息合并进去，不要遗漏仍有价值的旧信息，冲突时以最新事实为准）。
                输出格式示例：用户档案：姓名：张三；生日：农历1992年正月廿一；出生时间：早上 9:30；性别：男；职业：工程师；所在地：上海。
                要求：
                - 只输出严格 JSON 对象（不要 markdown 代码围栏）：
                  {"content":"用户档案：...","importance":5,"sourceMemoryIds":["被并入的档案事实 id"],"reason":"简短理由"}
                - sourceMemoryIds 只能使用下列事实列表中的 id；只列出其内容已被合并进档案的事实 id；
                - 不要输出密码/密钥/令牌等敏感信息；
                - 若信息不足以形成档案，也请根据已有事实输出当前最完整版本。
                现有档案摘要：
                """);
        sb.append(existingSummary == null ? "（无）" : truncate(existingSummary.content(), MAX_EXISTING_SUMMARY_CHARS));
        sb.append("\n用户档案事实列表（id 必须来自以下列表）：\n");
        for (MemoryEntry fact : facts) {
            sb.append("- id: ").append(fact.id()).append('\n');
            sb.append("  category: ").append(nullSafe(fact.category())).append('\n');
            sb.append("  kind: ").append(MemoryKind.normalize(fact.kind(), MemoryKind.FACT)).append('\n');
            sb.append("  importance: ").append(MemoryEntry.clampImportance(fact.importance())).append('\n');
            sb.append("  content: ").append(truncate(fact.content(), MAX_FACT_CONTENT_CHARS)).append('\n');
        }
        return sb.toString();
    }

    SynthesisDraft parseSynthesis(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String json = MemoryLlmJson.stripWrapper(raw);
        try {
            JsonNode root = objectMapper.readTree(json);
            if (root == null || !root.isObject()) {
                return null;
            }
            String content = text(root, "content");
            if (content == null || content.isBlank()) {
                return null;
            }
            MemorySanitizer.SanitizeResult sanitized = sanitizer.sanitizeOrReject(content);
            if (!sanitized.accepted()) {
                log.warn("[MEMORY-PROFILE] synthesis content rejected: {}", sanitized.reason());
                return null;
            }
            int maxFacts = properties.getMemory().getProfileSummaryMaxFacts() > 0
                    ? properties.getMemory().getProfileSummaryMaxFacts() : 40;
            Integer importance = parseImportance(root.get("importance"));
            List<String> sourceIds = new ArrayList<>();
            JsonNode idsNode = root.get("sourceMemoryIds");
            if (idsNode != null && idsNode.isArray()) {
                for (JsonNode idNode : idsNode) {
                    if (idNode == null || idNode.isNull()) {
                        continue;
                    }
                    String id = idNode.asText();
                    if (id != null && !id.isBlank()) {
                        sourceIds.add(id.trim());
                        if (sourceIds.size() >= maxFacts) {
                            break;
                        }
                    }
                }
            }
            String reason = text(root, "reason");
            reason = reason == null || reason.isBlank()
                    ? "profile summary synthesis" : truncate(reason.trim(), MAX_REASON_CHARS);
            return new SynthesisDraft(truncate(sanitized.normalizedContent(), MAX_SUMMARY_CONTENT_CHARS),
                    importance, sourceIds, reason);
        } catch (Exception e) {
            log.warn("[MEMORY-PROFILE] failed to parse synthesis JSON: {}", e.getMessage());
            return null;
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
            log.info("[MEMORY-PROFILE] usage userId={} model={} session={} in={} out={} cost=¥{}",
                    userId, model, COST_SESSION, input, output, tokenUsage.cost());
            if (costTracker != null && userId != null) {
                try {
                    costTracker.record(userId, COST_SESSION, tokenUsage);
                } catch (Exception e) {
                    log.warn("[MEMORY-PROFILE] failed to record cost usage: {}", e.getMessage());
                }
            }
        } catch (Exception e) {
            log.debug("[MEMORY-PROFILE] usage recording skipped: {}", e.getMessage());
        }
    }

    private static String extractText(ChatResponse response) {
        if (response == null || response.getResult() == null
                || response.getResult().getOutput() == null) {
            return null;
        }
        return response.getResult().getOutput().getText();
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
            return null;
        }
        String trimmed = value.trim();
        return trimmed.length() <= max ? trimmed : trimmed.substring(0, max);
    }

    // ========== Records ==========

    public record ProfileUpsertResult(String summaryId, boolean created, boolean updated,
                                      int extraSummariesMerged) {
    }

    public record ProfileSynthesisResult(boolean summaryUpdated, int factsMerged,
                                         int extraSummariesMerged, int totalChanges) {
        public static ProfileSynthesisResult empty() {
            return new ProfileSynthesisResult(false, 0, 0, 0);
        }
    }

    public record ProfileFactMergeResult(int merged, List<String> mergedIds) {
        public ProfileFactMergeResult {
            mergedIds = mergedIds == null ? List.of() : List.copyOf(mergedIds);
        }
    }

    public record ProfileSynthesisOutcome(ProfileSynthesisResult result, String summaryId,
                                          List<String> mergedFactIds, int extraSummariesMerged) {
        public ProfileSynthesisOutcome {
            mergedFactIds = mergedFactIds == null ? List.of() : List.copyOf(mergedFactIds);
        }

        public static ProfileSynthesisOutcome empty() {
            return new ProfileSynthesisOutcome(ProfileSynthesisResult.empty(), null, List.of(), 0);
        }
    }

    public record ProfileSynthesisPreview(String content, Integer importance,
                                          List<String> sourceMemoryIds, String reason) {
        public ProfileSynthesisPreview {
            sourceMemoryIds = sourceMemoryIds == null ? List.of() : List.copyOf(sourceMemoryIds);
        }
    }

    record SynthesisDraft(String content, Integer importance, List<String> sourceMemoryIds, String reason) {
    }

    private record SynthesisPlan(SynthesisDraft draft, Set<String> validIds,
                                 List<String> validSourceIds) {
    }
}
