package uct8086.ai.rag.knowledge;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.metrics.ChatMetrics;
import uct8086.ai.observability.TraceRecorder;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import uct8086.ai.rag.model.KnowledgeDocumentDetail;
import uct8086.ai.rag.model.KnowledgeHit;
import uct8086.ai.rag.model.KnowledgeIngestResult;
import uct8086.ai.rag.model.KnowledgeNotFoundException;
import uct8086.ai.rag.model.KnowledgeSearchOptions;
import uct8086.ai.rag.model.KnowledgeSearchResult;
import uct8086.ai.rag.persistence.KnowledgeChunkEntity;
import uct8086.ai.rag.persistence.KnowledgeDocumentEntity;
import uct8086.ai.rag.persistence.KnowledgeRepository;
import uct8086.ai.rag.rerank.RagReranker;

/**
 * Unified knowledge retrieval and management service (phase A).
 *
 * <p>Search pipeline: permission/status/collection/document filters are applied in both
 * vector hydration and sparse SQL; vector recall (topK=recallTopK, threshold) and sparse
 * recall (MySQL FULLTEXT ngram, falling back to LIKE keywords) are fused with RRF when
 * hybrid is enabled; results are hydrated from MySQL (truth source), optionally reranked
 * by {@link RagReranker} (a valid empty selection means no relevant evidence and returns
 * an empty result; disabled/timeout/invalid output degrades to fused order), truncated to topK, and optionally
 * expanded with Small-to-Big parent context.
 */
