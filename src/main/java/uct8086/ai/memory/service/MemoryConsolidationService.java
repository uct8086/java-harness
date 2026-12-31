package uct8086.ai.memory.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.env.Environment;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import uct8086.ai.auth.entity.UserEntity;
import uct8086.ai.auth.mapper.UserMapper;
import uct8086.ai.common.model.TokenUsage;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.core.config.ModelOptionResolver;
import uct8086.ai.core.cost.CostTracker;
import uct8086.ai.persistence.MessageEntity;
import uct8086.ai.persistence.MessageMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import uct8086.ai.memory.context.ConsolidationPlan;
import uct8086.ai.memory.context.MemoryContextSelector;
import uct8086.ai.memory.model.MemoryEntry;
import uct8086.ai.memory.model.MemoryKind;
import uct8086.ai.memory.model.MemorySourceType;
import uct8086.ai.memory.model.MemoryStatus;
import uct8086.ai.memory.support.MemoryLlmJson;
import uct8086.ai.memory.support.MemoryProfileRules;
import uct8086.ai.memory.support.MemorySanitizer;

/**
 * "Dreaming-lite" memory consolidation: periodically reads each user's new messages since
 * the last watermark, shows the chat model both the existing active memories and the new
 * transcript, and applies a bounded plan of {@code ADD/UPDATE/MERGE/SUPERSEDE/SKIP}
 * operations plus an optional aggregated {@code profileSummary}.
 *
 * <p>Key properties:
 * <ul>
 *   <li>Redis {@code SET NX EX} per-user lock; watermark Redis access is best-effort;</li>
 *   <li>existing-memory context is priority-ordered (profile summary first, then relevant,
 *       then verified/important/recent) and bounded by count/characters;</li>
 *   <li>operation targets must be ids from the existing-memory context (no cross-user or
 *       invented ids); invalid UPDATE/SUPERSEDE/MERGE targets degrade to ADD when content is
 *       non-empty so new information is never lost;</li>
 *   <li>LLM output may be the new strict JSON object or the legacy ADD array; invalid JSON
 *       degrades to an empty plan and never throws;</li>
 *   <li>each operation is isolated (one failure never aborts the batch); history/vector sync
 *       are kept through {@link MemoryService};</li>
 *   <li>profile facts are aggregated into a {@code category=profile, kind=summary} memory,
 *       with a synthesis fallback when the LLM omitted {@code profileSummary};</li>
 *   <li>watermark always advances on a completed run (even empty/invalid plans).</li>
 * </ul>
 */
@Service
public class MemoryConsolidationService {

    private static final Logger log = LoggerFactory.getLogger(MemoryConsolidationService.class);

    public static final String WATERMARK_PREFIX = "harness:memory:watermark:";
    public static final String LOCK_PREFIX = "harness:memory:consolidate:lock:";
    private static final String CONSOLIDATION_COST_SESSION = "memory-consolidation";
    private static final int MAX_REASON_CHARS = 200;
    private static final int MAX_PROFILE_SUMMARY_CHARS = 2000;
    static final int MAX_TOKENS = 2000;

    private final UserMapper userMapper;
    private final MessageMapper messageMapper;
    private final MemoryService memoryService;
    private final ChatModel chatModel;
    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final HarnessProperties properties;
    private final CostTracker costTracker;
    private final MemorySanitizer sanitizer;
    private final MemoryContextSelector contextSelector;
    private final MemoryProfileService profileService;
    private final Environment environment;

