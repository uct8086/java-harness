package uct8086.ai.memory.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import uct8086.ai.auth.entity.UserEntity;
import uct8086.ai.auth.mapper.UserMapper;
import uct8086.ai.core.config.HarnessProperties;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import uct8086.ai.memory.merge.MemoryMergeAdvisor;
import uct8086.ai.memory.merge.MemoryTextMatcher;
import uct8086.ai.memory.merge.MergeDecision;
import uct8086.ai.memory.model.MemoryEntry;
import uct8086.ai.memory.model.MemoryKind;
import uct8086.ai.memory.model.MemorySourceType;
import uct8086.ai.memory.model.MemoryStatus;
import uct8086.ai.memory.persistence.MemoryEntity;
import uct8086.ai.memory.persistence.MemoryMapper;
import uct8086.ai.memory.support.MemorySanitizer;
import uct8086.ai.memory.merge.MemoryLexicalSimilarity;
import uct8086.ai.memory.support.MemoryProfileRules;

/**
 * Periodic/manual memory maintenance for a user:
 * <ol>
 *   <li><b>exact</b>: groups active memories by content hash and merges duplicates into the
 *       best keeper (verified &gt; importance &gt; earliest);</li>
 *   <li><b>semantic</b>: uses vector-similarity recall + deterministic containment and/or
 *       {@link MemoryMergeAdvisor} to merge similar active memories across <em>all</em>
 *       non-summary/non-profile categories (preference/rule/project/general/...); profile
 *       facts are intentionally left to profile aggregation. Bounded by
 *       {@code maintenance-semantic-max-memories} and the per-call merge limit
 *       ({@code maxMerges}, default {@code maintenance-semantic-max-merges}); when the limit
 *       is reached the result reports {@code hasMore}/{@code remainingMergeable};</li>
 *   <li><b>profile</b>: calls {@link MemoryProfileService} to synthesize/rebuild the
 *       aggregated profile summary and merge scattered profile facts into it.</li>
 * </ol>
 * Supports a non-mutating {@code dryRun} mode that runs exact/semantic candidate detection
 * (including LLM merge decisions) and a profile summary preview without writing MySQL,
 * history or vectors. Merge pairs ({@code keeperId/duplicateId/action/reason}) are reported
 * (bounded to {@value #MAX_REPORTED_MERGES} entries).
 */
@Service
public class MemoryMaintenanceService {

    private static final Logger log = LoggerFactory.getLogger(MemoryMaintenanceService.class);
    private static final int MAX_REPORTED_MERGES = 100;
    private static final int MAX_LEXICAL_SCAN_ENTRIES = 500;

    private final UserMapper userMapper;
    private final MemoryMapper memoryMapper;
    private final MemoryService memoryService;
    private final MemorySanitizer sanitizer;
    private final HarnessProperties properties;
    private final MemoryVectorService memoryVectorService;
    private final MemoryMergeAdvisor mergeAdvisor;
    private final MemoryProfileService profileService;

    public MemoryMaintenanceService(UserMapper userMapper,
                                    MemoryMapper memoryMapper,
                                    MemoryService memoryService,
                                    MemorySanitizer sanitizer,
                                    HarnessProperties properties,
                                    MemoryVectorService memoryVectorService,
                                    MemoryMergeAdvisor mergeAdvisor,
                                    MemoryProfileService profileService) {
        this.userMapper = userMapper;
        this.memoryMapper = memoryMapper;
        this.memoryService = memoryService;
        this.sanitizer = sanitizer;
        this.properties = properties;
        this.memoryVectorService = memoryVectorService;
        this.mergeAdvisor = mergeAdvisor;
        this.profileService = profileService;
    }

    @Scheduled(cron = "${uct8086.ai.memory.maintenance-cron:0 30 3 * * *}")
    public void maintainAllUsers() {
        if (!properties.getMemory().isEnabled() || !properties.getMemory().isMaintenanceEnabled()) {
            log.info("[MEMORY-MAINTENANCE] disabled, skip scheduled maintenance");
            return;
        }
        List<UserEntity> users;
        try {
            users = userMapper.selectList(null);
        } catch (Exception e) {
            log.warn("[MEMORY-MAINTENANCE] failed to list users, skip: {}", e.getMessage());
            return;
        }
        if (users == null || users.isEmpty()) {
            return;
        }
        int processed = 0;
        for (UserEntity user : users) {
            if (!user.isEnabled()) {
                continue;
            }
            try {
                maintainUser(user.getId());
                processed++;
            } catch (Exception e) {
                log.warn("[MEMORY-MAINTENANCE] failed for user {}: {}", user.getId(), e.getMessage());
            }
        }
        log.info("[MEMORY-MAINTENANCE] scheduled maintenance done: {} / {} users", processed, users.size());
    }

