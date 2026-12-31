package uct8086.ai.memory.context;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import uct8086.ai.core.config.HarnessProperties;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import uct8086.ai.memory.merge.MemoryTextMatcher;
import uct8086.ai.memory.model.MemoryEntry;
import uct8086.ai.memory.model.MemoryKind;
import uct8086.ai.memory.model.MemorySearchOptions;
import uct8086.ai.memory.model.MemorySearchResult;
import uct8086.ai.memory.service.MemoryService;
import uct8086.ai.memory.support.MemoryProfileRules;
import uct8086.ai.memory.support.MemorySanitizer;

/**
 * Selects the bounded "existing active memories" context handed to the consolidation LLM.
 *
 * <p>Priority order:
 * <ol>
 *   <li>active profile summaries ({@code category in profile-categories && kind=summary})
 *       always first;</li>
 *   <li>memories relevant to the latest user message of the batch via
 *       {@link MemoryService#search} (up to 8);</li>
 *   <li>remaining active memories ordered by verified, importance, updatedAt/createdAt.</li>
 * </ol>
 * Deduplicated by id, bounded by {@code consolidation-existing-max} entries and
 * {@code consolidation-existing-chars} characters; each content is truncated to 240 chars
 * with an ellipsis. Secrets (legacy rows) are never injected. The rendered JSON exposes
 * {@code id/category/kind/importance/content} so the LLM can reference {@code targetId}.
 */
@Component
public class MemoryContextSelector {

    private static final Logger log = LoggerFactory.getLogger(MemoryContextSelector.class);

    static final int MAX_CONTENT_CHARS = 240;
    static final int MIN_SHRUNK_CONTENT_CHARS = 12;
    private static final int RELEVANT_TOP_K = 8;
    private static final int MAX_QUERY_CHARS = 300;

    private final MemoryService memoryService;
    private final MemorySanitizer sanitizer;
    private final ObjectMapper objectMapper;
    private final HarnessProperties properties;

    public MemoryContextSelector(MemoryService memoryService,
                                 MemorySanitizer sanitizer,
                                 ObjectMapper objectMapper,
                                 HarnessProperties properties) {
        this.memoryService = memoryService;
        this.sanitizer = sanitizer;
        this.objectMapper = objectMapper;
        this.properties = properties;
    }

    public Selection select(Long userId, String queryText) {
        HarnessProperties.Memory cfg = properties.getMemory();
        int maxEntries = cfg.getConsolidationExistingMax();
        int charBudget = cfg.getConsolidationExistingChars();
        if (userId == null || maxEntries <= 0 || charBudget <= 0) {
            return Selection.empty();
        }
        Set<String> profileCategories = MemoryProfileRules.profileCategories(properties);

        List<MemoryEntry> active;
        try {
            active = memoryService.listActive(userId);
        } catch (Exception e) {
            log.warn("[MEMORY-CONSOLIDATE] userId={} failed to load active memories for context: {}",
                    userId, e.getMessage());
            active = List.of();
        }
        if (active == null) {
            active = List.of();
        }

        int skippedSecrets = 0;
        Map<String, MemoryEntry> candidates = new LinkedHashMap<>();
        int profileSummaryCount = 0;
        int profileFactsAvailable = 0;
        for (MemoryEntry entry : active) {
            if (!isUsable(entry)) {
                if (entry != null && entry.content() != null && sanitizer.containsSecret(entry.content())) {
                    skippedSecrets++;
                }
                continue;
            }
            if (MemoryProfileRules.isProfileSummary(entry, profileCategories)) {
                profileSummaryCount++;
            } else if (MemoryProfileRules.isProfileFact(entry, profileCategories)) {
                profileFactsAvailable++;
            }
        }
        active.stream()
                .filter(entry -> isUsable(entry) && MemoryProfileRules.isProfileSummary(entry, profileCategories))
                .sorted(contextPriority())
                .forEach(entry -> candidates.putIfAbsent(entry.id(), entry));

        int relevantUsed = 0;
        String query = queryText == null ? null
                : MemoryTextMatcher.truncate(queryText, MAX_QUERY_CHARS);
        if (query != null && !query.isBlank()) {
            try {
                MemorySearchResult result = memoryService.search(userId, query,
                        MemorySearchOptions.of(RELEVANT_TOP_K));
                if (result != null && result.entries() != null) {
                    for (MemoryEntry entry : result.entries()) {
                        if (!isUsable(entry) || !isActiveOwned(entry, userId)) {
                            continue;
                        }
                        if (candidates.putIfAbsent(entry.id(), entry) == null) {
                            relevantUsed++;
                        }
                    }
                }
            } catch (Exception e) {
                log.warn("[MEMORY-CONSOLIDATE] userId={} relevant memory lookup failed: {}",
                        userId, e.getMessage());
            }
        }

        active.stream()
                .filter(this::isUsable)
                .sorted(contextPriority())
                .forEach(entry -> candidates.putIfAbsent(entry.id(), entry));

        List<MemoryEntry> selected = new ArrayList<>();
        List<Map<String, Object>> nodes = new ArrayList<>();
        int totalChars = 2; // "[]"
        for (MemoryEntry entry : candidates.values()) {
            if (selected.size() >= maxEntries) {
                break;
            }
            Map<String, Object> node = toNode(entry, truncate(entry.content(), MAX_CONTENT_CHARS));
            String rendered = render(node);
            int extra = rendered == null ? 0 : rendered.length() + (selected.isEmpty() ? 0 : 1);
            if (rendered == null || totalChars + extra > charBudget) {
                boolean fitted = false;
                int limit = Math.min(entry.content().length(), MAX_CONTENT_CHARS) - 1;
                while (rendered != null && limit >= MIN_SHRUNK_CONTENT_CHARS) {
                    String shrunk = entry.content().substring(0, Math.min(entry.content().length(), limit)) + "…";
                    Map<String, Object> smaller = toNode(entry, shrunk);
                    String smallerRendered = render(smaller);
                    if (smallerRendered == null) {
                        break;
                    }
                    int smallerExtra = smallerRendered.length() + (selected.isEmpty() ? 0 : 1);
                    if (totalChars + smallerExtra <= charBudget) {
                        node = smaller;
                        rendered = smallerRendered;
                        extra = smallerExtra;
                        fitted = true;
                        break;
                    }
                    limit -= Math.max(1, totalChars + smallerExtra - charBudget);
                }
                if (!fitted) {
                    break;
                }
            }
            nodes.add(node);
            // Recompute exact length from the serialized list to avoid drift.
            String jsonNow = render(nodes);
            totalChars = jsonNow == null ? totalChars : jsonNow.length();
            selected.add(entry);
        }

        String json = render(nodes);
        if (json == null) {
            json = "[]";
        }
        log.info("[MEMORY-CONSOLIDATE] existingContext userId={} selected={} chars={} "
                        + "profileSummaries={} relevantAdded={} skippedSecrets={} budget(max={},chars={})",
                userId, selected.size(), json.length(), Math.min(profileSummaryCount, selected.size()),
                relevantUsed, skippedSecrets, maxEntries, charBudget);
        return new Selection(selected, json, json.length(), Math.min(profileSummaryCount, selected.size()),
                relevantUsed, skippedSecrets, profileFactsAvailable);
    }