    public MemoryConsolidationService(UserMapper userMapper,
                                      MessageMapper messageMapper,
                                      MemoryService memoryService,
                                      @Qualifier("openAiChatModel") ChatModel chatModel,
                                      StringRedisTemplate redisTemplate,
                                      ObjectMapper objectMapper,
                                      HarnessProperties properties,
                                      CostTracker costTracker,
                                      MemorySanitizer sanitizer,
                                      MemoryContextSelector contextSelector,
                                      MemoryProfileService profileService,
                                      Environment environment) {
        this.userMapper = userMapper;
        this.messageMapper = messageMapper;
        this.memoryService = memoryService;
        this.chatModel = chatModel;
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
        this.properties = properties;
        this.costTracker = costTracker;
        this.sanitizer = sanitizer;
        this.contextSelector = contextSelector;
        this.profileService = profileService;
        this.environment = environment;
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
     *
     * @return affected count (added + updated + merged + superseded + profile-summary actions)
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

            MemoryContextSelector.Selection existing = selectExistingContext(userId, messages);
            log.info("[MEMORY-CONSOLIDATE] userId={} 开始总结，读取新消息 {} 条(水位线={})，纳入 {} 条 / {} chars，"
                            + "现有记忆 {} 条(profileSummary={})",
                    userId, messages.size(), watermark, transcript.includedCount(), transcript.text().length(),
                    existing.entries().size(), existing.profileSummaries());

            ConsolidationPlan plan = extractPlan(userId, transcript.text(), existing.json());
            String sourceRef = buildSourceRef(messages, transcript.includedCount(), nextWatermark);

            Counters counters = new Counters();
            Set<String> profileCategories = MemoryProfileRules.profileCategories(properties);
            Map<String, MemoryEntry> working = new LinkedHashMap<>(existing.byId());
            Set<String> allowedIds = new HashSet<>(working.keySet());
            Set<String> seenAddHashes = new HashSet<>();
            boolean profileOpHappened = false;

            for (ConsolidationPlan.MemoryOperation op : plan.operations()) {
                if (op == null || op.op() == null || op.op().isBlank()) {
                    continue;
                }
                String opName = op.op().trim().toUpperCase(Locale.ROOT);
                try {
                    switch (opName) {
                        case ConsolidationPlan.OP_ADD -> {
                            MemorySanitizer.SanitizeResult sanitized = sanitizeForOp(userId, opName, op.content());
                            if (!sanitized.accepted()) {
                                counters.skipped++;
                                break;
                            }
                            MemoryEntry saved = addFromSanitized(userId, op.category(), op.kind(),
                                    op.importance(), sanitized, sourceRef,
                                    "consolidation add" + reasonSuffix(op.reason()),
                                    seenAddHashes, counters);
                            if (saved != null && saved.id() != null && working.containsKey(saved.id())) {
                                working.put(saved.id(), saved);
                            }
                            if (saved != null && MemoryProfileRules.isProfileCategory(
                                    saved.category(), profileCategories)) {
                                profileOpHappened = true;
                            } else if (MemoryProfileRules.isProfileCategory(op.category(), profileCategories)) {
                                profileOpHappened = true;
                            }
                        }
                        case ConsolidationPlan.OP_UPDATE -> {
                            MemorySanitizer.SanitizeResult sanitized = sanitizeForOp(userId, opName, op.content());
                            if (!sanitized.accepted()) {
                                counters.skipped++;
                                break;
                            }
                            MemoryEntry target = resolveTarget(op.targetId(), allowedIds, working);
                            if (target == null) {
                                log.warn("[MEMORY-CONSOLIDATE] userId={} op=UPDATE invalid targetId={} -> fallback ADD",
                                        userId, op.targetId());
                                addFromSanitized(userId, op.category(), op.kind(), op.importance(),
                                        sanitized, sourceRef,
                                        "consolidation add (update fallback)" + reasonSuffix(op.reason()),
                                        seenAddHashes, counters);
                                break;
                            }
                            String category = op.category() != null && !op.category().isBlank()
                                    ? op.category().trim() : target.category();
                            String kind = op.kind() != null && !op.kind().isBlank()
                                    ? MemoryKind.normalize(op.kind(), MemoryKind.FACT) : target.kind();
                            int importance = op.importance() != null
                                    ? MemoryEntry.clampImportance(op.importance())
                                    : MemoryEntry.clampImportance(target.importance());
                            MemoryEntry updateInput = buildUpdatedEntry(target, sanitized.normalizedContent(),
                                    category, kind, importance, sourceRef, userId, Instant.now());
                            MemoryEntry updated = memoryService.update(userId, updateInput,
                                    MemoryService.ACTOR_CONSOLIDATOR, null,
                                    "consolidation update" + reasonSuffix(op.reason()));
                            MemoryEntry effective = updated != null ? updated : updateInput;
                            working.put(effective.id(), effective);
                            counters.updated++;
                            if (MemoryProfileRules.isProfileCategory(category, profileCategories)) {
                                profileOpHappened = true;
                            }
                            log.info("[MEMORY-CONSOLIDATE] op=UPDATE id={} target={} category={} kind={} importance={}",
                                    effective.id(), target.id(), category, kind, importance);
                        }
                        case ConsolidationPlan.OP_SUPERSEDE -> {
                            MemorySanitizer.SanitizeResult sanitized = sanitizeForOp(userId, opName, op.content());
                            if (!sanitized.accepted()) {
                                counters.skipped++;
                                break;
                            }
                            MemoryEntry target = resolveTarget(op.targetId(), allowedIds, working);
                            if (target == null) {
                                log.warn("[MEMORY-CONSOLIDATE] userId={} op=SUPERSEDE invalid targetId={} -> fallback ADD",
                                        userId, op.targetId());
                                addFromSanitized(userId, op.category(), op.kind(), op.importance(),
                                        sanitized, sourceRef,
                                        "consolidation add (supersede fallback)" + reasonSuffix(op.reason()),
                                        seenAddHashes, counters);
                                break;
                            }
                            String category = op.category() != null && !op.category().isBlank()
                                    ? op.category().trim() : target.category();
                            String kind = op.kind() != null && !op.kind().isBlank()
                                    ? MemoryKind.normalize(op.kind(), MemoryKind.FACT) : target.kind();
                            int importance = op.importance() != null
                                    ? MemoryEntry.clampImportance(op.importance())
                                    : MemoryEntry.clampImportance(target.importance());
                            Instant now = Instant.now();
                            MemoryEntry newEntry = buildSupersedeEntry(target, sanitized.normalizedContent(),
                                    category, kind, importance, sanitized.contentHash(), sourceRef, userId, now);
                            try {
                                MemoryEntry created = memoryService.supersede(userId, target.id(), newEntry,
                                        MemoryService.ACTOR_CONSOLIDATOR, null,
                                        "consolidation supersede" + reasonSuffix(op.reason()));
                                MemoryEntry effective = created != null ? created : newEntry;
                                working.remove(target.id());
                                working.put(effective.id(), effective);
                                counters.superseded++;
                                if (MemoryProfileRules.isProfileCategory(category, profileCategories)) {
                                    profileOpHappened = true;
                                }
                                log.info("[MEMORY-CONSOLIDATE] op=SUPERSEDE id={} target={} category={} kind={}",
                                        effective.id(), target.id(), category, kind);
                            } catch (Exception e) {
                                log.warn("[MEMORY-CONSOLIDATE] userId={} op=SUPERSEDE target={} failed, "
                                        + "fallback ADD: {}", userId, target.id(), e.getMessage());
                                addFromSanitized(userId, category, kind, importance, sanitized, sourceRef,
                                        "consolidation add (supersede fallback)" + reasonSuffix(op.reason()),
                                        seenAddHashes, counters);
                            }
                        }
                        case ConsolidationPlan.OP_MERGE -> {
                            MemorySanitizer.SanitizeResult sanitized = sanitizeForOp(userId, opName, op.content());
                            if (!sanitized.accepted()) {
                                counters.skipped++;
                                break;
                            }
                            LinkedHashSet<String> requestedIds = new LinkedHashSet<>(op.targetIds());
                            if (requestedIds.isEmpty() && op.targetId() != null && !op.targetId().isBlank()) {
                                requestedIds.add(op.targetId().trim());
                            }
                            List<MemoryEntry> targets = new ArrayList<>();
                            for (String targetId : requestedIds) {
                                MemoryEntry target = resolveTarget(targetId, allowedIds, working);
                                if (target != null) {
                                    targets.add(target);
                                } else {
                                    log.warn("[MEMORY-CONSOLIDATE] userId={} op=MERGE ignored invalid targetId={}",
                                            userId, targetId);
                                }
                            }
                            if (targets.isEmpty()) {
                                log.warn("[MEMORY-CONSOLIDATE] userId={} op=MERGE no valid targetIds={} -> fallback ADD",
                                        userId, requestedIds);
                                addFromSanitized(userId, op.category(), op.kind(), op.importance(),
                                        sanitized, sourceRef,
                                        "consolidation add (merge fallback)" + reasonSuffix(op.reason()),
                                        seenAddHashes, counters);
                                break;
                            }
                            MemoryEntry first = targets.get(0);
                            String category = op.category() != null && !op.category().isBlank()
                                    ? op.category().trim() : first.category();
                            String kind = op.kind() != null && !op.kind().isBlank()
                                    ? MemoryKind.normalize(op.kind(), MemoryKind.FACT) : first.kind();
                            int importance = op.importance() != null
                                    ? MemoryEntry.clampImportance(op.importance())
                                    : maxImportance(targets);
                            MemoryEntry mergeEntry = new MemoryEntry(
                                    category, sanitized.normalizedContent(), kind,
                                    MemorySourceType.CONSOLIDATOR.value(), importance, sourceRef, false);
                            MemoryEntry keeper = memoryService.save(userId, mergeEntry,
                                    MemoryService.ACTOR_CONSOLIDATOR, null,
                                    "consolidation merge" + reasonSuffix(op.reason()));
                            MemoryEntry effectiveKeeper = keeper != null ? keeper : mergeEntry;
                            boolean keeperWasExisting = effectiveKeeper.id() != null
                                    && allowedIds.contains(effectiveKeeper.id());
                            if (keeperWasExisting) {
                                working.put(effectiveKeeper.id(), effectiveKeeper);
                                counters.updated++;
                            } else {
                                counters.added++;
                            }
                            for (MemoryEntry target : targets) {
                                if (target.id().equals(effectiveKeeper.id())) {
                                    continue;
                                }
                                try {
                                    boolean ok = memoryService.mergeDuplicate(userId, effectiveKeeper.id(),
                                            target.id(), MemoryService.ACTOR_CONSOLIDATOR,
                                            "consolidation merge" + reasonSuffix(op.reason()));
                                    if (ok) {
                                        counters.merged++;
                                        working.remove(target.id());
                                        log.info("[MEMORY-CONSOLIDATE] op=MERGE keeper={} mergedDuplicate={}",
                                                effectiveKeeper.id(), target.id());
                                    }
                                } catch (Exception e) {
                                    log.warn("[MEMORY-CONSOLIDATE] userId={} op=MERGE failed merging {} into {}: {}",
                                            userId, target.id(), effectiveKeeper.id(), e.getMessage());
                                }
                            }
                            if (MemoryProfileRules.isProfileCategory(category, profileCategories)) {
                                profileOpHappened = true;
                            }
                            log.info("[MEMORY-CONSOLIDATE] op=MERGE id={} targets={} category={} kind={} importance={}",
                                    effectiveKeeper.id(), targets.size(), category, kind, importance);
                        }
                        case ConsolidationPlan.OP_SKIP -> {
                            counters.skipped++;
                            log.info("[MEMORY-CONSOLIDATE] op=SKIP target={} reason={}",
                                    op.targetId(), op.reason());
                        }
                        default -> {
                            log.warn("[MEMORY-CONSOLIDATE] userId={} ignored unknown op={}", userId, opName);
                            counters.skipped++;
                        }
                    }
                } catch (Exception e) {
                    log.warn("[MEMORY-CONSOLIDATE] userId={} op={} failed (isolated): {}",
                            userId, opName, e.getMessage());
                    counters.skipped++;
                }
            }

            applyProfileSummary(userId, plan, existing, sourceRef, profileCategories,
                    profileOpHappened, working, counters);

            // Advance watermark even when the LLM extracted nothing/invalid JSON, mirroring the
            // original incremental semantics (avoid repeatedly re-reading the same batch).
            saveWatermark(userId, nextWatermark);
            int affected = counters.affected();
            log.info("[MEMORY-CONSOLIDATE] userId={} 总结完成: operations={} added={} updated={} merged={} "
                            + "superseded={} skipped={} duplicates={} profileSummaryOps={} affected={} 水位线->{}",
                    userId, plan.operations().size(), counters.added, counters.updated, counters.merged,
                    counters.superseded, counters.skipped, counters.duplicates,
                    counters.profileSummaryOps, affected, nextWatermark);
            return affected;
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

    private MemoryContextSelector.Selection selectExistingContext(Long userId, List<MessageEntity> messages) {
        try {
            String latestUserText = null;
            if (messages != null) {
                for (int i = messages.size() - 1; i >= 0; i--) {
                    MessageEntity m = messages.get(i);
                    if (m != null && "user".equalsIgnoreCase(m.getRole())
                            && m.getContent() != null && !m.getContent().isBlank()) {
                        latestUserText = m.getContent();
                        break;
                    }
                }
            }
            return contextSelector.select(userId, latestUserText);
        } catch (Exception e) {
            log.warn("[MEMORY-CONSOLIDATE] userId={} existing context selection failed: {}",
                    userId, e.getMessage());
            return MemoryContextSelector.Selection.empty();
        }
    }

    private void applyProfileSummary(Long userId, ConsolidationPlan plan,
                                     MemoryContextSelector.Selection existing, String sourceRef,
                                     Set<String> profileCategories, boolean profileOpHappened,
                                     Map<String, MemoryEntry> working, Counters counters) {
        if (!properties.getMemory().isProfileSummaryEnabled()) {
            return;
        }
        boolean applied = false;
        ConsolidationPlan.ProfileSummary proposed = plan.profileSummary();
        if (proposed != null) {
            try {
                MemorySanitizer.SanitizeResult sanitized =
                        sanitizer.sanitizeOrReject(proposed.content());
                if (!sanitized.accepted()) {
                    log.warn("[MEMORY-CONSOLIDATE] userId={} profileSummary rejected: {}",
                            userId, sanitized.reason());
                } else {
                    Set<String> allowedProfileFactIds = new LinkedHashSet<>();
                    for (MemoryEntry entry : existing.entries()) {
                        if (MemoryProfileRules.isProfileFact(entry, profileCategories)) {
                            allowedProfileFactIds.add(entry.id());
                        }
                    }
                    MemoryProfileService.ProfileUpsertResult upsert = profileService.upsertProfileSummary(
                            userId, sanitized.normalizedContent(), proposed.importance(),
                            MemoryService.ACTOR_CONSOLIDATOR, sourceRef,
                            "consolidation profileSummary" + reasonSuffix(proposed.reason()));
                    if (upsert != null && upsert.summaryId() != null) {
                        int ops = ((upsert.created() || upsert.updated()) ? 1 : 0)
                                + upsert.extraSummariesMerged();
                        int factsMerged = profileService.mergeProfileFactsIntoSummary(
                                userId, upsert.summaryId(), proposed.sourceMemoryIds(),
                                allowedProfileFactIds, MemoryService.ACTOR_CONSOLIDATOR,
                                "merged into profile summary");
                        counters.profileSummaryOps += ops + Math.max(0, factsMerged);
                        for (String sourceId : proposed.sourceMemoryIds()) {
                            if (sourceId == null || sourceId.isBlank()) {
                                continue;
                            }
                            String id = sourceId.trim();
                            if (!id.equals(upsert.summaryId()) && allowedProfileFactIds.contains(id)) {
                                working.remove(id);
                            }
                        }
                        for (MemoryEntry entry : existing.entries()) {
                            if (MemoryProfileRules.isProfileSummary(entry, profileCategories)
                                    && entry.id() != null && !entry.id().equals(upsert.summaryId())) {
                                working.remove(entry.id());
                            }
                        }
                        applied = true;
                        log.info("[MEMORY-CONSOLIDATE] userId={} profileSummary applied id={} created={} "
                                        + "updated={} factsMerged={} extraSummariesMerged={}",
                                userId, upsert.summaryId(), upsert.created(), upsert.updated(),
                                factsMerged, upsert.extraSummariesMerged());
                    }
                }
            } catch (Exception e) {
                log.warn("[MEMORY-CONSOLIDATE] userId={} profileSummary apply failed: {}",
                        userId, e.getMessage());
            }
        }
        if (applied) {
            return;
        }
        boolean hasProfileFacts = existing.profileFactsAvailable() > 0 || profileOpHappened;
        if (!hasProfileFacts) {
            return;
        }
        try {
            Optional<MemoryEntry> summary = profileService.findActiveProfileSummary(userId);
            boolean missingSummary = summary == null || summary.isEmpty();
            if (missingSummary || profileOpHappened) {
                int changes = profileService.synthesizeProfileSummary(
                        userId, MemoryService.ACTOR_CONSOLIDATOR, sourceRef);
                counters.profileSummaryOps += Math.max(0, changes);
                log.info("[MEMORY-CONSOLIDATE] userId={} profileSummary fallback synthesis changes={}",
                        userId, changes);
            }
        } catch (Exception e) {
            log.warn("[MEMORY-CONSOLIDATE] userId={} profileSummary fallback synthesis failed: {}",
                    userId, e.getMessage());
        }
    }

    private MemoryEntry resolveTarget(String targetId, Set<String> allowedIds,
                                      Map<String, MemoryEntry> working) {
        if (targetId == null || targetId.isBlank()) {
            return null;
        }
        String id = targetId.trim();
        if (!allowedIds.contains(id)) {
            return null;
        }
        MemoryEntry entry = working.get(id);
        if (entry == null || !entry.isActive()) {
            return null;
        }
        return entry;
    }

    private MemorySanitizer.SanitizeResult sanitizeForOp(Long userId, String opName, String content) {
        MemorySanitizer.SanitizeResult sanitized = sanitizer.sanitizeOrReject(content);
        if (!sanitized.accepted()) {
            log.warn("[MEMORY-CONSOLIDATE] userId={} op={} content rejected: {}",
                    userId, opName, sanitized.reason());
        }
        return sanitized;
    }

    private MemoryEntry addFromSanitized(Long userId, String category, String kind, Integer importance,
                                         MemorySanitizer.SanitizeResult sanitized, String sourceRef,
                                         String reason, Set<String> seenAddHashes, Counters counters) {
        if (sanitized == null || !sanitized.accepted()) {
            counters.skipped++;
            return null;
        }
        if (!seenAddHashes.add(sanitized.contentHash())) {
            counters.duplicates++;
            return null;
        }
        String cat = category == null || category.isBlank() ? "general" : category.trim();
        String normalizedKind = MemoryKind.normalize(kind, MemoryKind.FACT);
        int imp = importance != null
                ? MemoryEntry.clampImportance(importance)
                : properties.getMemory().getDefaultImportance();
        MemoryEntry entry = new MemoryEntry(cat, sanitized.normalizedContent(),
                normalizedKind, MemorySourceType.CONSOLIDATOR.value(), imp, sourceRef, false);
        try {
            MemoryEntry saved = memoryService.save(userId, entry, MemoryService.ACTOR_CONSOLIDATOR,
                    null, reason);
            counters.added++;
            log.info("[MEMORY-CONSOLIDATE] op=ADD id={} category={} kind={} importance={}",
                    saved == null ? null : saved.id(), cat, normalizedKind, imp);
            return saved;
        } catch (Exception e) {
            log.warn("[MEMORY-CONSOLIDATE] userId={} ADD failed: {}", userId, e.getMessage());
            counters.skipped++;
            return null;
        }
    }

    private MemoryEntry buildUpdatedEntry(MemoryEntry target, String content, String category,
                                          String kind, int importance, String sourceRef,
                                          Long userId, Instant now) {
        return new MemoryEntry(
                target.id(), category, content, target.createdAt(), now,
                "user", String.valueOf(userId), MemoryKind.normalize(kind, MemoryKind.FACT),
                MemoryStatus.ACTIVE.value(),
                MemorySourceType.normalize(target.sourceType(), MemorySourceType.USER_STATED),
                target.sourceRef() != null && !target.sourceRef().isBlank()
                        ? target.sourceRef() : sourceRef,
                MemoryEntry.clampImportance(importance),
                Boolean.TRUE.equals(target.verified()),
                target.confidence(), target.supersedesId(), sanitizer.hash(content),
                target.accessCount(), target.lastAccessedAt(),
                target.validFrom() != null ? target.validFrom() : now, null, null);
    }

    private MemoryEntry buildSupersedeEntry(MemoryEntry target, String content, String category,
                                            String kind, int importance, String contentHash,
                                            String sourceRef, Long userId, Instant now) {
        return new MemoryEntry(
                UUID.randomUUID().toString(), category, content, now, now,
                "user", String.valueOf(userId), MemoryKind.normalize(kind, MemoryKind.FACT),
                MemoryStatus.ACTIVE.value(), MemorySourceType.CONSOLIDATOR.value(), sourceRef,
                MemoryEntry.clampImportance(importance), false, null, target.id(), contentHash,
                0, null, now, null, null);
    }

    private static int maxImportance(List<MemoryEntry> entries) {
        int max = MemoryEntry.DEFAULT_IMPORTANCE;
        for (MemoryEntry entry : entries) {
            if (entry != null && entry.importance() != null) {
                max = Math.max(max, entry.importance());
            }
        }
        return MemoryEntry.clampImportance(max);
    }

    private static String reasonSuffix(String reason) {
        if (reason == null || reason.isBlank()) {
            return "";
        }
        String trimmed = reason.trim();
        return ": " + (trimmed.length() <= MAX_REASON_CHARS ? trimmed : trimmed.substring(0, MAX_REASON_CHARS));
    }

    // ========== LLM extraction / plan parsing ==========

    /**
     * Ask the chat model for the consolidation plan. Any LLM/JSON failure degrades to an
     * empty plan (logged, never thrown).
     */
    protected ConsolidationPlan extractPlan(Long userId, String transcript, String existingMemoriesJson) {
        String prompt = buildConsolidationPrompt(transcript, existingMemoriesJson);
        String model = ModelOptionResolver.resolveModel(
                properties.getMemory().getConsolidationModel(), chatModel, environment,
                properties == null ? null : properties.getModel());
        if (model == null) {
            log.warn("[MEMORY-CONSOLIDATE] userId={} no model resolved (consolidation-model blank and "
                    + "main model unresolved), degrade to empty plan", userId);
            return ConsolidationPlan.empty();
        }
        OpenAiChatOptions options = OpenAiChatOptions.builder()
                .model(model)
                .temperature(0.0)
                .maxTokens(MAX_TOKENS)
                .build();
        try {
            ChatResponse chatResponse = chatModel.call(new Prompt(List.of(new UserMessage(prompt)), options));
            String response = extractText(chatResponse);
            recordUsage(userId, model, chatResponse);
            if (response == null || response.isBlank()) {
                return ConsolidationPlan.empty();
            }
            return parseConsolidationPlan(response);
        } catch (Exception e) {
            log.warn("[MEMORY-CONSOLIDATE] userId={} memory consolidation LLM failed model={}: {}",
                    userId, model, e.getMessage());
            return ConsolidationPlan.empty();
        }
    }

    String buildConsolidationPrompt(String transcript, String existingMemoriesJson) {
        String existing = existingMemoriesJson == null || existingMemoriesJson.isBlank()
                ? "[]" : existingMemoriesJson;
        return """
                你是一个长期记忆整理器。请阅读「现有记忆清单」与「新对话」，判断应如何更新用户的长期记忆。
                现有记忆清单是一个 JSON 数组（没有现有记忆时为 []），每项包含 id、category、kind、importance、content：
                %s

                请只输出严格 JSON 对象（不要 markdown 代码围栏），结构如下：
                {
                  "operations": [
                    {"op":"ADD","category":"fact","content":"...","kind":"fact","importance":3,"reason":"..."},
                    {"op":"UPDATE","targetId":"清单中的id","category":"...","content":"...","kind":"fact","importance":4,"reason":"..."},
                    {"op":"MERGE","targetIds":["清单中的id1","清单中的id2"],"content":"合并后的完整内容","category":"...","kind":"summary","importance":5,"reason":"..."},
                    {"op":"SUPERSEDE","targetId":"清单中的旧id","content":"新的完整内容","category":"...","kind":"fact","importance":4,"reason":"..."},
                    {"op":"SKIP","targetId":"清单中的id或null","content":"...","reason":"重复/无需更新"}
                  ],
                  "profileSummary": {
                    "content":"用户档案：姓名：...；生日：...；出生时间：...；性别：...；职业：...；所在地：...",
                    "importance":5,
                    "sourceMemoryIds":["被并入的档案事实id"],
                    "reason":"合并补充个人档案"
                  } | null
                }

                操作语义与要求：
                - ADD：仅当新信息与现有记忆没有重复/重叠时新增一条记忆；
                - UPDATE：用 targetId 指向清单中的现有记忆，在其基础上更新内容（保留 id）；targetId 必须来自清单；
                - MERGE：把 targetIds 中多条重复/碎片记忆合并为一条完整内容；targetIds 必须来自清单；
                - SUPERSEDE：新信息与现有记忆冲突或完全替代旧信息时，用 targetId 指向被取代的旧记忆；
                - SKIP：重复或无需更新时跳过；
                - 优先使用 UPDATE/MERGE/SUPERSEDE 合并到现有记忆，避免产生重复、分散或碎片化的记忆；不允许编造清单之外的 id；
                - 个人档案类事实（姓名、生日、出生时间、性别、职业、所在地、联系方式等）合并进 profileSummary 的完整可读文本（如「用户档案：姓名：X；生日：...；出生时间：...；性别：...」），不要额外 ADD 零散的 profile 事实；sourceMemoryIds 列出被并入的现有 profile 事实 id；
                - 新信息覆盖旧冲突时使用 SUPERSEDE/UPDATE；保留仍有历史价值的旧信息；
                - 不要提取对话过程、临时问题、一次性信息或任何密码/密钥/令牌等敏感信息；不要提取「不要提取」类无价值内容；
                - category 为简短分类（如 preference / profile / rule / project / fact），kind 为 fact | preference | rule | summary，importance 为 1-5 的整数。

                新对话如下：
                %s
                """.formatted(existing, transcript == null ? "" : transcript);
    }

    /**
     * Parse the LLM output into a {@link ConsolidationPlan}. Supports:
     * <ul>
     *   <li>new strict JSON object {@code {"operations":[...],"profileSummary":{...}|null}};</li>
     *   <li>legacy JSON array {@code [{category, content, kind, importance}]} → ADD operations;</li>
     *   <li>markdown code fences / surrounding text around the JSON root;</li>
     *   <li>invalid JSON / wrong shape → empty plan (never throws).</li>
     * </ul>
     * Operation fields are validated/trimmed: op uppercase whitelist, blank content ignored
     * (except SKIP), category defaults applied later, kind normalized, importance clamped
     * 1-5, reason truncated to 200, operations capped at {@code consolidation-max-operations},
     * profileSummary content capped at 2000 chars and sourceMemoryIds at
     * {@code profile-summary-max-facts}.
     */
    protected ConsolidationPlan parseConsolidationPlan(String json) {
        if (json == null || json.isBlank()) {
            return ConsolidationPlan.empty();
        }
        String stripped = MemoryLlmJson.stripWrapper(json);
        try {
            JsonNode root = objectMapper.readTree(stripped);
            if (root == null) {
                return ConsolidationPlan.empty();
            }
            if (root.isArray()) {
                return new ConsolidationPlan(parseLegacyArray(root), null);
            }
            if (!root.isObject()) {
                return ConsolidationPlan.empty();
            }
            List<ConsolidationPlan.MemoryOperation> operations = parseOperations(root.get("operations"));
            ConsolidationPlan.ProfileSummary profileSummary = parseProfileSummary(root.get("profileSummary"));
            return new ConsolidationPlan(operations, profileSummary);
        } catch (Exception e) {
            log.warn("[MEMORY-CONSOLIDATE] failed to parse consolidation plan JSON: {}", e.getMessage());
            return ConsolidationPlan.empty();
        }
    }

    private List<ConsolidationPlan.MemoryOperation> parseLegacyArray(JsonNode array) {
        int maxOps = Math.max(1, properties.getMemory().getConsolidationMaxOperations());
        List<ConsolidationPlan.MemoryOperation> result = new ArrayList<>();
        for (JsonNode node : array) {
            if (result.size() >= maxOps) {
                break;
            }
            if (node == null || !node.isObject()) {
                continue;
            }
            String content = trimToNull(text(node, "content"));
            if (content == null) {
                continue;
            }
            MemoryKind kind = MemoryKind.from(text(node, "kind"));
            result.add(new ConsolidationPlan.MemoryOperation(
                    ConsolidationPlan.OP_ADD,
                    null,
                    List.of(),
                    trimToNull(text(node, "category")),
                    content,
                    kind == null ? null : kind.value(),
                    parseImportance(node.get("importance")),
                    null));
        }
        return result;
    }

    private List<ConsolidationPlan.MemoryOperation> parseOperations(JsonNode operationsNode) {
        List<ConsolidationPlan.MemoryOperation> result = new ArrayList<>();
        if (operationsNode == null || !operationsNode.isArray()) {
            return result;
        }
        int maxOps = Math.max(1, properties.getMemory().getConsolidationMaxOperations());
        for (JsonNode node : operationsNode) {
            if (result.size() >= maxOps) {
                break;
            }
            if (node == null || !node.isObject()) {
                continue;
            }
            String op = trimToNull(text(node, "op"));
            if (op == null) {
                op = trimToNull(text(node, "action"));
            }
            if (op == null) {
                continue;
            }
            op = op.toUpperCase(Locale.ROOT);
            if (!Set.of(ConsolidationPlan.OP_ADD, ConsolidationPlan.OP_UPDATE,
                    ConsolidationPlan.OP_MERGE, ConsolidationPlan.OP_SUPERSEDE,
                    ConsolidationPlan.OP_SKIP).contains(op)) {
                log.warn("[MEMORY-CONSOLIDATE] ignored unknown operation op={}", op);
                continue;
            }
            String content = trimToNull(text(node, "content"));
            if (content == null && !ConsolidationPlan.OP_SKIP.equals(op)) {
                continue;
            }
            String targetId = trimToNull(text(node, "targetId"));
            if (targetId == null) {
                targetId = trimToNull(text(node, "target"));
            }
            LinkedHashSet<String> targetIds = new LinkedHashSet<>();
            JsonNode targetIdsNode = node.get("targetIds");
            if (targetIdsNode != null && targetIdsNode.isArray()) {
                for (JsonNode idNode : targetIdsNode) {
                    if (idNode == null || idNode.isNull()) {
                        continue;
                    }
                    String id = trimToNull(idNode.asText());
                    if (id != null) {
                        targetIds.add(id);
                    }
                }
            }
            String category = trimToNull(text(node, "category"));
            MemoryKind kind = MemoryKind.from(text(node, "kind"));
            Integer importance = parseImportance(node.get("importance"));
            String reason = text(node, "reason");
            if (reason != null) {
                reason = reason.trim();
                if (reason.length() > MAX_REASON_CHARS) {
                    reason = reason.substring(0, MAX_REASON_CHARS);
                }
                if (reason.isEmpty()) {
                    reason = null;
                }
            }
            result.add(new ConsolidationPlan.MemoryOperation(op, targetId,
                    new ArrayList<>(targetIds), category, content,
                    kind == null ? null : kind.value(), importance, reason));
        }
        return result;
    }

    private ConsolidationPlan.ProfileSummary parseProfileSummary(JsonNode node) {
        if (node == null || node.isNull() || !node.isObject()) {
            return null;
        }
        String content = trimToNull(text(node, "content"));
        if (content == null) {
            return null;
        }
        if (content.length() > MAX_PROFILE_SUMMARY_CHARS) {
            content = content.substring(0, MAX_PROFILE_SUMMARY_CHARS);
        }
        int maxFacts = Math.max(1, properties.getMemory().getProfileSummaryMaxFacts());
        LinkedHashSet<String> sourceIds = new LinkedHashSet<>();
        JsonNode idsNode = node.get("sourceMemoryIds");
        if (idsNode != null && idsNode.isArray()) {
            for (JsonNode idNode : idsNode) {
                if (idNode == null || idNode.isNull()) {
                    continue;
                }
                String id = trimToNull(idNode.asText());
                if (id != null) {
                    sourceIds.add(id);
                    if (sourceIds.size() >= maxFacts) {
                        break;
                    }
                }
            }
        }
        Integer importance = parseImportance(node.get("importance"));
        String reason = text(node, "reason");
        if (reason != null) {
            reason = reason.trim();
            if (reason.length() > MAX_REASON_CHARS) {
                reason = reason.substring(0, MAX_REASON_CHARS);
            }
            if (reason.isEmpty()) {
                reason = null;
            }
        }
        return new ConsolidationPlan.ProfileSummary(content, importance,
                new ArrayList<>(sourceIds), reason);
    }

    private static Integer parseImportance(JsonNode importanceNode) {
        if (importanceNode == null || importanceNode.isNull()) {
            return null;
        }
        if (importanceNode.isNumber()) {
            return MemoryEntry.clampImportance(importanceNode.asInt());
        }
        if (importanceNode.isTextual()) {
            try {
                return MemoryEntry.clampImportance(Integer.parseInt(importanceNode.asText().trim()));
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || value.isNull() ? null : value.asText();
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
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
    private void recordUsage(Long userId, String model, ChatResponse chatResponse) {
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
            log.info("[MEMORY-CONSOLIDATE] userId={} model={} LLM usage in={} out={} cost=¥{}",
                    userId, model, input, output, tokenUsage.cost());
            if (costTracker != null) {
                costTracker.record(userId, CONSOLIDATION_COST_SESSION, tokenUsage);
            }
        } catch (Exception e) {
            log.debug("[MEMORY-CONSOLIDATE] usage recording skipped: {}", e.getMessage());
        }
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

    private static final class Counters {
        int added;
        int updated;
        int merged;
        int superseded;
        int skipped;
        int duplicates;
        int profileSummaryOps;

        int affected() {
            return added + updated + merged + superseded + profileSummaryOps;
        }
    }

    /**
     * A single extracted memory (legacy prompt record, retained for compatibility).
     */
    public record ExtractedMemory(String category, String content, String kind, Integer importance) {
    }

    /**
     * Bounded transcript plus the last message id actually included.
     */
    public record Transcript(String text, Long lastIncludedMessageId, int includedCount) {
    }
}