    /**
     * Maintain one user's active memories (exact hash + semantic merge + profile summary).
     *
     * @return total merged rows (exact + semantic + profile facts merged)
     */
    public int maintainUser(Long userId) {
        return maintainUserDetailed(userId).totalMerged();
    }

    /**
     * Detailed maintenance pass with default options (no dry-run, configured merge limit).
     */
    public MaintenanceStats maintainUserDetailed(Long userId) {
        return maintainUserDetailed(userId, false, null);
    }

    /**
     * Detailed maintenance pass used by the manual reorganize API and tests.
     *
     * @param dryRun            when true, detect exact/semantic candidates + profile preview
     *                          without writing anything
     * @param maxMergesOverride optional semantic merge limit override (must be positive when
     *                          provided); null uses {@code maintenance-semantic-max-merges}
     */
    public MaintenanceStats maintainUserDetailed(Long userId, boolean dryRun, Integer maxMergesOverride) {
        if (userId == null || !properties.getMemory().isEnabled()
                || !properties.getMemory().isMaintenanceEnabled()) {
            return MaintenanceStats.empty();
        }
        if (maxMergesOverride != null && maxMergesOverride <= 0) {
            throw new IllegalArgumentException("maxMerges 必须为正整数");
        }
        HarnessProperties.Memory cfg = properties.getMemory();
        int maxSemanticMerges = maxMergesOverride != null
                ? maxMergesOverride
                : Math.max(1, cfg.getMaintenanceSemanticMaxMerges());
        List<MemoryEntity> active = memoryMapper.findByUserIdOrderByCreatedAtAsc(userId);
        if (active == null || active.isEmpty()) {
            return new MaintenanceStats(0, 0, 0, 0, 0, 0, 0, dryRun, maxSemanticMerges,
                    0, false, 0, List.of(), null);
        }
        int activeBefore = active.size();
        MergePairCollector mergePairs = new MergePairCollector();
        Set<String> removedIds = new HashSet<>();

        // ===== 0) Reindex missing pgvector entries for active memories (write path only) =====
        int vectorsReindexed = 0;
        if (cfg.isMaintenanceReindexVectorsEnabled() && !dryRun) {
            try {
                vectorsReindexed = memoryVectorService.reindexMissingVectors(userId);
            } catch (Exception e) {
                log.warn("[MEMORY-MAINTENANCE] userId={} vector backfill failed: {}", userId, e.getMessage());
            }
        }

        // ===== 1) Exact content_hash dedupe (original behavior) =====
        Map<String, List<MemoryEntity>> byHash = new LinkedHashMap<>();
        for (MemoryEntity entity : active) {
            if (entity == null || entity.getId() == null) {
                continue;
            }
            if (isSummaryEntity(entity)) {
                // Profile summaries are managed by profile synthesis, never hash-merged.
                continue;
            }
            String hash = entity.getContentHash();
            if (hash == null || hash.isBlank()) {
                hash = sanitizer.hash(entity.getContent());
            }
            byHash.computeIfAbsent(hash, k -> new ArrayList<>()).add(entity);
        }
        int duplicateGroups = 0;
        int exactMerged = 0;
        for (List<MemoryEntity> group : byHash.values()) {
            if (group.size() < 2) {
                continue;
            }
            duplicateGroups++;
            group.sort(Comparator
                    .comparing((MemoryEntity e) -> Boolean.TRUE.equals(e.getVerified()), Comparator.reverseOrder())
                    .thenComparing(e -> e.getImportance() == null ? 0 : e.getImportance(), Comparator.reverseOrder())
                    .thenComparing(e -> e.getCreatedAt() == null ? LocalDateTime.MAX : e.getCreatedAt())
                    .thenComparing(e -> e.getId() == null ? "" : e.getId()));
            String keeperId = group.get(0).getId();
            for (int i = 1; i < group.size(); i++) {
                String duplicateId = group.get(i).getId();
                if (dryRun) {
                    exactMerged++;
                    removedIds.add(duplicateId);
                    mergePairs.add(keeperId, duplicateId, "exact",
                            "dry-run: duplicate content_hash");
                    continue;
                }
                try {
                    if (memoryService.mergeDuplicate(userId, keeperId, duplicateId,
                            MemoryService.ACTOR_MAINTENANCE, "duplicate content_hash")) {
                        exactMerged++;
                        removedIds.add(duplicateId);
                        mergePairs.add(keeperId, duplicateId, "exact", "duplicate content_hash");
                    }
                } catch (Exception e) {
                    log.warn("[MEMORY-MAINTENANCE] userId={} failed to merge {} into {}: {}",
                            userId, duplicateId, keeperId, e.getMessage());
                }
            }
        }

        // ===== 2) Semantic merge across all non-summary/non-profile categories =====
        SemanticOutcome semantic = SemanticOutcome.empty();
        if (cfg.isMaintenanceSemanticEnabled()) {
            semantic = semanticMaintenance(userId, dryRun, maxSemanticMerges, removedIds, mergePairs);
        }

        // ===== 3) Profile summary synthesis / merging =====
        int profileSummaryUpdated = 0;
        int profileFactsMerged = 0;
        MemoryProfileService.ProfileSynthesisPreview profilePreview = null;
        if (cfg.isProfileSummaryEnabled()) {
            try {
                if (dryRun) {
                    profilePreview = profileService.previewSynthesis(userId);
                    if (profilePreview != null) {
                        profileSummaryUpdated = 1;
                        profileFactsMerged = profilePreview.sourceMemoryIds().size();
                    }
                } else {
                    MemoryProfileService.ProfileSynthesisOutcome outcome =
                            profileService.synthesizeProfileSummaryOutcome(
                                    userId, MemoryService.ACTOR_MAINTENANCE, null);
                    if (outcome != null) {
                        MemoryProfileService.ProfileSynthesisResult result = outcome.result();
                        if (result != null) {
                            profileSummaryUpdated = result.summaryUpdated() ? 1 : 0;
                            profileFactsMerged = result.factsMerged();
                        }
                        if (outcome.summaryId() != null) {
                            for (String factId : outcome.mergedFactIds()) {
                                mergePairs.add(outcome.summaryId(), factId, "profile-merge",
                                        "merged into profile summary");
                            }
                        }
                    }
                }
            } catch (Exception e) {
                log.warn("[MEMORY-MAINTENANCE] userId={} profile summary synthesis failed: {}",
                        userId, e.getMessage());
            }
        }

        int activeAfter;
        if (dryRun) {
            activeAfter = activeBefore;
        } else {
            List<MemoryEntity> after = null;
            try {
                after = memoryMapper.findByUserIdOrderByCreatedAtAsc(userId);
            } catch (Exception e) {
                log.debug("[MEMORY-MAINTENANCE] userId={} activeAfter query failed: {}", userId, e.getMessage());
            }
            activeAfter = after != null
                    ? after.size()
                    : Math.max(0, activeBefore - exactMerged - semantic.merged() - profileFactsMerged);
        }
        int totalMerged = exactMerged + semantic.merged() + profileFactsMerged;
        log.info("[MEMORY-MAINTENANCE] userId={} active={} duplicateGroups={} exactMerged={} "
                        + "semanticMerged={} profileSummaryUpdated={} profileFactsMerged={} "
                        + "activeAfter={} vectorsReindexed={} dryRun={} maxMerges={} "
                        + "remainingMergeable={} hasMore={} mergedPairs={}",
                userId, activeBefore, duplicateGroups, exactMerged, semantic.merged(),
                profileSummaryUpdated, profileFactsMerged, activeAfter, vectorsReindexed,
                dryRun, maxSemanticMerges,
                semantic.remainingMergeable(), semantic.hasMore(), mergePairs.total());
        return new MaintenanceStats(exactMerged, semantic.merged(), profileSummaryUpdated,
                profileFactsMerged, activeBefore, activeAfter, vectorsReindexed, dryRun, maxSemanticMerges,
                semantic.remainingMergeable(), semantic.hasMore(),
                mergePairs.total(), mergePairs.snapshot(), profilePreview);
    }

