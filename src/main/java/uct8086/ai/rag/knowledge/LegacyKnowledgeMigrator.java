package uct8086.ai.rag.knowledge;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.observability.TraceRecorder;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import uct8086.ai.rag.model.KnowledgeIngestCommand;
import uct8086.ai.rag.model.KnowledgeIngestResult;
import uct8086.ai.rag.model.KnowledgeValidationException;
import uct8086.ai.rag.model.LegacyMigrationResult;
import uct8086.ai.rag.persistence.KnowledgeDocumentEntity;
import uct8086.ai.rag.persistence.KnowledgeRepository;

/**
 * One-shot (repeatable, idempotent) migration of historical knowledge vectors found in
 * the legacy {@code public.vector_store} table (rows without {@code type=memory} and
 * without the new {@code type=knowledge} marker) into the MySQL truth source and the
 * isolated {@code knowledge_chunk_vec} table.
 *
 * <p>Legacy rows are ingested as shared/owner-less documents (owner_user_id=NULL,
 * visibility=shared). Duplicate content already present as any active MySQL document
 * is not ingested again. On success (or duplicate), the legacy row is deleted from
 * {@code pgVectorStore}; migrated rows are never rolled back when deleting the legacy
 * row fails. Empty legacy rows are skipped (and cleaned up to avoid blocking later
 * batches).
 */
@Component
public class LegacyKnowledgeMigrator {

    private static final Logger log = LoggerFactory.getLogger(LegacyKnowledgeMigrator.class);

    public static final String STAGE = "knowledge_migrate_legacy";

    /** Legacy table scan: excludes memory and new knowledge rows, parameterized limit. */
    public static final String LEGACY_SELECT_SQL =
            "SELECT id::text AS id, content, metadata::text AS metadata "
                    + "FROM public.vector_store "
                    + "WHERE COALESCE(metadata->>'type','') NOT IN ('memory','knowledge') "
                    + "ORDER BY id LIMIT ?";

    public static final int DEFAULT_BATCH_SIZE = 100;
    public static final int MAX_LIMIT = 500;
    public static final int MAX_ERRORS = 20;

    private static final List<String> TITLE_KEYS = List.of("title", "name", "filename", "subject", "topic");
    private static final List<String> COLLECTION_KEYS = List.of("collection", "kb", "collection_name");
    private static final List<String> SOURCE_KEYS = List.of("source", "url");

    private final JdbcTemplate pgVectorJdbcTemplate;
    private final VectorStore pgVectorStore;
    private final KnowledgeIngestService ingestService;
    private final KnowledgeRepository repository;
    private final HarnessProperties properties;
    private final ObjectMapper objectMapper;

    @Autowired(required = false)
    private TraceRecorder traceRecorder;

    public LegacyKnowledgeMigrator(
            @Qualifier("pgVectorJdbcTemplate") JdbcTemplate pgVectorJdbcTemplate,
            @Qualifier("pgVectorStore") VectorStore pgVectorStore,
            KnowledgeIngestService ingestService,
            KnowledgeRepository repository,
            HarnessProperties properties,
            ObjectMapper objectMapper) {
        this.pgVectorJdbcTemplate = pgVectorJdbcTemplate;
        this.pgVectorStore = pgVectorStore;
        this.ingestService = ingestService;
        this.repository = repository;
        this.properties = properties;
        this.objectMapper = objectMapper;
    }

    /** One legacy row read from {@code public.vector_store}. */
    public record LegacyRow(String id, String content, String metadata) {
    }