    private boolean isActiveOwned(MemoryEntry entry, Long userId) {
        if (entry == null || !entry.isActive()) {
            return false;
        }
        return entry.scopeId() == null || entry.scopeId().isBlank()
                || String.valueOf(userId).equals(entry.scopeId());
    }

    private boolean isUsable(MemoryEntry entry) {
        if (entry == null || entry.id() == null || entry.id().isBlank()
                || entry.content() == null || entry.content().isBlank() || !entry.isActive()) {
            return false;
        }
        return !sanitizer.containsSecret(entry.content());
    }

    private Map<String, Object> toNode(MemoryEntry entry, String content) {
        Map<String, Object> node = new LinkedHashMap<>();
        node.put("id", entry.id());
        node.put("category", entry.category() == null ? "general" : entry.category());
        node.put("kind", MemoryKind.normalize(entry.kind(), MemoryKind.FACT));
        node.put("importance", MemoryEntry.clampImportance(entry.importance()));
        node.put("content", content);
        return node;
    }

    private String render(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception e) {
            log.warn("[MEMORY-CONSOLIDATE] failed to serialize existing-memory context: {}", e.getMessage());
            return null;
        }
    }

    private static Comparator<MemoryEntry> contextPriority() {
        return Comparator
                .comparing((MemoryEntry e) -> Boolean.TRUE.equals(e.verified()), Comparator.reverseOrder())
                .thenComparing(e -> e.importance() == null ? 0 : e.importance(), Comparator.reverseOrder())
                .thenComparing(e -> e.updatedAt() == null ? Instant.EPOCH : e.updatedAt(),
                        Comparator.reverseOrder())
                .thenComparing(e -> e.createdAt() == null ? Instant.EPOCH : e.createdAt(),
                        Comparator.reverseOrder())
                .thenComparing(e -> e.id() == null ? "" : e.id());
    }

    private static String truncate(String content, int max) {
        String trimmed = content == null ? "" : content.trim();
        return trimmed.length() <= max ? trimmed : trimmed.substring(0, max) + "…";
    }

    /**
     * Result of existing-memory selection.
     */
    public record Selection(List<MemoryEntry> entries, String json, int chars,
                            int profileSummaries, int relevantAdded, int skippedSecrets,
                            int profileFactsAvailable) {
        public Selection {
            entries = entries == null ? List.of() : List.copyOf(entries);
        }

        public static Selection empty() {
            return new Selection(List.of(), "[]", 2, 0, 0, 0, 0);
        }

        public Map<String, MemoryEntry> byId() {
            Map<String, MemoryEntry> map = new LinkedHashMap<>();
            for (MemoryEntry entry : entries) {
                if (entry != null && entry.id() != null) {
                    map.put(entry.id(), entry);
                }
            }
            return map;
        }
    }
}