    private SemanticOutcome semanticMaintenance(Long userId, boolean dryRun, int maxMerges,
                                                Set<String> removedIds,
                                                MergePairCollector mergePairs) {
        HarnessProperties.Memory cfg = properties.getMemory();
        List<MemoryEntry> active;
        try {
            active = memoryService.listActive(userId);
        } catch (Exception e) {
            log.warn("[MEMORY-MAINTENANCE] userId={} failed to load active memories for semantic merge: {}",
                    userId, e.getMessage());
            return SemanticOutcome.empty();
        }
        if (active == null || active.isEmpty()) {
            return SemanticOutcome.empty();
        }
        int maxMemories = Math.max(1, cfg.getMaintenanceSemanticMaxMemories());
        int topK = Math.max(1, cfg.getSemanticDedupeTopK());
        double threshold = cfg.getSemanticDedupeSimilarityThreshold();
        Set<String> profileCategories = MemoryProfileRules.profileCategories(properties);
        Set<String> processed = new HashSet<>();
        Set<String> simulatedRemoved = new HashSet<>(removedIds);
        double lexicalThreshold = resolveLexicalThreshold(cfg);
        int maxLexicalPairs = Math.max(1, cfg.getMaintenanceSemanticMaxCandidatePairs());
        List<MemoryEntry> eligibleActive = new ArrayList<>();
        Map<String, MemoryEntry> activeById = new HashMap<>();
        for (MemoryEntry entry : active) {
            if (isSemanticEligible(entry, profileCategories)
                    && !simulatedRemoved.contains(entry.id())
                    && activeById.putIfAbsent(entry.id(), entry) == null) {
                eligibleActive.add(entry);
            }
        }
        Map<String, List<LexicalCandidate>> lexicalByEntry =
                lexicalCandidatesByEntry(eligibleActive, lexicalThreshold, maxLexicalPairs);
        int merged = 0;
        int inspected = 0;
        for (MemoryEntry entry : active) {
            if (merged >= maxMerges || inspected >= maxMemories) {
                break;
            }
            if (!isSemanticEligible(entry, profileCategories)
                    || simulatedRemoved.contains(entry.id())
                    || !processed.add(entry.id())) {
                continue;
            }
            inspected++;
            List<MemoryEntry> similar = findSimilarSafe(userId, entry.content(), topK, threshold);
            List<MemoryEntry> candidatePool = new ArrayList<>(similar);
            Set<String> poolIds = new HashSet<>();
            for (MemoryEntry candidate : similar) {
                if (candidate != null && candidate.id() != null) {
                    poolIds.add(candidate.id());
                }
            }
            for (LexicalCandidate lexical : lexicalByEntry.getOrDefault(entry.id(), List.of())) {
                if (poolIds.contains(lexical.id())) {
                    continue;
                }
                MemoryEntry other = activeById.get(lexical.id());
                if (other != null) {
                    candidatePool.add(other);
                    poolIds.add(lexical.id());
                }
            }
            if (candidatePool.isEmpty()) {
                continue;
            }
            MemoryEntry current = entry;
            for (MemoryEntry candidate : candidatePool) {
                if (merged >= maxMerges) {
                    break;
                }
                if (!isSemanticEligible(candidate, profileCategories)
                        || candidate.id().equals(current.id())
                        || simulatedRemoved.contains(candidate.id())
                        || processed.contains(candidate.id())) {
                    continue;
                }
                MergePlan plan = decideSemanticMerge(current, candidate);
                if (plan == null) {
                    continue;
                }
                MemoryEntry keeper = plan.keeper();
                MemoryEntry duplicate = keeper.id().equals(current.id()) ? candidate : current;
                String finalContent = sanitizeOrKeep(plan.mergedContent(), keeper.content());
                int importance = Math.max(importanceOf(keeper), importanceOf(duplicate));
                if (plan.importance() != null) {
                    importance = MemoryEntry.clampImportance(plan.importance());
                }
                String category = plan.category() != null && !plan.category().isBlank()
                        ? plan.category().trim() : keeper.category();
                String kind = plan.kind() != null && !plan.kind().isBlank()
                        ? MemoryKind.normalize(plan.kind(), MemoryKind.FACT) : keeper.kind();
                MemoryEntry updatedKeeper = withMaintenanceUpdate(keeper, finalContent,
                        category, kind, importance, userId);
                if (dryRun) {
                    merged++;
                    simulatedRemoved.add(duplicate.id());
                    processed.add(keeper.id());
                    processed.add(duplicate.id());
                    mergePairs.add(keeper.id(), duplicate.id(), plan.action(),
                            "dry-run: " + plan.reason());
                    if (keeper.id().equals(current.id())) {
                        current = updatedKeeper;
                    } else {
                        break;
                    }
                    continue;
                }
                try {
                    if (!finalContent.equals(keeper.content()) || importance != importanceOf(keeper)
                            || !category.equals(keeper.category())
                            || !MemoryKind.normalize(kind, MemoryKind.FACT).equals(keeper.kind())) {
                        memoryService.update(userId, updatedKeeper, MemoryService.ACTOR_MAINTENANCE,
                                null, "semantic maintenance: " + plan.reason());
                    }
                    boolean ok = memoryService.mergeDuplicate(userId, keeper.id(), duplicate.id(),
                            MemoryService.ACTOR_MAINTENANCE, "semantic maintenance: " + plan.reason());
                    if (ok) {
                        merged++;
                        simulatedRemoved.add(duplicate.id());
                        processed.add(keeper.id());
                        processed.add(duplicate.id());
                        mergePairs.add(keeper.id(), duplicate.id(), plan.action(), plan.reason());
                        log.info("[MEMORY-MAINTENANCE] userId={} semantic merge keeper={} duplicate={} "
                                        + "action={} reason={}",
                                userId, keeper.id(), duplicate.id(), plan.action(), plan.reason());
                        if (keeper.id().equals(current.id())) {
                            current = updatedKeeper;
                        } else {
                            break;
                        }
                    }
                } catch (Exception e) {
                    log.warn("[MEMORY-MAINTENANCE] userId={} semantic merge failed for {} / {}: {}",
                            userId, keeper.id(), duplicate.id(), e.getMessage());
                }
            }
        }
        int remaining = 0;
        boolean hasMore = false;
        if (merged >= maxMerges || inspected >= maxMemories) {
            remaining = estimateRemainingCandidates(userId, dryRun, active, simulatedRemoved,
                    profileCategories, maxMemories);
            hasMore = remaining > 0;
        }
        log.info("[MEMORY-MAINTENANCE] userId={} semantic dryRun={} inspected={} merged={} "
                        + "maxMemories={} maxMerges={} lexicalThreshold={} lexicalPairs={} "
                        + "remainingMergeable={} hasMore={}",
                userId, dryRun, inspected, merged, maxMemories, maxMerges,
                lexicalThreshold, Math.min(maxLexicalPairs, lexicalByEntry.values().stream()
                        .mapToInt(List::size).sum() / 2), remaining, hasMore);
        return new SemanticOutcome(merged, remaining, hasMore, inspected);
    }

