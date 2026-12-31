package uct8086.ai.vector;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.memory.persistence.MemoryEntity;
import uct8086.ai.memory.model.MemoryEntry;
import uct8086.ai.memory.persistence.MemoryMapper;
import uct8086.ai.memory.service.MemoryVectorService;
import uct8086.ai.observability.TraceRecorder;
import uct8086.ai.rag.persistence.KnowledgeChunkEntity;
import uct8086.ai.rag.persistence.KnowledgeDocumentEntity;
import uct8086.ai.rag.persistence.KnowledgeRepository;
import uct8086.ai.rag.knowledge.KnowledgeVectorService;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Backfill/rebuild operations for the derived pgvector index.
 *
 * <p>MySQL remains the truth source: rebuild scans active rows from MySQL and re-indexes
 * their vectors idempotently (unchanged content hash/model/dimensions are skipped unless
 * {@code force=true}; mismatched embedding models are re-embedded automatically). Runs are
 * tenant-scoped, per-item retried with bounded backoff, failure-isolated, dry-run capable
 * and report log/metrics/trace summaries without logging content or secrets.
 */
@Service
public class VectorBackfillService {

    private static final Logger log = LoggerFactory.getLogger(VectorBackfillService.class);
    private static final int MAX_ERRORS = 20;

    private final KnowledgeRepository knowledgeRepository;
    private final MemoryMapper memoryMapper;
    private final KnowledgeVectorService knowledgeVectorService;
    private final MemoryVectorService memoryVectorService;
    private final HarnessProperties properties;

    @Autowired(required = false)
    private TraceRecorder traceRecorder;

    @Autowired(required = false)
    private VectorIndexMetrics metrics;

    public VectorBackfillService(KnowledgeRepository knowledgeRepository,
                                 MemoryMapper memoryMapper,
                                 KnowledgeVectorService knowledgeVectorService,
                                 MemoryVectorService memoryVectorService,
                                 HarnessProperties properties) {
        this.knowledgeRepository = knowledgeRepository;
        this.memoryMapper = memoryMapper;
        this.knowledgeVectorService = knowledgeVectorService;
        this.memoryVectorService = memoryVectorService;
        this.properties = properties;
    }

    // ========== Knowledge rebuild ==========

    /**
     * Rebuild child-chunk vectors for a user's accessible knowledge documents (owned by
     * the user or legacy owner-less shared), optionally filtered by collection.
     */
    public VectorRebuildResult rebuildKnowledge(Long userId, String collection,
                                                boolean dryRun, boolean force) {
        long start = System.currentTimeMillis();
        String sourceType = VectorIndexSettings.SOURCE_TYPE_KNOWLEDGE;
        String normalizedCollection = collection == null || collection.isBlank()
                ? null : collection.trim();
        List<String> errors = new ArrayList<>();
        if (userId == null) {
            return finish(sourceType, userId, normalizedCollection, dryRun, force,
                    0, 0, 0, 0, List.of("userId is required"), false, start);
        }
        if (knowledgeRepository == null) {
            return finish(sourceType, userId, normalizedCollection, dryRun, force,
                    0, 0, 0, 0, List.of("knowledge repository unavailable"), false, start);
        }
        if (!dryRun) {
            boolean available = knowledgeVectorService != null && knowledgeVectorService.isAvailable();
            if (!available) {
                log.warn("[VECTOR-REBUILD] knowledge rebuild skipped: vector store unavailable/disabled userId={}",
                        userId);
                return finish(sourceType, userId, normalizedCollection, dryRun, force,
                        0, 0, 0, 0, List.of("vector store unavailable/disabled"), false, start);
            }
        }

        List<KnowledgeDocumentEntity> documents;
        try {
            documents = knowledgeRepository.findDocumentsForRebuild(userId, normalizedCollection);
        } catch (Exception e) {
            log.warn("[VECTOR-REBUILD] knowledge scan failed userId={} error={}", userId, message(e));
            return finish(sourceType, userId, normalizedCollection, dryRun, force,
                    0, 0, 0, 0, List.of("scan failed: " + safeError(e)), false, start);
        }
        if (documents == null) {
            documents = List.of();
        }

        int scanned = 0;
        int indexed = 0;
        int skipped = 0;
        int failed = 0;
        int documentsScanned = 0;
        for (KnowledgeDocumentEntity document : documents) {
            if (document == null || document.getId() == null || document.getId().isBlank()) {
                continue;
            }
            documentsScanned++;
            List<KnowledgeChunkEntity> children;
            try {
                children = knowledgeRepository.findChildChunksByDocumentId(document.getId());
            } catch (Exception e) {
                failed++;
                addError(errors, "document " + document.getId() + " chunks scan failed: " + safeError(e));
                continue;
            }
            if (children == null || children.isEmpty()) {
                continue;
            }
            List<KnowledgeChunkEntity> indexable = new ArrayList<>();
            for (KnowledgeChunkEntity child : children) {
                if (child == null || child.getId() == null || child.getId().isBlank()
                        || child.getContent() == null || child.getContent().isBlank()) {
                    continue;
                }
                if (child.getStatus() != null && !"active".equalsIgnoreCase(child.getStatus())) {
                    continue;
                }
                if (child.getLevel() != null && !"child".equalsIgnoreCase(child.getLevel())) {
                    continue;
                }
                indexable.add(child);
            }
            scanned += indexable.size();
            if (dryRun || indexable.isEmpty()) {
                continue;
            }
            VectorUpsertResult result = indexKnowledgeWithRetry(document, indexable, force);
            if (result == null) {
                failed += indexable.size();
                addError(errors, "document " + document.getId() + " vector upsert returned null");
            } else {
                indexed += result.indexed();
                skipped += result.skipped();
                failed += result.failed();
                for (String error : result.errors()) {
                    addError(errors, error);
                }
            }
        }
        log.info("[VECTOR-REBUILD] knowledge userId={} collection={} dryRun={} force={} documents={} "
                        + "chunks={} indexed={} skipped={} failed={}",
                userId, normalizedCollection, dryRun, force, documentsScanned,
                scanned, indexed, skipped, failed);
        return finish(sourceType, userId, normalizedCollection, dryRun, force,
                scanned, indexed, skipped, failed, errors, true, start);
    }