@Service
public class KnowledgeService {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeService.class);

    private static final Pattern TOKEN_RUN = Pattern.compile("[a-z0-9_]+|[\\u4e00-\\u9fff]+");
    private static final int MAX_LIKE_KEYWORDS = 8;
    private static final int MAX_LIST_LIMIT = 100;

    private final KnowledgeRepository repository;
    private final KnowledgeVectorService vectorService;
    private final RagReranker reranker;
    private final KnowledgeIngestService ingestService;
    private final HarnessProperties properties;

    @Autowired(required = false)
    private TraceRecorder traceRecorder;

    @Autowired(required = false)
    private ChatMetrics chatMetrics;

    public KnowledgeService(KnowledgeRepository repository,
                            KnowledgeVectorService vectorService,
                            RagReranker reranker,
                            KnowledgeIngestService ingestService,
                            HarnessProperties properties) {
        this.repository = repository;
        this.vectorService = vectorService;
        this.reranker = reranker;
        this.ingestService = ingestService;
        this.properties = properties;
    }

    // ========== Search ==========

    public KnowledgeSearchResult search(Long userId, String query, KnowledgeSearchOptions options) {
        long searchStart = System.currentTimeMillis();
        if (userId == null || query == null || query.isBlank()) {
            recordSearchMetrics(true, searchStart);
            return KnowledgeSearchResult.empty();
        }
        HarnessProperties.Rag cfg = properties.getRag();
        KnowledgeSearchOptions opts = options == null ? KnowledgeSearchOptions.defaults() : options;
        String trimmedQuery = query.trim();

        int maxTopK = cfg.getMaxTopK() > 0 ? cfg.getMaxTopK() : 20;
        int defaultTopK = cfg.getSearchDefaultTopK() > 0 ? cfg.getSearchDefaultTopK() : 5;
        int requestedTopK = opts.topK() != null ? opts.topK() : defaultTopK;
        int topK = Math.max(1, Math.min(requestedTopK, maxTopK));
        double threshold = opts.similarityThreshold() != null
                ? opts.similarityThreshold() : cfg.getSimilarityThreshold();
        threshold = Math.max(0.0, Math.min(1.0, threshold));
        String collection = trimToNull(opts.collection());
        String documentId = trimToNull(opts.documentId());
        boolean hybrid = cfg.isHybridEnabled();
        int recallTopK = Math.max(1, Math.max(cfg.getRecallTopK(), topK));

        Map<String, RankedCandidate> candidates = new LinkedHashMap<>();
        int vectorHits = 0;
        long vectorStart = System.currentTimeMillis();
        String vectorError = null;
        boolean vectorAttempted = false;
        List<String> vectorCandidateIds = List.of();
        if (vectorService != null && vectorService.isAvailable()) {
            vectorAttempted = true;
            try {
                List<KnowledgeVectorService.VectorHit> vectorResults =
                        vectorService.supportsServerSideFilters()
                                ? vectorService.searchByQuery(trimmedQuery, recallTopK, threshold,
                                        userId, collection, documentId)
                                : vectorService.searchByQuery(trimmedQuery, recallTopK, threshold);
                if (vectorResults != null && !vectorResults.isEmpty()) {
                    List<String> chunkIds = vectorResults.stream()
                            .filter(Objects::nonNull)
                            .map(KnowledgeVectorService.VectorHit::chunkId)
                            .filter(id -> id != null && !id.isBlank())
                            .distinct()
                            .toList();
                    vectorCandidateIds = chunkIds;
                    if (!chunkIds.isEmpty()) {
                        List<KnowledgeChunkEntity> visible = repository.findVisibleChunksByIds(
                                userId, chunkIds, collection, documentId);
                        Map<String, KnowledgeChunkEntity> byId = new LinkedHashMap<>();
                        if (visible != null) {
                            for (KnowledgeChunkEntity chunk : visible) {
                                if (chunk != null && chunk.getId() != null) {
                                    byId.putIfAbsent(chunk.getId(), chunk);
                                }
                            }
                        }
                        int rank = 0;
                        for (KnowledgeVectorService.VectorHit hit : vectorResults) {
                            if (hit == null || hit.chunkId() == null) {
                                continue;
                            }
                            if (hit.score() < threshold) {
                                continue;
                            }
                            KnowledgeChunkEntity chunk = byId.get(hit.chunkId());
                            if (chunk == null) {
                                continue; // orphan vector, unauthorized, deleted or filtered out
                            }
                            RankedCandidate candidate = candidates.computeIfAbsent(
                                    chunk.getId(), k -> new RankedCandidate(chunk));
                            if (candidate.vectorRank > 0) {
                                continue;
                            }
                            rank++;
                            candidate.vectorRank = rank;
                            candidate.similarity = hit.score();
                            candidate.chunk = chunk;
                            vectorHits++;
                        }
                    }
                }
            } catch (Exception e) {
                vectorError = e.getMessage();
                log.warn("[KNOWLEDGE-SEARCH] vector recall failed userId={} query='{}': {}",
                        userId, truncate(trimmedQuery, 50), e.getMessage());
            }
        }
        recordVectorRecall(traceRecorder, vectorAttempted, vectorError, vectorHits,
                vectorCandidateIds, recallTopK, threshold, vectorStart);

        int sparseHits = 0;
        long sparseStart = System.currentTimeMillis();
        List<String> sparseCandidateIds = List.of();
        String sparseSource = "none";
        String sparseError = null;
        if (hybrid || candidates.isEmpty()) {
            SparseRecallResult sparseResult = sparseRecall(
                    userId, trimmedQuery, collection, documentId, recallTopK);
            sparseSource = sparseResult.source();
            sparseError = combineErrors(sparseResult.fulltextError(), sparseResult.likeError());
            int rank = 0;
            List<String> ids = new ArrayList<>();
            for (KnowledgeChunkEntity chunk : sparseResult.chunks()) {
                if (chunk == null || chunk.getId() == null || chunk.getId().isBlank()) {
                    continue;
                }
                if (chunk.getLevel() != null && !"child".equalsIgnoreCase(chunk.getLevel())) {
                    continue;
                }
                if (chunk.getStatus() != null && !"active".equalsIgnoreCase(chunk.getStatus())) {
                    continue;
                }
                RankedCandidate candidate = candidates.computeIfAbsent(
                        chunk.getId(), k -> new RankedCandidate(chunk));
                if (candidate.sparseRank > 0) {
                    continue;
                }
                rank++;
                candidate.sparseRank = rank;
                candidate.chunk = chunk;
                sparseHits++;
                ids.add(chunk.getId());
            }
            sparseCandidateIds = ids;
            recordSparseRecall(traceRecorder, true, sparseError, sparseHits, sparseCandidateIds,
                    sparseSource, recallTopK, sparseStart);
        } else {
            recordSparseRecall(traceRecorder, false, null, 0, List.of(), "skipped", recallTopK, sparseStart);
        }

        if (candidates.isEmpty()) {
            log.info("[KNOWLEDGE-SEARCH] userId={} query='{}' no candidates (vector={}, sparse={})",
                    userId, truncate(trimmedQuery, 50), vectorHits, sparseHits);
            recordSearchMetrics(true, searchStart);
            return KnowledgeSearchResult.empty();
        }

        // Hydrate documents (defensive permission/status check + metadata).
        Set<String> docIds = new LinkedHashSet<>();
        for (RankedCandidate candidate : candidates.values()) {
            if (candidate.chunk.getDocumentId() != null) {
                docIds.add(candidate.chunk.getDocumentId());
            }
        }
        List<KnowledgeDocumentEntity> documents = repository.findVisibleDocumentsByIds(userId, docIds);
        Map<String, KnowledgeDocumentEntity> docById = new HashMap<>();
        if (documents != null) {
            for (KnowledgeDocumentEntity document : documents) {
                if (document != null && document.getId() != null) {
                    docById.putIfAbsent(document.getId(), document);
                }
            }
        }
        candidates.entrySet().removeIf(entry -> {
            String did = entry.getValue().chunk.getDocumentId();
            return did == null || !docById.containsKey(did);
        });
        if (candidates.isEmpty()) {
            log.info("[KNOWLEDGE-SEARCH] userId={} query='{}' all candidates dropped by permission/status hydration",
                    userId, truncate(trimmedQuery, 50));
            recordSearchMetrics(true, searchStart);
            return KnowledgeSearchResult.empty();
        }

        // RRF fusion (or raw similarity when hybrid is disabled).
        long fusionStart = System.currentTimeMillis();
        double rrfK = cfg.getRrfK() > 0 ? cfg.getRrfK() : 60.0;
        for (RankedCandidate candidate : candidates.values()) {
            if (hybrid) {
                double score = 0.0;
                if (candidate.vectorRank > 0) {
                    score += 1.0 / (rrfK + candidate.vectorRank);
                }
                if (candidate.sparseRank > 0) {
                    score += 1.0 / (rrfK + candidate.sparseRank);
                }
                candidate.score = score;
            } else if (candidate.vectorRank > 0) {
                candidate.score = candidate.similarity;
            } else {
                candidate.score = 1.0 / (rrfK + candidate.sparseRank);
            }
        }

        List<RankedCandidate> ordered = new ArrayList<>(candidates.values());
        ordered.sort(Comparator
                .comparingDouble((RankedCandidate c) -> c.score).reversed()
                .thenComparingInt(c -> c.vectorRank > 0 ? c.vectorRank : Integer.MAX_VALUE)
                .thenComparingInt(c -> c.sparseRank > 0 ? c.sparseRank : Integer.MAX_VALUE)
                .thenComparing(c -> c.chunk.getId() == null ? "" : c.chunk.getId()));
        int totalCandidates = ordered.size();
        recordFusion(traceRecorder, vectorHits, sparseHits, totalCandidates, rrfK, hybrid,
                strategy(vectorHits, sparseHits),
                ordered.stream().map(c -> c.chunk.getId()).filter(Objects::nonNull).toList(),
                System.currentTimeMillis() - fusionStart);

        Map<String, KnowledgeChunkEntity> chunkById = new HashMap<>();
        List<KnowledgeHit> hits = new ArrayList<>(ordered.size());
        for (RankedCandidate candidate : ordered) {
            KnowledgeChunkEntity chunk = candidate.chunk;
            chunkById.put(chunk.getId(), chunk);
            KnowledgeDocumentEntity document = docById.get(chunk.getDocumentId());
            hits.add(toHit(candidate, document));
        }

        // Optional LLM rerank:
        //   - valid selection -> reorder hits;
        //   - valid empty selection ({"selected":[]}) -> no relevant evidence, return empty
        //     hits without falling back to the fused order;
        //   - disabled/timeout/exception/invalid output -> degraded, keep fused order.
        boolean reranked = false;
        boolean rerankNoRelevant = false;
        boolean rerankDegraded = false;
        List<String> rerankSelected = List.of();
        boolean rerankAttempted = false;
        String rerankError = null;
        int rerankCandidateCount = hits.size();
        long rerankStart = System.currentTimeMillis();
        boolean rerankRequested = opts.rerankEnabled() != null
                ? opts.rerankEnabled() : cfg.isRerankEnabled();
        boolean rerankAllowed = rerankRequested && cfg.isRerankEnabled() && cfg.isRerankLlmEnabled();
        if (rerankAllowed && reranker != null && hits.size() > 1) {
            rerankAttempted = true;
            try {
                Optional<List<String>> rerankOrder = reranker.rerank(userId, trimmedQuery, hits);
                if (rerankOrder == null || rerankOrder.isEmpty()) {
                    rerankDegraded = true;
                } else if (rerankOrder.get().isEmpty()) {
                    rerankNoRelevant = true;
                    reranked = true;
                    rerankSelected = List.of();
                    hits = List.of();
                    log.info("[KNOWLEDGE-SEARCH] userId={} query='{}' no_relevant after rerank "
                                    + "(valid empty selection), returning empty hits",
                            userId, truncate(trimmedQuery, 50));
                } else {
                    rerankSelected = List.copyOf(rerankOrder.get());
                    hits = applyRerankOrder(hits, rerankOrder.get());
                    reranked = true;
                }
            } catch (Exception e) {
                rerankError = e.getMessage();
                rerankDegraded = true;
                log.warn("[KNOWLEDGE-SEARCH] rerank failed, using fused order: {}", e.getMessage());
            }
        }
        if (rerankAttempted) {
            long rerankDuration = System.currentTimeMillis() - rerankStart;
            String rerankOutcome = rerankDegraded ? "rerank_degraded"
                    : (rerankNoRelevant ? "no_relevant" : "selected");
            if (traceRecorder != null) {
                Map<String, Object> attrs = new LinkedHashMap<>();
                attrs.put("candidateCount", rerankCandidateCount);
                attrs.put("selectedIds", rerankSelected);
                attrs.put("reranked", reranked);
                attrs.put("noRelevant", rerankNoRelevant);
                attrs.put("degraded", rerankDegraded);
                attrs.put("outcome", rerankOutcome);
                attrs.put("durationMs", rerankDuration);
                if (rerankError != null) {
                    attrs.put("error", rerankError);
                }
                traceRecorder.record("rerank", "llm", rerankDegraded ? "degraded" : "ok",
                        rerankDuration, attrs);
            }
            if (rerankDegraded && chatMetrics != null) {
                chatMetrics.recordRagRerankFallback();
            }
        }

        if (hits.size() > topK) {
            hits = new ArrayList<>(hits.subList(0, topK));
        }

        boolean parentEnabled = opts.parentChunkEnabled() != null
                ? opts.parentChunkEnabled() : cfg.isParentChunkEnabled();
        if (parentEnabled) {
            hits = expandParents(hits, chunkById);
        }

        String strategy = hits.isEmpty() ? "none" : strategy(vectorHits, sparseHits);
        log.info("[KNOWLEDGE-SEARCH] userId={} query='{}' strategy={} vectorHits={} sparseHits={} "
                        + "candidates={} returned={} reranked={} rerankOutcome={}",
                userId, truncate(trimmedQuery, 50), strategy, vectorHits, sparseHits,
                totalCandidates, hits.size(), reranked,
                !rerankAttempted ? "not_attempted"
                        : (rerankDegraded ? "rerank_degraded" : (rerankNoRelevant ? "no_relevant" : "selected")));
        KnowledgeSearchResult result = new KnowledgeSearchResult(hits, strategy, totalCandidates,
                vectorHits, sparseHits, reranked, rerankSelected);
        recordSearchMetrics(result.isEmpty(), searchStart);
        return result;
    }

    private SparseRecallResult sparseRecall(Long userId, String query, String collection,
                                            String documentId, int limit) {
        String fulltextError = null;
        String likeError = null;
        try {
            List<KnowledgeChunkEntity> fulltext = repository.searchFulltext(
                    userId, query, collection, documentId, limit);
            if (fulltext != null && !fulltext.isEmpty()) {
                return new SparseRecallResult(fulltext, "fulltext", null, null);
            }
        } catch (Exception e) {
            fulltextError = e.getMessage();
            log.warn("[KNOWLEDGE-SEARCH] FULLTEXT recall failed, falling back to LIKE: {}", e.getMessage());
        }
        try {
            List<String> keywords = extractKeywords(query);
            if (keywords.isEmpty()) {
                return new SparseRecallResult(List.of(), "none", fulltextError, null);
            }
            List<KnowledgeChunkEntity> like = repository.searchByLike(
                    userId, keywords, collection, documentId, limit);
            if (like == null || like.isEmpty()) {
                return new SparseRecallResult(List.of(), "none", fulltextError, null);
            }
            return new SparseRecallResult(like, "like", fulltextError, null);
        } catch (Exception e) {
            likeError = e.getMessage();
            log.warn("[KNOWLEDGE-SEARCH] LIKE fallback failed: {}", e.getMessage());
            return new SparseRecallResult(List.of(), "none", fulltextError, likeError);
        }
    }

    private List<KnowledgeHit> expandParents(List<KnowledgeHit> hits,
                                            Map<String, KnowledgeChunkEntity> chunkById) {
        List<String> parentIds = new ArrayList<>();
        for (KnowledgeHit hit : hits) {
            KnowledgeChunkEntity chunk = chunkById.get(hit.chunkId());
            if (chunk != null && chunk.getParentId() != null && !chunk.getParentId().isBlank()) {
                parentIds.add(chunk.getParentId());
            }
        }
        if (parentIds.isEmpty()) {
            return hits;
        }
        Map<String, KnowledgeChunkEntity> parentsById = new HashMap<>();
        try {
            List<KnowledgeChunkEntity> parents = repository.findChunksByIds(
                    parentIds.stream().distinct().toList());
            if (parents != null) {
                for (KnowledgeChunkEntity parent : parents) {
                    if (parent != null && parent.getId() != null
                            && (parent.getStatus() == null || "active".equalsIgnoreCase(parent.getStatus()))) {
                        parentsById.putIfAbsent(parent.getId(), parent);
                    }
                }
            }
        } catch (Exception e) {
            log.warn("[KNOWLEDGE-SEARCH] parent expansion failed, using child chunks: {}", e.getMessage());
            return hits;
        }
        List<KnowledgeHit> expanded = new ArrayList<>(hits.size());
        for (KnowledgeHit hit : hits) {
            KnowledgeChunkEntity chunk = chunkById.get(hit.chunkId());
            String parentId = chunk != null ? chunk.getParentId() : null;
            KnowledgeChunkEntity parent = parentId != null ? parentsById.get(parentId) : null;
            if (parent != null && parent.getContent() != null && !parent.getContent().isBlank()
                    && Objects.equals(parent.getDocumentId(), hit.documentId())) {
                expanded.add(hit.withParentContent(parent.getContent()));
            } else {
                expanded.add(hit);
            }
        }
        return expanded;
    }

    private static KnowledgeHit toHit(RankedCandidate candidate, KnowledgeDocumentEntity document) {
        KnowledgeChunkEntity chunk = candidate.chunk;
        String title = chunk.getTitle() != null && !chunk.getTitle().isBlank()
                ? chunk.getTitle() : (document != null ? document.getTitle() : null);
        return new KnowledgeHit(
                chunk.getId(),
                chunk.getDocumentId(),
                title,
                chunk.getSectionPath(),
                chunk.getContent(),
                null,
                candidate.score,
                chunk.getContentHash(),
                document != null ? document.getCollection() : null,
                chunk.getChunkIndex() == null ? 0 : chunk.getChunkIndex());
    }

    private static List<KnowledgeHit> applyRerankOrder(List<KnowledgeHit> hits, List<String> order) {
        Map<String, KnowledgeHit> byChunkId = new LinkedHashMap<>();
        for (KnowledgeHit hit : hits) {
            if (hit.chunkId() != null) {
                byChunkId.putIfAbsent(hit.chunkId(), hit);
            }
        }
        List<KnowledgeHit> reordered = new ArrayList<>(hits.size());
        Set<String> seen = new HashSet<>();
        for (String chunkId : order) {
            if (chunkId == null) {
                continue;
            }
            KnowledgeHit hit = byChunkId.get(chunkId);
            if (hit != null && seen.add(chunkId)) {
                reordered.add(hit);
            }
        }
        for (KnowledgeHit hit : hits) {
            String key = hit.chunkId() == null ? "fallback:" + hit.hashCode() : hit.chunkId();
            if (seen.add(key)) {
                reordered.add(hit);
            }
        }
        return reordered;
    }

    private static String strategy(int vectorHits, int sparseHits) {
        if (vectorHits > 0 && sparseHits > 0) {
            return "hybrid";
        }
        if (vectorHits > 0) {
            return "vector";
        }
        if (sparseHits > 0) {
            return "keyword";
        }
        return "none";
    }

    /**
     * Extract LIKE fallback keywords: lowercased Latin words plus CJK bigrams, capped to
     * a small number of terms to keep the SQL predicate bounded.
     */
    public static List<String> extractKeywords(String query) {
        if (query == null || query.isBlank()) {
            return List.of();
        }
        LinkedHashSet<String> tokens = new LinkedHashSet<>();
        Matcher matcher = TOKEN_RUN.matcher(query.toLowerCase(Locale.ROOT));
        while (matcher.find() && tokens.size() < MAX_LIKE_KEYWORDS) {
            String run = matcher.group();
            char first = run.charAt(0);
            boolean cjk = first >= '\u4e00' && first <= '\u9fff';
            if (cjk) {
                if (run.length() == 1) {
                    tokens.add(run);
                } else {
                    for (int i = 0; i + 2 <= run.length() && tokens.size() < MAX_LIKE_KEYWORDS; i++) {
                        tokens.add(run.substring(i, i + 2));
                    }
                }
            } else if (run.length() >= 2) {
                tokens.add(run);
            }
        }
        return tokens.stream().limit(MAX_LIKE_KEYWORDS).toList();
    }

    // ========== Read ==========

    /**
     * Read a visible chunk (with parent context) or a whole document excerpt. Returns
     * {@code null} when not found or not visible to {@code userId}.
     */
    public KnowledgeHit read(Long userId, String chunkId, String documentId) {
        if (userId == null) {
            return null;
        }
        String cid = trimToNull(chunkId);
        String did = trimToNull(documentId);
        if (cid != null) {
            KnowledgeChunkEntity chunk = repository.findVisibleChunkById(userId, cid);
            if (chunk == null || (chunk.getStatus() != null && !"active".equalsIgnoreCase(chunk.getStatus()))) {
                return null;
            }
            KnowledgeDocumentEntity document = repository.findVisibleDocumentById(userId, chunk.getDocumentId());
            if (document == null) {
                return null;
            }
            String parentContent = null;
            if (chunk.getParentId() != null && !chunk.getParentId().isBlank()) {
                KnowledgeChunkEntity parent = repository.findChunkById(chunk.getParentId());
                if (parent != null && Objects.equals(parent.getDocumentId(), chunk.getDocumentId())
                        && (parent.getStatus() == null || "active".equalsIgnoreCase(parent.getStatus()))) {
                    parentContent = parent.getContent();
                }
            }
            String title = chunk.getTitle() != null && !chunk.getTitle().isBlank()
                    ? chunk.getTitle() : document.getTitle();
            return new KnowledgeHit(
                    chunk.getId(),
                    chunk.getDocumentId(),
                    title,
                    chunk.getSectionPath(),
                    chunk.getContent(),
                    parentContent,
                    0.0,
                    chunk.getContentHash(),
                    document.getCollection(),
                    chunk.getChunkIndex() == null ? 0 : chunk.getChunkIndex());
        }
        if (did != null) {
            KnowledgeDocumentEntity document = repository.findVisibleDocumentById(userId, did);
            if (document == null) {
                return null;
            }
            String content = document.getContent();
            if (content == null || content.isBlank()) {
                List<KnowledgeChunkEntity> children = repository.findChildChunksByDocumentId(document.getId());
                StringBuilder sb = new StringBuilder();
                if (children != null) {
                    for (KnowledgeChunkEntity child : children) {
                        if (child != null && child.getContent() != null && !child.getContent().isBlank()) {
                            if (sb.length() > 0) {
                                sb.append("\n\n");
                            }
                            sb.append(child.getContent());
                        }
                    }
                }
                content = sb.toString();
            }
            return new KnowledgeHit(
                    null,
                    document.getId(),
                    document.getTitle(),
                    null,
                    content,
                    null,
                    0.0,
                    document.getContentHash(),
                    document.getCollection(),
                    0);
        }
        return null;
    }

    // ========== Management (delegates writes to KnowledgeIngestService) ==========

    public List<KnowledgeDocumentEntity> listDocuments(Long userId, String collection, int offset, int limit) {
        if (userId == null) {
            return List.of();
        }
        int safeLimit = limit <= 0 ? 20 : Math.min(limit, MAX_LIST_LIMIT);
        int safeOffset = Math.max(0, offset);
        List<KnowledgeDocumentEntity> documents = repository.listVisibleDocuments(
                userId, trimToNull(collection), safeOffset, safeLimit);
        return documents == null ? List.of() : documents;
    }

    public KnowledgeDocumentDetail getDocument(Long userId, String documentId) {
        if (userId == null || documentId == null || documentId.isBlank()) {
            return null;
        }
        KnowledgeDocumentEntity document = repository.findVisibleDocumentById(userId, documentId);
        if (document == null) {
            return null;
        }
        List<KnowledgeChunkEntity> chunks = repository.findChunksByDocumentId(documentId);
        return new KnowledgeDocumentDetail(document, chunks == null ? List.of() : chunks);
    }

    public boolean deleteDocument(Long userId, String documentId) {
        return ingestService != null && ingestService.deleteDocument(userId, documentId);
    }

    public KnowledgeIngestResult reindexDocument(Long userId, String documentId) {
        if (ingestService == null) {
            throw new KnowledgeNotFoundException("知识文档不存在: " + documentId);
        }
        return ingestService.reindexDocument(userId, documentId);
    }

    // ========== Helpers ==========

    private void recordSearchMetrics(boolean empty, long start) {
        if (chatMetrics != null) {
            chatMetrics.recordRagSearch(empty, Math.max(0, System.currentTimeMillis() - start));
        }
    }

    private static void recordVectorRecall(TraceRecorder traceRecorder, boolean attempted, String error,
                                           int hits, List<String> candidateIds, int topK,
                                           double threshold, long start) {
        if (traceRecorder == null) {
            return;
        }
        long duration = Math.max(0, System.currentTimeMillis() - start);
        Map<String, Object> attrs = new LinkedHashMap<>();
        attrs.put("topK", topK);
        attrs.put("threshold", threshold);
        attrs.put("vectorHits", hits);
        attrs.put("candidateIds", candidateIds);
        attrs.put("durationMs", duration);
        if (error != null) {
            attrs.put("error", error);
        }
        if (!attempted) {
            attrs.put("reason", "vector_store_unavailable");
        }
        String status = error != null ? "degraded" : (attempted ? "ok" : "skipped");
        traceRecorder.record("vector_recall", "vector", status, duration, attrs);
    }

    private static void recordSparseRecall(TraceRecorder traceRecorder, boolean attempted, String error,
                                           int hits, List<String> candidateIds, String source,
                                           int topK, long start) {
        if (traceRecorder == null) {
            return;
        }
        long duration = Math.max(0, System.currentTimeMillis() - start);
        Map<String, Object> attrs = new LinkedHashMap<>();
        attrs.put("topK", topK);
        attrs.put("sparseHits", hits);
        attrs.put("candidateIds", candidateIds);
        attrs.put("source", source);
        attrs.put("durationMs", duration);
        if (error != null) {
            attrs.put("error", error);
        }
        if (!attempted) {
            attrs.put("reason", "skipped");
        }
        String status = !attempted ? "skipped" : (error != null ? "degraded" : "ok");
        traceRecorder.record("sparse_recall", "sparse", status, duration, attrs);
    }

    private static void recordFusion(TraceRecorder traceRecorder, int vectorHits, int sparseHits,
                                     int fusedCount, double rrfK, boolean hybrid, String strategy,
                                     List<String> candidateIds, long duration) {
        if (traceRecorder == null) {
            return;
        }
        Map<String, Object> attrs = new LinkedHashMap<>();
        attrs.put("vectorHits", vectorHits);
        attrs.put("sparseHits", sparseHits);
        attrs.put("fusedCount", fusedCount);
        attrs.put("rrfK", rrfK);
        attrs.put("hybridEnabled", hybrid);
        attrs.put("strategy", strategy);
        attrs.put("candidateIds", candidateIds);
        attrs.put("durationMs", duration);
        traceRecorder.record("fusion", "rrf", "ok", duration, attrs);
    }

    private static String combineErrors(String first, String second) {
        if (first == null || first.isBlank()) {
            return second;
        }
        if (second == null || second.isBlank()) {
            return first;
        }
        return first + "; " + second;
    }

    private record SparseRecallResult(List<KnowledgeChunkEntity> chunks, String source,
                                      String fulltextError, String likeError) {
    }

    private static final class RankedCandidate {
        KnowledgeChunkEntity chunk;
        int vectorRank;
        int sparseRank;
        double similarity;
        double score;

        RankedCandidate(KnowledgeChunkEntity chunk) {
            this.chunk = chunk;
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
            return "";
        }
        return value.length() <= max ? value : value.substring(0, max) + "...";
    }
}