    /**
     * Estimate remaining similar candidate pairs after hitting the merge/memory limit.
     * Does not call the LLM; counts unique vector-similar and lexical candidate pairs among
     * still-active non-summary/non-profile entries (approximate upper bound for follow-up
     * runs).
     */
    private int estimateRemainingCandidates(Long userId, boolean dryRun,
                                            List<MemoryEntry> activeBefore,
                                            Set<String> simulatedRemoved,
                                            Set<String> profileCategories, int maxScan) {
        List<MemoryEntry> currentActive = activeBefore;
        if (!dryRun) {
            try {
                List<MemoryEntry> reloaded = memoryService.listActive(userId);
                if (reloaded != null) {
                    currentActive = reloaded;
                }
            } catch (Exception e) {
                log.debug("[MEMORY-MAINTENANCE] userId={} reload for remaining estimate failed: {}",
                        userId, e.getMessage());
            }
        }
        if (currentActive == null || currentActive.isEmpty()) {
            return 0;
        }
        Set<String> activeIds = new HashSet<>();
        for (MemoryEntry entry : currentActive) {
            if (isSemanticEligible(entry, profileCategories)
                    && !simulatedRemoved.contains(entry.id())) {
                activeIds.add(entry.id());
            }
        }
        if (activeIds.size() < 2) {
            return 0;
        }
        List<MemoryEntry> eligibleCurrent = new ArrayList<>();
        for (MemoryEntry entry : currentActive) {
            if (entry != null && activeIds.contains(entry.id())) {
                eligibleCurrent.add(entry);
            }
        }
        int topK = Math.max(1, properties.getMemory().getSemanticDedupeTopK());
        double threshold = properties.getMemory().getSemanticDedupeSimilarityThreshold();
        Set<String> seenPairs = new HashSet<>();
        double lexicalThreshold = resolveLexicalThreshold(properties.getMemory());
        int maxLexicalPairs = Math.max(1, properties.getMemory().getMaintenanceSemanticMaxCandidatePairs());
        for (LexicalPair pair : lexicalPairs(eligibleCurrent, lexicalThreshold, maxLexicalPairs)) {
            seenPairs.add(pairKey(pair.idA(), pair.idB()));
        }
        int scanned = 0;
        for (MemoryEntry entry : eligibleCurrent) {
            if (scanned >= Math.max(1, maxScan)) {
                break;
            }
            scanned++;
            List<MemoryEntry> similar = findSimilarSafe(userId, entry.content(), topK, threshold);
            for (MemoryEntry candidate : similar) {
                if (candidate == null || candidate.id() == null
                        || candidate.id().equals(entry.id())
                        || !activeIds.contains(candidate.id())) {
                    continue;
                }
                seenPairs.add(pairKey(entry.id(), candidate.id()));
            }
        }
        return seenPairs.size();
    }