    private VectorUpsertResult indexKnowledgeWithRetry(KnowledgeDocumentEntity document,
                                                       List<KnowledgeChunkEntity> chunks,
                                                       boolean force) {
        return withRetry(() -> knowledgeVectorService.indexWithResult(document, chunks, force),
                chunks.size());
    }

    // ========== Memory rebuild ==========

    /**
     * Rebuild vectors for all active memories of one user.
     */
    public VectorRebuildResult rebuildMemory(Long userId, boolean dryRun, boolean force) {
        long start = System.currentTimeMillis();
        String sourceType = VectorIndexSettings.SOURCE_TYPE_MEMORY;
        List<String> errors = new ArrayList<>();
        if (userId == null) {
            return finish(sourceType, userId, null, dryRun, force,
                    0, 0, 0, 0, List.of("userId is required"), false, start);
        }
        if (memoryMapper == null) {
            return finish(sourceType, userId, null, dryRun, force,
                    0, 0, 0, 0, List.of("memory mapper unavailable"), false, start);
        }
        if (!dryRun) {
            boolean available = memoryVectorService != null && memoryVectorService.isAvailable();
            if (!available) {
                log.warn("[VECTOR-REBUILD] memory rebuild skipped: vector store unavailable/disabled userId={}",
                        userId);
                return finish(sourceType, userId, null, dryRun, force,
                        0, 0, 0, 0, List.of("vector store unavailable/disabled"), false, start);
            }
        }
        List<MemoryEntity> active;
        try {
            active = memoryMapper.findActiveByUserIdOrderByPriority(userId);
        } catch (Exception e) {
            log.warn("[VECTOR-REBUILD] memory scan failed userId={} error={}", userId, message(e));
            return finish(sourceType, userId, null, dryRun, force,
                    0, 0, 0, 0, List.of("scan failed: " + safeError(e)), false, start);
        }
        if (active == null) {
            active = List.of();
        }
        int scanned = 0;
        int indexed = 0;
        int skipped = 0;
        int failed = 0;
        String userIdStr = String.valueOf(userId);
        for (MemoryEntity entity : active) {
            if (entity == null || entity.getId() == null || entity.getId().isBlank()) {
                continue;
            }
            MemoryEntry entry = entity.toEntry();
            if (entry.content() == null || entry.content().isBlank() || !entry.isActive()) {
                continue;
            }
            if (entry.scopeId() != null && !entry.scopeId().isBlank()
                    && !userIdStr.equals(entry.scopeId())) {
                continue;
            }
            scanned++;
            if (dryRun) {
                continue;
            }
            VectorUpsertResult result = withRetry(
                    () -> memoryVectorService.indexWithResult(userId, entry, force), 1);
            if (result == null) {
                failed++;
                addError(errors, "memory " + entry.id() + " vector upsert returned null");
            } else {
                indexed += result.indexed();
                skipped += result.skipped();
                failed += result.failed();
                for (String error : result.errors()) {
                    addError(errors, error);
                }
            }
        }
        log.info("[VECTOR-REBUILD] memory userId={} dryRun={} force={} scanned={} indexed={} skipped={} failed={}",
                userId, dryRun, force, scanned, indexed, skipped, failed);
        return finish(sourceType, userId, null, dryRun, force,
                scanned, indexed, skipped, failed, errors, true, start);
    }

