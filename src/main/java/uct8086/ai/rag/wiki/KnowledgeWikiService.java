package uct8086.ai.rag.wiki;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.observability.TraceRecorder;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import uct8086.ai.rag.knowledge.KnowledgeIngestService;
import uct8086.ai.rag.knowledge.KnowledgeService;
import uct8086.ai.rag.knowledge.KnowledgeStaleHook;
import uct8086.ai.rag.model.KnowledgeNotFoundException;
import uct8086.ai.rag.model.KnowledgeValidationException;
import uct8086.ai.rag.model.KnowledgeWikiDetail;
import uct8086.ai.rag.model.WikiSearchHit;
import uct8086.ai.rag.model.WikiSourceRef;
import uct8086.ai.rag.persistence.KnowledgeWikiEntity;
import uct8086.ai.rag.persistence.KnowledgeWikiMapper;

/**
 * LLM Wiki persistence, visibility-aware reads/searches, build persistence and
 * stale-marking (phase B).
 *
 * <p>Implements {@link KnowledgeStaleHook} so phase A ingest/delete/reindex call sites
 * automatically mark referencing wiki pages {@code stale} without blocking the main
 * flow. Visibility follows phase A: {@code visibility='shared' OR owner_user_id=userId};
 * write/archive/rebuild require owner match (legacy owner-less shared pages are manageable
 * by any logged-in user). Archived pages are hidden by default.
 */