    private Map<String, List<LexicalCandidate>> lexicalCandidatesByEntry(
            List<MemoryEntry> eligible, double threshold, int maxPairs) {
        Map<String, List<LexicalCandidate>> result = new LinkedHashMap<>();
        for (LexicalPair pair : lexicalPairs(eligible, threshold, maxPairs)) {
            result.computeIfAbsent(pair.idA(), k -> new ArrayList<>())
                    .add(new LexicalCandidate(pair.idB(), pair.score()));
            result.computeIfAbsent(pair.idB(), k -> new ArrayList<>())
                    .add(new LexicalCandidate(pair.idA(), pair.score()));
        }
        return result;
    }

    /**
     * Compute lexical candidate pairs above threshold, sorted by Dice score descending and
     * limited to {@code maxPairs}. Scanned entries are bounded to {@value #MAX_LEXICAL_SCAN_ENTRIES}.
     */
    private List<LexicalPair> lexicalPairs(List<MemoryEntry> eligible, double threshold, int maxPairs) {
        if (eligible == null || eligible.size() < 2) {
            return List.of();
        }
        int limit = Math.min(eligible.size(), MAX_LEXICAL_SCAN_ENTRIES);
        Map<String, Set<String>> featureCache = new HashMap<>();
        List<MemoryEntry> scannedEntries = new ArrayList<>();
        for (int i = 0; i < limit; i++) {
            MemoryEntry entry = eligible.get(i);
            if (entry == null || entry.id() == null || entry.id().isBlank()
                    || featureCache.containsKey(entry.id())) {
                continue;
            }
            featureCache.put(entry.id(), MemoryLexicalSimilarity.features(entry.content()));
            scannedEntries.add(entry);
        }
        List<LexicalPair> pairs = new ArrayList<>();
        for (int i = 0; i < scannedEntries.size(); i++) {
            MemoryEntry a = scannedEntries.get(i);
            for (int j = i + 1; j < scannedEntries.size(); j++) {
                MemoryEntry b = scannedEntries.get(j);
                double score = MemoryLexicalSimilarity.dice(featureCache.get(a.id()), featureCache.get(b.id()));
                if (score >= threshold) {
                    pairs.add(new LexicalPair(a.id(), b.id(), score));
                }
            }
        }
        pairs.sort(Comparator
                .comparingDouble(LexicalPair::score).reversed()
                .thenComparing(LexicalPair::idA)
                .thenComparing(LexicalPair::idB));
        if (pairs.size() > maxPairs) {
            return new ArrayList<>(pairs.subList(0, maxPairs));
        }
        return pairs;
    }