    // ========== Retry / reporting ==========

    private VectorUpsertResult withRetry(Supplier<VectorUpsertResult> operation, int units) {
        int retries = properties == null ? 1 : VectorIndexSettings.retryCount(properties);
        long backoff = properties == null ? 200L : VectorIndexSettings.retryBackoffMs(properties);
        int attempts = retries + 1;
        VectorUpsertResult last = null;
        Exception lastError = null;
        for (int attempt = 1; attempt <= attempts; attempt++) {
            try {
                last = operation.get();
                lastError = null;
                if (last != null && (last.success() || last.indexed() > 0 || last.skipped() > 0)) {
                    return last;
                }
            } catch (Exception e) {
                lastError = e;
                last = VectorUpsertResult.failure(units, safeError(e));
            }
            if (attempt < attempts && backoff > 0) {
                try {
                    Thread.sleep(backoff);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        if (last == null) {
            return VectorUpsertResult.failure(units,
                    lastError != null ? safeError(lastError) : "vector upsert failed");
        }
        return last;
    }

    private VectorRebuildResult finish(String sourceType, Long userId, String collection,
                                       boolean dryRun, boolean force, int scanned, int indexed,
                                       int skipped, int failed, List<String> errors,
                                       boolean scanOk, long start) {
        long duration = Math.max(0L, System.currentTimeMillis() - start);
        boolean success = scanOk && failed == 0 && (dryRun || indexed + skipped > 0 || scanned == 0);
        String status = success ? "ok" : (dryRun ? "ok" : "degraded");
        log.info("[VECTOR-REBUILD] done sourceType={} userId={} success={} scanned={} indexed={} skipped={} "
                        + "failed={} dryRun={} force={} durationMs={}",
                sourceType, userId, success, scanned, indexed, skipped, failed, dryRun, force, duration);
        trace(sourceType, status, duration, scanned, indexed, skipped, failed, dryRun, force, errors);
        metrics(sourceType, status, indexed + skipped + failed, duration);
        return new VectorRebuildResult(success, sourceType, userId, collection, dryRun, force,
                scanned, indexed, skipped, failed, duration, errors);
    }

    private void trace(String sourceType, String status, long duration, int scanned,
                       int indexed, int skipped, int failed, boolean dryRun, boolean force,
                       List<String> errors) {
        if (traceRecorder == null) {
            return;
        }
        Map<String, Object> attrs = new LinkedHashMap<>();
        attrs.put("sourceType", sourceType);
        attrs.put("scanned", scanned);
        attrs.put("indexed", indexed);
        attrs.put("skipped", skipped);
        attrs.put("failed", failed);
        attrs.put("dryRun", dryRun);
        attrs.put("force", force);
        attrs.put("durationMs", duration);
        if (errors != null && !errors.isEmpty()) {
            attrs.put("errors", errors.size());
        }
        try {
            traceRecorder.record("vector_rebuild", sourceType, status, duration, attrs);
        } catch (Exception ignored) {
            // Trace failures must never affect rebuild results.
        }
    }

    private void metrics(String sourceType, String status, int count, long duration) {
        if (metrics != null) {
            try {
                metrics.recordRebuild(sourceType, status, Math.max(1, count), duration);
            } catch (Exception ignored) {
                // Metrics failures must never affect rebuild results.
            }
        }
    }

    private static void addError(List<String> errors, String error) {
        if (errors != null && errors.size() < MAX_ERRORS && error != null && !error.isBlank()) {
            String bounded = error.length() <= 500 ? error : error.substring(0, 500);
            if (!errors.contains(bounded)) {
                errors.add(bounded);
            }
        }
    }

    private static String message(Throwable t) {
        if (t == null) {
            return "unknown error";
        }
        String msg = t.getMessage();
        return msg != null ? msg : t.getClass().getSimpleName();
    }

    private static String safeError(Throwable t) {
        String message = message(t);
        return message.length() <= 300 ? message : message.substring(0, 300);
    }
}