    /**
     * Run one migration batch.
     *
     * @param requestedLimit optional limit (null = configured legacy-migration-batch-size);
     *                       must be >= 1, values above 500 are clamped to 500
     * @param dryRun         when true, only report what would be migrated (no writes/deletes)
     */
    public LegacyMigrationResult migrate(Integer requestedLimit, boolean dryRun) {
        long start = System.currentTimeMillis();
        int limit = resolveLimit(requestedLimit);
        if (pgVectorJdbcTemplate == null) {
            String err = "旧向量存储查询不可用";
            log.warn("[RAG-MIGRATE-LEGACY] {}", err);
            recordTrace(false, dryRun, 0, 0, 0, 0, 0, 0, err, start);
            return LegacyMigrationResult.failure(err);
        }

        List<LegacyRow> rows;
        try {
            rows = pgVectorJdbcTemplate.query(LEGACY_SELECT_SQL, new Object[]{limit},
                    (rs, rowNum) -> new LegacyRow(
                            rs.getString("id"),
                            rs.getString("content"),
                            rs.getString("metadata")));
        } catch (Exception e) {
            String err = "查询旧向量表失败: " + message(e);
            log.warn("[RAG-MIGRATE-LEGACY] {} (dryRun={}, limit={})", err, dryRun, limit);
            recordTrace(false, dryRun, 0, 0, 0, 0, 0, 0, err, start);
            return LegacyMigrationResult.failure(err);
        }
        if (rows == null) {
            rows = List.of();
        }

        int scanned = 0;
        int migrated = 0;
        int duplicate = 0;
        int skippedEmpty = 0;
        int failed = 0;
        int deletedLegacy = 0;
        List<LegacyMigrationResult.LegacyMigrationError> errors = new ArrayList<>();

        log.info("[RAG-MIGRATE-LEGACY] start dryRun={} limit={} rows={}", dryRun, limit, rows.size());
        for (LegacyRow row : rows) {
            if (row == null) {
                continue;
            }
            scanned++;
            String legacyId = row.id();
            String content = row.content();
            String normalized = content == null ? null : KnowledgeIngestService.normalizeContent(content);
            if (normalized == null || normalized.isEmpty()) {
                skippedEmpty++;
                log.info("[RAG-MIGRATE-LEGACY] skipped empty legacyId={}", legacyId);
                if (!dryRun && legacyId != null && !legacyId.isBlank()) {
                    if (deleteLegacyRow(legacyId, errors)) {
                        deletedLegacy++;
                    }
                }
                continue;
            }

            Map<String, Object> metadata = parseMetadata(row.metadata());
            String contentHash = KnowledgeIngestService.sha256(normalized);
            KnowledgeDocumentEntity existing = repository != null
                    ? repository.findActiveByContentHash(contentHash) : null;
            if (existing != null) {
                duplicate++;
                log.info("[RAG-MIGRATE-LEGACY] duplicate legacyId={} existingDocumentId={}",
                        legacyId, existing.getId());
                if (!dryRun && legacyId != null && !legacyId.isBlank()) {
                    if (deleteLegacyRow(legacyId, errors)) {
                        deletedLegacy++;
                    }
                }
                continue;
            }

            String title = resolveTitle(metadata, legacyId);
            if (dryRun) {
                migrated++;
                log.info("[RAG-MIGRATE-LEGACY] dryRun would migrate legacyId={} title='{}'", legacyId, title);
                continue;
            }

            try {
                KnowledgeIngestCommand command = new KnowledgeIngestCommand(
                        content,
                        title,
                        resolveCollection(metadata),
                        KnowledgeIngestService.VISIBILITY_SHARED,
                        metadata,
                        "legacy",
                        resolveSourceRef(metadata),
                        null);
                KnowledgeIngestResult result = ingestService.ingestLegacy(command);
                if (result != null && result.success()) {
                    migrated++;
                    log.info("[RAG-MIGRATE-LEGACY] migrated legacyId={} documentId={} chunks={}",
                            legacyId, result.documentId(), result.chunks());
                    if (legacyId == null || legacyId.isBlank()) {
                        addError(errors, legacyId, "旧行缺少 id，无法删除旧向量");
                    } else if (deleteLegacyRow(legacyId, errors)) {
                        deletedLegacy++;
                    }
                } else {
                    failed++;
                    String err = result != null && result.error() != null
                            ? result.error() : "知识摄取失败";
                    addError(errors, legacyId, err);
                    log.warn("[RAG-MIGRATE-LEGACY] ingest failed legacyId={} error={}", legacyId, err);
                }
            } catch (Exception e) {
                failed++;
                String err = message(e);
                addError(errors, legacyId, err);
                log.warn("[RAG-MIGRATE-LEGACY] migrate failed legacyId={}: {}", legacyId, err);
            }
        }

        LegacyMigrationResult result = LegacyMigrationResult.success(
                dryRun, scanned, migrated, duplicate, skippedEmpty, failed, deletedLegacy, errors);
        recordTrace(true, dryRun, scanned, migrated, duplicate, skippedEmpty, failed,
                deletedLegacy, null, start);
        log.info("[RAG-MIGRATE-LEGACY] done dryRun={} limit={} scanned={} migrated={} duplicate={} "
                        + "skippedEmpty={} failed={} deletedLegacy={} errors={} durationMs={}",
                dryRun, limit, scanned, migrated, duplicate, skippedEmpty, failed, deletedLegacy,
                errors.size(), Math.max(0, System.currentTimeMillis() - start));
        return result;
    }