    private static double resolveLexicalThreshold(HarnessProperties.Memory cfg) {
        double threshold = cfg.getMaintenanceSemanticLexicalThreshold();
        return threshold > 0.0 && threshold <= 1.0 ? threshold : 0.25;
    }

    private static String pairKey(String a, String b) {
        return a.compareTo(b) < 0 ? a + "|" + b : b + "|" + a;
    }

    private List<MemoryEntry> findSimilarSafe(Long userId, String content, int topK, double threshold) {
        try {
            List<MemoryEntry> similar = memoryVectorService.findSimilar(userId, content, topK, threshold);
            return similar == null ? List.of() : similar;
        } catch (Exception e) {
            log.warn("[MEMORY-MAINTENANCE] userId={} similarity recall failed: {}", userId, e.getMessage());
            return List.of();
        }
    }

    private boolean isSemanticEligible(MemoryEntry entry, Set<String> profileCategories) {
        if (entry == null || entry.id() == null || entry.id().isBlank()
                || !entry.isActive() || entry.content() == null || entry.content().isBlank()) {
            return false;
        }
        if (MemoryKind.SUMMARY.value().equalsIgnoreCase(
                MemoryKind.normalize(entry.kind(), MemoryKind.FACT))) {
            return false;
        }
        if (sanitizer.containsSecret(entry.content())) {
            return false;
        }
        // profile facts are aggregated into the profile summary by the profile phase.
        return !MemoryProfileRules.isProfileCategory(entry.category(), profileCategories);
    }