@Service
public class KnowledgeWikiService implements KnowledgeStaleHook {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeWikiService.class);

    public static final String STATUS_ACTIVE = "active";
    public static final String STATUS_STALE = "stale";
    public static final String STATUS_ARCHIVED = "archived";

    private final KnowledgeWikiMapper mapper;
    private final ObjectMapper objectMapper;
    private final HarnessProperties properties;

    @Autowired(required = false)
    private TraceRecorder traceRecorder;

    public KnowledgeWikiService(KnowledgeWikiMapper mapper,
                                ObjectMapper objectMapper,
                                HarnessProperties properties) {
        this.mapper = mapper;
        this.objectMapper = objectMapper;
        this.properties = properties;
    }

    // ========== Queries ==========

    /**
     * List visible wiki pages. Archived pages are hidden unless {@code status} explicitly
     * asks for {@code archived}.
     */
    public List<KnowledgeWikiDetail> list(Long userId, String status, String collection, String topic) {
        if (userId == null) {
            return List.of();
        }
        List<KnowledgeWikiEntity> rows = mapper.findVisible(userId, trimToNull(status),
                trimToNull(collection), trimToNull(topic));
        if (rows == null || rows.isEmpty()) {
            return List.of();
        }
        List<KnowledgeWikiDetail> result = new ArrayList<>(rows.size());
        for (KnowledgeWikiEntity row : rows) {
            if (row == null) {
                continue;
            }
            result.add(KnowledgeWikiDetail.from(row, parseSourceRefs(row.getSourceRefsJson())));
        }
        return result;
    }

    /** Get one visible wiki page (active or stale; archived hidden). */
    public KnowledgeWikiDetail get(Long userId, String wikiId) {
        if (userId == null || wikiId == null || wikiId.isBlank()) {
            return null;
        }
        KnowledgeWikiEntity entity = mapper.findVisibleById(userId, wikiId.trim());
        if (entity == null) {
            return null;
        }
        return KnowledgeWikiDetail.from(entity, parseSourceRefs(entity.getSourceRefsJson()));
    }

    /** Alias for tool/read callers: same visibility rules as {@link #get(Long, String)}. */
    public KnowledgeWikiDetail read(Long userId, String wikiId) {
        return get(userId, wikiId);
    }

    /** Look up a visible active/stale wiki page by exact title (best: active first). */
    public KnowledgeWikiDetail findByTitle(Long userId, String title) {
        if (userId == null || title == null || title.isBlank()) {
            return null;
        }
        KnowledgeWikiEntity entity = mapper.findVisibleByTitle(userId, title.trim());
        if (entity == null) {
            return null;
        }
        return KnowledgeWikiDetail.from(entity, parseSourceRefs(entity.getSourceRefsJson()));
    }

    /**
     * Search active visible wiki pages. Uses MySQL FULLTEXT (ngram) and falls back to
     * LIKE keyword matching when FULLTEXT is unavailable or returns nothing. Stale and
     * archived pages are excluded.
     */
    public List<WikiSearchHit> search(Long userId, String query, int topK) {
        if (userId == null || query == null || query.isBlank() || topK <= 0) {
            return List.of();
        }
        String trimmed = query.trim();
        int limit = Math.max(1, Math.min(topK, 100));
        List<KnowledgeWikiEntity> rows = null;
        boolean usedLike = false;
        try {
            rows = mapper.searchFulltext(userId, trimmed, limit);
            if (rows == null || rows.isEmpty()) {
                usedLike = true;
                rows = searchLike(userId, trimmed, limit);
            }
        } catch (Exception e) {
            usedLike = true;
            log.warn("[RAG-WIKI] FULLTEXT search failed, falling back to LIKE: {}", e.getMessage());
            rows = searchLike(userId, trimmed, limit);
        }
        if (rows == null || rows.isEmpty()) {
            log.info("[RAG-WIKI] search userId={} query='{}' mode={} returned=0",
                    userId, truncate(trimmed, 50), usedLike ? "like" : "fulltext");
            return List.of();
        }
        List<WikiSearchHit> hits = new ArrayList<>(rows.size());
        int rank = 0;
        for (KnowledgeWikiEntity wiki : rows) {
            if (wiki == null || !STATUS_ACTIVE.equalsIgnoreCase(wiki.getStatus())) {
                continue;
            }
            rank++;
            double score = wiki.getScore() != null && wiki.getScore() > 0
                    ? wiki.getScore() : 1.0 / (rank + 1);
            hits.add(new WikiSearchHit(wiki, parseSourceRefs(wiki.getSourceRefsJson()), score));
        }
        log.info("[RAG-WIKI] search userId={} query='{}' mode={} returned={}",
                userId, truncate(trimmed, 50), usedLike ? "like" : "fulltext", hits.size());
        return hits;
    }

    private List<KnowledgeWikiEntity> searchLike(Long userId, String query, int limit) {
        try {
            List<String> keywords = KnowledgeService.extractKeywords(query);
            if (keywords.isEmpty()) {
                keywords = List.of(query);
            }
            List<KnowledgeWikiEntity> rows = mapper.searchLike(userId, keywords, limit);
            return rows == null ? List.of() : rows;
        } catch (Exception e) {
            log.warn("[RAG-WIKI] LIKE search failed: {}", e.getMessage());
            return List.of();
        }
    }

    /** Raw lookup (used internally for owner checks / rebuild). */
    public KnowledgeWikiEntity findById(String wikiId) {
        if (wikiId == null || wikiId.isBlank()) {
            return null;
        }
        return mapper.selectById(wikiId.trim());
    }

    /** Stale pages for the optional scheduled refresh (oldest updated first). */
    public List<KnowledgeWikiEntity> findStaleWikis(int limit) {
        int safeLimit = limit <= 0 ? 5 : Math.min(limit, 50);
        List<KnowledgeWikiEntity> rows = mapper.findStaleLimited(safeLimit);
        return rows == null ? List.of() : rows;
    }

    // ========== Mutations ==========

    /**
     * Archive (soft-delete) a wiki page. Requires owner match (legacy owner-less shared
     * pages are manageable by any logged-in user).
     */
    @Transactional
    public boolean archive(Long userId, String wikiId) {
        if (userId == null || wikiId == null || wikiId.isBlank()) {
            return false;
        }
        KnowledgeWikiEntity existing = mapper.selectById(wikiId.trim());
        if (existing == null || STATUS_ARCHIVED.equalsIgnoreCase(existing.getStatus())) {
            return false;
        }
        if (existing.getOwnerUserId() != null && !existing.getOwnerUserId().equals(userId)) {
            log.warn("[RAG-WIKI] archive denied userId={} wikiId={} owner={}",
                    userId, wikiId, existing.getOwnerUserId());
            return false;
        }
        int updated = mapper.markArchived(wikiId.trim(), LocalDateTime.now());
        log.info("[RAG-WIKI] archive userId={} wikiId={} updated={}", userId, wikiId, updated);
        return updated > 0;
    }

    /** Alias for archive used by delete APIs/tests. */
    public boolean delete(Long userId, String wikiId) {
        return archive(userId, wikiId);
    }

    /**
     * Persist a built wiki page: inserts a new page (version 1) when {@code wikiId} is
     * blank, or updates an owned existing page (version + 1, status reset to active).
     */
    @Transactional
    public KnowledgeWikiDetail saveBuilt(Long userId, String wikiId, String visibility,
                                         String collection, String title, String topic,
                                         String summary, String content, List<WikiSourceRef> sourceRefs) {
        if (userId == null) {
            throw new KnowledgeValidationException("userId 不能为空");
        }
        if (title == null || title.isBlank()) {
            throw new KnowledgeValidationException("Wiki 标题不能为空");
        }
        if (content == null || content.isBlank()) {
            throw new KnowledgeValidationException("Wiki 内容不能为空");
        }
        HarnessProperties.Rag cfg = properties.getRag();
        String normalizedVisibility = KnowledgeIngestService.normalizeVisibility(
                visibility, cfg.getDefaultVisibility());
        String normalizedTitle = truncate(title.trim(), 255);
        String normalizedTopic = truncate(trimToNull(topic), 255);
        String normalizedCollection = truncate(trimToNull(collection), 128);
        String refsJson = serializeSourceRefs(sourceRefs);
        LocalDateTime now = LocalDateTime.now();

        if (wikiId == null || wikiId.isBlank()) {
            KnowledgeWikiEntity entity = new KnowledgeWikiEntity();
            entity.setId(UUID.randomUUID().toString());
            entity.setOwnerUserId(userId);
            entity.setVisibility(normalizedVisibility);
            entity.setCollection(normalizedCollection);
            entity.setTitle(normalizedTitle);
            entity.setTopic(normalizedTopic);
            entity.setSummary(summary);
            entity.setContent(content);
            entity.setSourceRefsJson(refsJson);
            entity.setStatus(STATUS_ACTIVE);
            entity.setVersion(1);
            entity.setLastBuiltAt(now);
            entity.setCreatedAt(now);
            entity.setUpdatedAt(now);
            mapper.insert(entity);
            log.info("[RAG-WIKI] created wikiId={} userId={} title='{}' version=1 sources={}",
                    entity.getId(), userId, normalizedTitle,
                    sourceRefs == null ? 0 : sourceRefs.size());
            return KnowledgeWikiDetail.from(entity, sourceRefs == null ? List.of() : sourceRefs);
        }

        KnowledgeWikiEntity existing = mapper.selectById(wikiId.trim());
        if (existing == null || STATUS_ARCHIVED.equalsIgnoreCase(existing.getStatus())) {
            throw new KnowledgeNotFoundException("Wiki 页不存在: " + wikiId);
        }
        if (existing.getOwnerUserId() != null && !existing.getOwnerUserId().equals(userId)) {
            throw new KnowledgeValidationException("无权操作该 Wiki 页: " + wikiId);
        }
        int oldVersion = existing.getVersion() == null ? 1 : existing.getVersion();
        int newVersion = oldVersion + 1;
        existing.setVisibility(normalizedVisibility);
        existing.setCollection(normalizedCollection);
        existing.setTitle(normalizedTitle);
        existing.setTopic(normalizedTopic);
        existing.setSummary(summary);
        existing.setContent(content);
        existing.setSourceRefsJson(refsJson);
        existing.setStatus(STATUS_ACTIVE);
        existing.setVersion(newVersion);
        existing.setLastBuiltAt(now);
        existing.setUpdatedAt(now);
        mapper.updateById(existing);
        log.info("[RAG-WIKI] updated wikiId={} userId={} title='{}' version={} sources={}",
                existing.getId(), userId, normalizedTitle, newVersion,
                sourceRefs == null ? 0 : sourceRefs.size());
        return KnowledgeWikiDetail.from(existing, sourceRefs == null ? List.of() : sourceRefs);
    }

    // ========== Stale marking (KnowledgeStaleHook) ==========

    /**
     * Scan active wiki pages and mark those whose {@code source_refs_json} references any
     * of the affected documentIds/chunkIds as {@code stale}. Best-effort: never throws into
     * the ingest/delete/reindex caller.
     */
    @Override
    public List<String> markStaleByDocumentIds(Collection<String> documentIds) {
        Set<String> affected = new LinkedHashSet<>();
        if (documentIds != null) {
            for (String id : documentIds) {
                if (id != null && !id.isBlank()) {
                    affected.add(id.trim());
                }
            }
        }
        if (affected.isEmpty()) {
            return List.of();
        }
        long start = System.currentTimeMillis();
        List<String> staleWikiIds = new ArrayList<>();
        try {
            List<KnowledgeWikiEntity> active = mapper.findAllActive();
            if (active != null) {
                LocalDateTime now = LocalDateTime.now();
                for (KnowledgeWikiEntity wiki : active) {
                    if (wiki == null || wiki.getId() == null || !STATUS_ACTIVE.equalsIgnoreCase(wiki.getStatus())) {
                        continue;
                    }
                    List<WikiSourceRef> refs = parseSourceRefs(wiki.getSourceRefsJson());
                    boolean matched = refs.stream().anyMatch(ref -> ref != null
                            && ((ref.documentId() != null && affected.contains(ref.documentId()))
                            || (ref.chunkId() != null && affected.contains(ref.chunkId()))));
                    if (!matched) {
                        continue;
                    }
                    try {
                        int updated = mapper.markStale(wiki.getId(), now);
                        if (updated > 0) {
                            staleWikiIds.add(wiki.getId());
                        }
                    } catch (Exception e) {
                        log.warn("[RAG-WIKI-STALE] failed to mark wikiId={} stale: {}",
                                wiki.getId(), e.getMessage());
                    }
                }
            }
        } catch (Exception e) {
            log.warn("[RAG-WIKI-STALE] failed to scan active wiki pages for {}: {}",
                    affected, e.getMessage());
        }
        log.info("[RAG-WIKI-STALE] affectedIds={} markedWikiIds={}", affected, staleWikiIds);
        recordStaleTrace(affected, staleWikiIds, start);
        return staleWikiIds;
    }

    private void recordStaleTrace(Set<String> affectedIds, List<String> staleWikiIds, long start) {
        if (traceRecorder == null) {
            return;
        }
        long duration = Math.max(0, System.currentTimeMillis() - start);
        Map<String, Object> attrs = new LinkedHashMap<>();
        attrs.put("wikiIds", staleWikiIds);
        attrs.put("docIds", new ArrayList<>(affectedIds));
        attrs.put("reason", "documents_changed");
        attrs.put("durationMs", duration);
        traceRecorder.record("wiki_stale", "stale", "ok", duration, attrs);
    }

    // ========== JSON helpers ==========

    /** Parse {@code source_refs_json}; malformed/blank JSON degrades to an empty list. */
    public List<WikiSourceRef> parseSourceRefs(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            List<WikiSourceRef> refs = objectMapper.readValue(json,
                    new TypeReference<List<WikiSourceRef>>() {});
            return refs == null ? List.of() : refs;
        } catch (Exception e) {
            log.warn("[RAG-WIKI] failed to parse source_refs_json: {}", e.getMessage());
            return List.of();
        }
    }

    public String serializeSourceRefs(List<WikiSourceRef> sourceRefs) {
        try {
            return objectMapper.writeValueAsString(sourceRefs == null ? List.of() : sourceRefs);
        } catch (Exception e) {
            log.warn("[RAG-WIKI] failed to serialize source refs: {}", e.getMessage());
            return "[]";
        }
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max);
    }

}