    private int resolveLimit(Integer requestedLimit) {
        if (requestedLimit == null) {
            int configured = properties != null
                    ? properties.getRag().getLegacyMigrationBatchSize() : DEFAULT_BATCH_SIZE;
            if (configured <= 0) {
                configured = DEFAULT_BATCH_SIZE;
            }
            return Math.min(configured, MAX_LIMIT);
        }
        if (requestedLimit < 1) {
            throw new KnowledgeValidationException("limit 必须大于 0");
        }
        return Math.min(requestedLimit, MAX_LIMIT);
    }

    private boolean deleteLegacyRow(String legacyId,
                                    List<LegacyMigrationResult.LegacyMigrationError> errors) {
        if (pgVectorStore == null) {
            addError(errors, legacyId, "旧向量存储不可用，无法删除旧行");
            log.warn("[RAG-MIGRATE-LEGACY] legacy vector store unavailable, cannot delete legacyId={}", legacyId);
            return false;
        }
        try {
            pgVectorStore.delete(List.of(legacyId));
            return true;
        } catch (Exception e) {
            addError(errors, legacyId, "删除旧行失败: " + message(e));
            log.warn("[RAG-MIGRATE-LEGACY] failed to delete legacyId={}: {}", legacyId, message(e));
            return false;
        }
    }

    private static void addError(List<LegacyMigrationResult.LegacyMigrationError> errors,
                                 String legacyId, String error) {
        if (errors.size() >= MAX_ERRORS) {
            return;
        }
        errors.add(new LegacyMigrationResult.LegacyMigrationError(legacyId, error));
    }

    private Map<String, Object> parseMetadata(String metadataJson) {
        if (metadataJson == null || metadataJson.isBlank() || objectMapper == null) {
            return Map.of();
        }
        try {
            Map<String, Object> parsed = objectMapper.readValue(metadataJson,
                    new TypeReference<Map<String, Object>>() {});
            return parsed == null ? Map.of() : parsed;
        } catch (Exception e) {
            log.debug("[RAG-MIGRATE-LEGACY] invalid metadata JSON, treating as empty: {}", e.getMessage());
            return Map.of();
        }
    }

    private static String resolveTitle(Map<String, Object> metadata, String legacyId) {
        String title = firstNonBlankString(metadata, TITLE_KEYS);
        if (title != null) {
            return title;
        }
        String suffix = legacyId == null ? "unknown"
                : (legacyId.length() <= 8 ? legacyId : legacyId.substring(0, 8));
        return "历史知识文档 " + suffix;
    }

    private static String resolveCollection(Map<String, Object> metadata) {
        return firstNonBlankString(metadata, COLLECTION_KEYS);
    }

    private static String resolveSourceRef(Map<String, Object> metadata) {
        String sourceRef = firstNonBlankString(metadata, SOURCE_KEYS);
        if (sourceRef == null) {
            return null;
        }
        return sourceRef.length() <= 512 ? sourceRef : sourceRef.substring(0, 512);
    }

    private static String firstNonBlankString(Map<String, Object> metadata, List<String> keys) {
        if (metadata == null || metadata.isEmpty()) {
            return null;
        }
        for (String key : keys) {
            Object value = metadata.get(key);
            if (value instanceof String s && !s.isBlank()) {
                return s.trim();
            }
        }
        return null;
    }

    private void recordTrace(boolean ok, boolean dryRun, int scanned, int migrated, int duplicate,
                             int skippedEmpty, int failed, int deletedLegacy, String error,
                             long start) {
        if (traceRecorder == null) {
            return;
        }
        long duration = Math.max(0, System.currentTimeMillis() - start);
        Map<String, Object> attrs = new LinkedHashMap<>();
        attrs.put("scanned", scanned);
        attrs.put("migrated", migrated);
        attrs.put("duplicate", duplicate);
        attrs.put("skippedEmpty", skippedEmpty);
        attrs.put("failed", failed);
        attrs.put("deletedLegacy", deletedLegacy);
        attrs.put("dryRun", dryRun);
        attrs.put("durationMs", duration);
        String status = !ok ? "error" : "ok";
        attrs.put("status", status);
        if (error != null) {
            attrs.put("error", error);
        }
        traceRecorder.record(STAGE, "migrate", status, duration, attrs);
    }

    private static String message(Throwable t) {
        if (t == null) {
            return "unknown error";
        }
        return t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
    }
}