    /**
     * Decide whether two similar memories should be merged. Deterministic containment is
     * checked first; otherwise the shared LLM advisor may decide SKIP/UPDATE/MERGE. Category
     * is intentionally not required to match (cross-category similar duplicates are merged;
     * the keeper's non-general category is preserved/upgraded). Returns null when no merge
     * should happen.
     */
    private MergePlan decideSemanticMerge(MemoryEntry a, MemoryEntry b) {
        HarnessProperties.Memory cfg = properties.getMemory();
        if (MemoryTextMatcher.containsEither(a.content(), b.content())) {
            MemoryEntry keeper = chooseKeeper(a, b);
            MemoryEntry duplicate = keeper.id().equals(a.id()) ? b : a;
            String merged = MemoryTextMatcher.richerContent(a.content(), b.content());
            return new MergePlan(keeper, duplicate, merged,
                    mergeCategory(keeper.category(), duplicate.category()),
                    mergeKind(keeper.kind(), duplicate.kind()),
                    Math.max(importanceOf(keeper), importanceOf(duplicate)),
                    "containment", "CONTAINMENT");
        }
        if (!cfg.isSemanticDedupeLlmEnabled() || mergeAdvisor == null) {
            return null;
        }
        Optional<MergeDecision> decisionOpt;
        try {
            decisionOpt = mergeAdvisor.decide(List.of(b), a);
        } catch (Exception e) {
            log.warn("[MEMORY-MAINTENANCE] semantic merge advisor failed: {}", e.getMessage());
            return null;
        }
        if (decisionOpt == null || decisionOpt.isEmpty()) {
            return null;
        }
        MergeDecision decision = decisionOpt.get();
        if (decision.action() == null || MergeDecision.ACTION_ADD.equalsIgnoreCase(decision.action())) {
            return null;
        }
        String targetId = decision.targetId();
        if (targetId == null || !targetId.equals(b.id())) {
            return null;
        }
        MemoryEntry keeper = chooseKeeper(a, b);
        MemoryEntry duplicate = keeper.id().equals(b.id()) ? a : b;
        boolean skip = decision.action().equalsIgnoreCase(MergeDecision.ACTION_SKIP);
        String merged;
        if (skip) {
            merged = keeper.content();
        } else if (decision.mergedContent() != null && !decision.mergedContent().isBlank()) {
            merged = decision.mergedContent();
        } else {
            merged = MemoryTextMatcher.richerContent(a.content(), b.content());
        }
        String reason = decision.reason() == null || decision.reason().isBlank()
                ? decision.action().toLowerCase(Locale.ROOT) : decision.reason();
        String action = decision.action().trim().toUpperCase(Locale.ROOT);
        return new MergePlan(keeper, duplicate, merged,
                decision.category(), decision.kind(), decision.importance(), reason, action);
    }

    private String sanitizeOrKeep(String candidate, String keeperContent) {
        if (candidate == null || candidate.isBlank()) {
            return keeperContent;
        }
        MemorySanitizer.SanitizeResult sanitized = sanitizer.sanitizeOrReject(candidate);
        return sanitized.accepted() ? sanitized.normalizedContent() : keeperContent;
    }

    private MemoryEntry withMaintenanceUpdate(MemoryEntry keeper, String content, String category,
                                              String kind, int importance, Long userId) {
        Instant now = Instant.now();
        return new MemoryEntry(
                keeper.id(), category, content, keeper.createdAt(), now,
                "user", String.valueOf(userId), MemoryKind.normalize(kind, MemoryKind.FACT),
                MemoryStatus.ACTIVE.value(),
                MemorySourceType.normalize(keeper.sourceType(), MemorySourceType.USER_STATED),
                keeper.sourceRef(), MemoryEntry.clampImportance(importance),
                Boolean.TRUE.equals(keeper.verified()), keeper.confidence(),
                keeper.supersedesId(), sanitizer.hash(content), keeper.accessCount(),
                keeper.lastAccessedAt(), keeper.validFrom() != null ? keeper.validFrom() : now,
                null, null);
    }

    private static MemoryEntry chooseKeeper(MemoryEntry a, MemoryEntry b) {
        return Comparator
                .comparing((MemoryEntry e) -> Boolean.TRUE.equals(e.verified()), Comparator.reverseOrder())
                .thenComparing(e -> e.importance() == null ? 0 : e.importance(), Comparator.reverseOrder())
                .thenComparing(e -> sourceRank(e.sourceType()), Comparator.reverseOrder())
                .thenComparing(e -> e.updatedAt() == null ? Instant.EPOCH : e.updatedAt(),
                        Comparator.reverseOrder())
                .thenComparing(e -> e.content() == null ? 0 : e.content().length(), Comparator.reverseOrder())
                .thenComparing(e -> "general".equalsIgnoreCase(e.category() == null ? "" : e.category())
                        ? 1 : 0)
                .thenComparing(e -> e.id() == null ? "" : e.id())
                .compare(a, b) <= 0 ? a : b;
    }

    private static int sourceRank(String sourceType) {
        MemorySourceType type = MemorySourceType.from(sourceType);
        if (type == null) {
            return 0;
        }
        return switch (type) {
            case TOOL_VERIFIED -> 5;
            case USER_STATED -> 4;
            case CONSOLIDATOR -> 3;
            case IMPORTED -> 2;
            case AGENT_INFERRED -> 1;
        };
    }

    private static int importanceOf(MemoryEntry entry) {
        return entry == null || entry.importance() == null ? 0 : entry.importance();
    }

    private static String mergeCategory(String base, String incoming) {
        String category = base;
        if ((category == null || category.isBlank() || "general".equalsIgnoreCase(category))
                && incoming != null && !incoming.isBlank() && !"general".equalsIgnoreCase(incoming)) {
            category = incoming;
        }
        return category;
    }

    private static String mergeKind(String base, String incoming) {
        String kind = MemoryKind.normalize(base, MemoryKind.FACT);
        if (MemoryKind.FACT.value().equalsIgnoreCase(kind) && incoming != null && !incoming.isBlank()) {
            String normalizedIncoming = MemoryKind.normalize(incoming, MemoryKind.FACT);
            if (!MemoryKind.FACT.value().equalsIgnoreCase(normalizedIncoming)) {
                kind = normalizedIncoming;
            }
        }
        return kind;
    }

    private boolean isSummaryEntity(MemoryEntity entity) {
        return entity != null
                && MemoryKind.SUMMARY.value().equalsIgnoreCase(
                        MemoryKind.normalize(entity.getKind(), MemoryKind.FACT));
    }

    private record MergePlan(MemoryEntry keeper, MemoryEntry duplicate, String mergedContent,
                             String category, String kind, Integer importance, String reason,
                             String action) {
    }

    private record SemanticOutcome(int merged, int remainingMergeable, boolean hasMore, int inspected) {
        static SemanticOutcome empty() {
            return new SemanticOutcome(0, 0, false, 0);
        }
    }

    private record LexicalCandidate(String id, double score) {
    }

    private record LexicalPair(String idA, String idB, double score) {
    }

    private static final class MergePairCollector {
        int total;
        final List<MergePair> pairs = new ArrayList<>();

        void add(String keeperId, String duplicateId, String action, String reason) {
            total++;
            if (pairs.size() < MAX_REPORTED_MERGES) {
                String boundedReason = reason == null ? null
                        : (reason.length() <= 200 ? reason : reason.substring(0, 200));
                pairs.add(new MergePair(keeperId, duplicateId, action, boundedReason));
            }
        }

        int total() {
            return total;
        }

        List<MergePair> snapshot() {
            return List.copyOf(pairs);
        }
    }

    /**
     * One reported merge/decision pair (for API/dry-run audit).
     */
    public record MergePair(String keeperId, String duplicateId, String action, String reason) {
    }

    /**
     * Maintenance counts for API/log output. In dry-run mode the counts are would-apply
     * counts and {@code merges} lists candidate decisions; when {@code maxMerges} is reached
     * {@code hasMore}/{@code remainingMergeable} estimate remaining similar candidate pairs.
     */
    public record MaintenanceStats(int exactMerged, int semanticMerged, int profileSummaryUpdated,
                                   int profileFactsMerged, int activeBefore, int activeAfter,
                                   int vectorsReindexed,
                                   boolean dryRun, int maxMerges, int remainingMergeable,
                                   boolean hasMore, int mergesTotal, List<MergePair> merges,
                                   MemoryProfileService.ProfileSynthesisPreview profilePreview) {
        public MaintenanceStats {
            merges = merges == null ? List.of() : List.copyOf(merges);
        }

        /** Backwards-compatible 6-arg constructor (non-dry-run, no extra reporting). */
        public MaintenanceStats(int exactMerged, int semanticMerged, int profileSummaryUpdated,
                                int profileFactsMerged, int activeBefore, int activeAfter) {
            this(exactMerged, semanticMerged, profileSummaryUpdated, profileFactsMerged,
                    activeBefore, activeAfter, 0, false, 0, 0, false,
                    exactMerged + semanticMerged + profileFactsMerged, List.of(), null);
        }

        public static MaintenanceStats empty() {
            return new MaintenanceStats(0, 0, 0, 0, 0, 0);
        }

        public int totalMerged() {
            return exactMerged + semanticMerged + profileFactsMerged;
        }

        public Map<String, Object> toMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("exactMerged", exactMerged);
            map.put("semanticMerged", semanticMerged);
            map.put("profileSummaryUpdated", profileSummaryUpdated);
            map.put("profileFactsMerged", profileFactsMerged);
            map.put("activeBefore", activeBefore);
            map.put("activeAfter", activeAfter);
            map.put("vectorsReindexed", vectorsReindexed);
            map.put("mergedTotal", totalMerged());
            map.put("dryRun", dryRun);
            map.put("maxMerges", maxMerges);
            map.put("remainingMergeable", remainingMergeable);
            map.put("hasMore", hasMore);
            map.put("mergesTotal", mergesTotal);
            map.put("merges", merges);
            if (profilePreview != null) {
                map.put("profilePreview", profilePreview);
            }
            return map;
        }
    }
}
