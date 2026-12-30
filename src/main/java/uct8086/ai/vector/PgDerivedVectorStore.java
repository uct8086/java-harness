package uct8086.ai.vector;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.Filter;
import org.springframework.jdbc.core.JdbcTemplate;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.observability.TraceRecorder;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Derived PostgreSQL + pgvector index ({@code harness_vector_index} by default).
 *
 * <p>MySQL remains the single source of truth. This store only persists derived
 * embedding vectors plus index/filter columns ({@code source_type=knowledge_chunk|memory},
 * {@code source_id}, tenant/scope/collection/status fields, {@code embedding_model},
 * {@code dimensions}, {@code content_hash}, {@code version}, a small JSONB metadata
 * snapshot and timestamps). Document text is <b>never</b> stored in PostgreSQL: it is
 * sent to the embedding provider at write time and results are hydrated from MySQL.
 *
 * <p>Write path is idempotent: unchanged rows (same content hash, model and dimensions,
 * unless forced) are skipped without re-embedding; rows are upserted by the unique
 * {@code (source_type, source_id)} key. All public operations fail open: search returns
 * an empty list and add/delete throw a controlled exception that callers catch, after
 * logging and recording metrics/trace. No content, query text, secret or embedding
 * values are ever logged.
 */
public class PgDerivedVectorStore implements VectorStore, FilteredVectorStore, VectorStoreControl {

    private static final Logger log = LoggerFactory.getLogger(PgDerivedVectorStore.class);

    private static final int MAX_ERRORS = 20;
    private static final long SCHEMA_RETRY_BACKOFF_MS = 30_000L;
    private static final int MAX_HNSW_DIMENSIONS = 2000;

    private final JdbcTemplate jdbcTemplate;
    private final EmbeddingModel embeddingModel;
    private final VectorIndexMetrics metrics;
    private final TraceRecorder traceRecorder;
    private final ObjectMapper objectMapper;

    private final boolean enabled;
    private final boolean embeddingEnabled;
    private final String schema;
    private final String table;
    private final String fullTable;
    private final int dimensions;
    private final String embeddingModelName;
    private final int defaultTopK;
    private final double defaultThreshold;
    private final boolean autoCreateSchema;

    private final Object schemaLock = new Object();
    private volatile boolean schemaReady = false;
    private volatile long lastSchemaFailureAt = 0L;

    public PgDerivedVectorStore(JdbcTemplate jdbcTemplate,
                                HarnessProperties properties,
                                EmbeddingModel embeddingModel,
                                VectorIndexMetrics metrics,
                                TraceRecorder traceRecorder) {
        this(jdbcTemplate, properties, embeddingModel, metrics, traceRecorder, new ObjectMapper());
    }

    public PgDerivedVectorStore(JdbcTemplate jdbcTemplate,
                                HarnessProperties properties,
                                EmbeddingModel embeddingModel,
                                VectorIndexMetrics metrics,
                                TraceRecorder traceRecorder,
                                ObjectMapper objectMapper) {
        this.jdbcTemplate = jdbcTemplate;
        this.embeddingModel = embeddingModel;
        this.metrics = metrics;
        this.traceRecorder = traceRecorder;
        this.objectMapper = objectMapper == null ? new ObjectMapper() : objectMapper;
        this.enabled = VectorIndexSettings.enabled(properties);
        this.embeddingEnabled = VectorIndexSettings.embeddingEnabled(properties);
        this.schema = VectorIndexSettings.schema(properties);
        this.table = VectorIndexSettings.table(properties);
        this.fullTable = this.schema + "." + this.table;
        this.dimensions = VectorIndexSettings.dimensions(properties);
        this.embeddingModelName = VectorIndexSettings.embeddingModel(properties);
        this.defaultTopK = VectorIndexSettings.defaultTopK(properties);
        this.defaultThreshold = VectorIndexSettings.similarityThreshold(properties);
        this.autoCreateSchema = VectorIndexSettings.autoCreateSchema(properties);
    }

    // ========== Lifecycle ==========

    @Override
    public boolean isEnabled() {
        return enabled;
    }

    @Override
    public boolean isAvailable() {
        return enabled && embeddingEnabled && embeddingModel != null && jdbcTemplate != null;
    }

    @Override
    public boolean isSchemaReady() {
        return schemaReady;
    }

    public String getTable() {
        return fullTable;
    }

    public int getDimensions() {
        return dimensions;
    }

    public String getEmbeddingModelName() {
        return embeddingModelName;
    }

    /**
     * Lazily and idempotently create the pgvector extension/table/indexes. Connection and
     * DDL failures are logged and retried later with a cooldown; the app never fails to start.
     */
    boolean ensureSchema() {
        if (!enabled || jdbcTemplate == null) {
            return false;
        }
        if (schemaReady) {
            return true;
        }
        long now = System.currentTimeMillis();
        if (lastSchemaFailureAt > 0 && now - lastSchemaFailureAt < SCHEMA_RETRY_BACKOFF_MS) {
            return false;
        }
        synchronized (schemaLock) {
            if (schemaReady) {
                return true;
            }
            now = System.currentTimeMillis();
            if (lastSchemaFailureAt > 0 && now - lastSchemaFailureAt < SCHEMA_RETRY_BACKOFF_MS) {
                return false;
            }
            if (!autoCreateSchema) {
                schemaReady = true;
                return true;
            }
            try {
                jdbcTemplate.execute("CREATE EXTENSION IF NOT EXISTS vector");
                jdbcTemplate.execute(buildCreateTableSql());
                for (String ddl : buildIndexSql()) {
                    try {
                        jdbcTemplate.execute(ddl);
                    } catch (Exception indexError) {
                        log.warn("[VECTOR-INDEX] index creation skipped table={} error={}",
                                fullTable, message(indexError));
                    }
                }
                schemaReady = true;
                lastSchemaFailureAt = 0L;
                log.info("[VECTOR-INDEX] schema ready table={} dimensions={} embeddingModel={}",
                        fullTable, dimensions, embeddingModelName);
                return true;
            } catch (Exception e) {
                lastSchemaFailureAt = System.currentTimeMillis();
                log.warn("[VECTOR-INDEX] schema init failed table={} (degraded, fail-open): {}",
                        fullTable, message(e));
                recordFallback("schema_init", "schema_error");
                trace("schema_init", "degraded", 0L, Map.of("table", fullTable, "error", safeError(e)));
                return false;
            }
        }
    }

    String buildCreateTableSql() {
        String uniqueName = VectorIndexSettings.nameFor(table, "uq_", "source");
        return "CREATE TABLE IF NOT EXISTS " + fullTable + " ("
                + "id BIGSERIAL PRIMARY KEY, "
                + "source_type VARCHAR(32) NOT NULL, "
                + "source_id VARCHAR(128) NOT NULL, "
                + "document_id VARCHAR(128), "
                + "memory_id VARCHAR(128), "
                + "user_id BIGINT, "
                + "visibility VARCHAR(16), "
                + "collection VARCHAR(128), "
                + "status VARCHAR(16) NOT NULL DEFAULT 'active', "
                + "scope_type VARCHAR(16), "
                + "scope_id VARCHAR(128), "
                + "category VARCHAR(64), "
                + "kind VARCHAR(16), "
                + "embedding_model VARCHAR(128) NOT NULL, "
                + "dimensions INTEGER NOT NULL, "
                + "content_hash VARCHAR(64), "
                + "version INTEGER, "
                + "metadata JSONB NOT NULL DEFAULT '{}'::jsonb, "
                + "embedding vector(" + dimensions + ") NOT NULL, "
                + "created_at TIMESTAMPTZ NOT NULL DEFAULT now(), "
                + "updated_at TIMESTAMPTZ NOT NULL DEFAULT now(), "
                + "CONSTRAINT " + uniqueName + " UNIQUE (source_type, source_id))";
    }

    List<String> buildIndexSql() {
        List<String> statements = new ArrayList<>();
        statements.add("CREATE INDEX IF NOT EXISTS "
                + VectorIndexSettings.nameFor(table, "idx_", "filter")
                + " ON " + fullTable
                + " (source_type, embedding_model, dimensions, status, user_id, collection, document_id)");
        if (dimensions > 0 && dimensions <= MAX_HNSW_DIMENSIONS) {
            statements.add("CREATE INDEX IF NOT EXISTS "
                    + VectorIndexSettings.nameFor(table, "idx_", "embedding_hnsw")
                    + " ON " + fullTable + " USING hnsw (embedding vector_cosine_ops)");
        } else {
            log.warn("[VECTOR-INDEX] HNSW index skipped for dimensions={} (supported <= {})",
                    dimensions, MAX_HNSW_DIMENSIONS);
        }
        return statements;
    }

    // ========== Write ==========

    /**
     * Upsert documents idempotently. Documents unchanged since the last write
     * (same content hash, embedding model and dimensions) are skipped without calling
     * the embedding provider unless {@code force} is true.
     */
    public VectorUpsertResult upsert(List<Document> documents, boolean force) {
        long start = System.currentTimeMillis();
        if (documents == null || documents.isEmpty()) {
            return VectorUpsertResult.ok(0, 0);
        }
        if (!enabled) {
            log.warn("[VECTOR-INDEX] vector index disabled; {} document(s) not indexed", documents.size());
            recordFallback("index", "disabled");
            return VectorUpsertResult.failure(documents.size(), "disabled");
        }
        if (embeddingModel == null || !embeddingEnabled) {
            log.warn("[VECTOR-INDEX] embedding provider unavailable/disabled; {} document(s) not indexed",
                    documents.size());
            recordFallback("index", "embedding_unavailable");
            return VectorUpsertResult.failure(documents.size(), "embedding_unavailable");
        }
        if (!ensureSchema()) {
            recordFallback("index", "schema_unavailable");
            return VectorUpsertResult.failure(documents.size(), "schema_unavailable");
        }

        List<PreparedDoc> prepared = new ArrayList<>();
        int failed = 0;
        List<String> errors = new ArrayList<>();
        for (Document document : documents) {
            if (document == null || document.getId() == null || document.getId().isBlank()) {
                failed++;
                addError(errors, "document missing id");
                continue;
            }
            String sourceType = resolveSourceType(document);
            if (sourceType == null) {
                failed++;
                addError(errors, "document " + document.getId() + " has unsupported source type");
                continue;
            }
            String text = document.getText();
            if (text == null || text.isBlank()) {
                failed++;
                addError(errors, "document " + document.getId() + " has empty content");
                continue;
            }
            Map<String, Object> metadata = sanitizeMetadata(document.getMetadata());
            String contentHash = firstNonBlank(str(metadata, "contentHash"), sha256(text));
            prepared.add(new PreparedDoc(document.getId().trim(), sourceType, text, metadata, contentHash));
        }
        if (prepared.isEmpty()) {
            long duration = Math.max(0L, System.currentTimeMillis() - start);
            metricsIndex(failed, 0, failed, duration);
            return new VectorUpsertResult(0, 0, failed, errors);
        }

        Map<String, ExistingRow> existing;
        try {
            existing = loadExisting(prepared);
        } catch (Exception e) {
            log.warn("[VECTOR-INDEX] failed to read existing vectors table={} error={}",
                    fullTable, message(e));
            recordFallback("index", classifyDbError(e));
            trace("upsert", "degraded", System.currentTimeMillis() - start,
                    Map.of("table", fullTable, "error", safeError(e)));
            metricsIndex(failed, 0, failed + prepared.size(), Math.max(0L, System.currentTimeMillis() - start));
            return new VectorUpsertResult(0, 0, failed + prepared.size(), errors);
        }

        int indexed = 0;
        int skipped = 0;
        String sql = buildUpsertSql();
        for (PreparedDoc doc : prepared) {
            ExistingRow row = existing.get(existingKey(doc.sourceType, doc.sourceId));
            boolean unchanged = !force && row != null
                    && Objects.equals(row.contentHash, doc.contentHash)
                    && Objects.equals(row.embeddingModel, embeddingModelName)
                    && row.dimensions == dimensions;
            if (unchanged) {
                skipped++;
                continue;
            }
            float[] vector;
            try {
                vector = embeddingModel.embed(doc.text);
            } catch (Exception e) {
                failed++;
                addError(errors, "embed failed for " + doc.sourceId + ": " + safeError(e));
                log.warn("[VECTOR-INDEX] embedding failed sourceType={} sourceId={} error={}",
                        doc.sourceType, doc.sourceId, message(e));
                recordFallback("index", "embedding_error");
                continue;
            }
            if (vector == null || vector.length == 0) {
                failed++;
                addError(errors, "empty embedding for " + doc.sourceId);
                recordFallback("index", "embedding_empty");
                continue;
            }
            if (vector.length != dimensions) {
                failed++;
                addError(errors, "dimension mismatch for " + doc.sourceId
                        + " (expected " + dimensions + ", got " + vector.length + ")");
                log.warn("[VECTOR-INDEX] dimension mismatch sourceType={} sourceId={} expected={} actual={}",
                        doc.sourceType, doc.sourceId, dimensions, vector.length);
                recordFallback("index", "dimension_mismatch");
                continue;
            }
            String vectorLiteral;
            try {
                vectorLiteral = toVectorLiteral(vector);
            } catch (IllegalArgumentException e) {
                failed++;
                addError(errors, "invalid embedding for " + doc.sourceId + ": " + e.getMessage());
                recordFallback("index", "embedding_invalid");
                continue;
            }
            try {
                Map<String, Object> metadata = doc.metadata;
                Object[] args = new Object[]{
                        doc.sourceType,
                        doc.sourceId,
                        str(metadata, "documentId"),
                        str(metadata, "memoryId"),
                        parseLong(firstPresent(metadata, "ownerUserId", "userId")),
                        str(metadata, "visibility"),
                        str(metadata, "collection"),
                        firstNonBlank(str(metadata, "status"), "active"),
                        str(metadata, "scopeType"),
                        str(metadata, "scopeId"),
                        str(metadata, "category"),
                        str(metadata, "kind"),
                        embeddingModelName,
                        dimensions,
                        doc.contentHash,
                        parseInt(metadata.get("version")),
                        writeMetadata(metadata),
                        vectorLiteral
                };
                jdbcTemplate.update(sql, args);
                indexed++;
            } catch (Exception e) {
                failed++;
                addError(errors, "upsert failed for " + doc.sourceId + ": " + safeError(e));
                log.warn("[VECTOR-INDEX] upsert failed sourceType={} sourceId={} table={} error={}",
                        doc.sourceType, doc.sourceId, fullTable, message(e));
                recordFallback("index", classifyDbError(e));
                trace("upsert", "degraded", System.currentTimeMillis() - start,
                        Map.of("table", fullTable, "error", safeError(e)));
            }
        }
        long duration = Math.max(0L, System.currentTimeMillis() - start);
        metricsIndex(indexed, skipped, failed, duration);
        if (indexed > 0 || skipped > 0 || failed > 0) {
            log.info("[VECTOR-INDEX] upsert done table={} indexed={} skipped={} failed={} force={} durationMs={}",
                    fullTable, indexed, skipped, failed, force, duration);
        }
        return new VectorUpsertResult(indexed, skipped, failed, errors);
    }

    private String buildUpsertSql() {
        return "INSERT INTO " + fullTable + " ("
                + "source_type, source_id, document_id, memory_id, user_id, visibility, collection, "
                + "status, scope_type, scope_id, category, kind, embedding_model, dimensions, "
                + "content_hash, version, metadata, embedding, created_at, updated_at) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, CAST(? AS jsonb), CAST(? AS vector), now(), now()) "
                + "ON CONFLICT (source_type, source_id) DO UPDATE SET "
                + "document_id = EXCLUDED.document_id, memory_id = EXCLUDED.memory_id, "
                + "user_id = EXCLUDED.user_id, visibility = EXCLUDED.visibility, "
                + "collection = EXCLUDED.collection, status = EXCLUDED.status, "
                + "scope_type = EXCLUDED.scope_type, scope_id = EXCLUDED.scope_id, "
                + "category = EXCLUDED.category, kind = EXCLUDED.kind, "
                + "embedding_model = EXCLUDED.embedding_model, dimensions = EXCLUDED.dimensions, "
                + "content_hash = EXCLUDED.content_hash, version = EXCLUDED.version, "
                + "metadata = EXCLUDED.metadata, embedding = EXCLUDED.embedding, updated_at = now()";
    }

    @Override
    public void add(List<Document> documents) {
        if (documents == null || documents.isEmpty()) {
            return;
        }
        if (!enabled) {
            recordFallback("index", "disabled");
            throw new IllegalStateException("Vector index disabled");
        }
        VectorUpsertResult result = upsert(documents, false);
        if (!result.success()) {
            throw new IllegalStateException("Vector index upsert failed for "
                    + result.failed() + " document(s)");
        }
    }

    @Override
    public void delete(List<String> ids) {
        long start = System.currentTimeMillis();
        if (ids == null || ids.isEmpty()) {
            return;
        }
        if (!enabled) {
            recordFallback("delete", "disabled");
            throw new IllegalStateException("Vector index disabled");
        }
        Set<String> unique = new LinkedHashSet<>();
        for (String id : ids) {
            if (id != null && !id.isBlank()) {
                unique.add(id.trim());
            }
        }
        if (unique.isEmpty()) {
            return;
        }
        if (!ensureSchema()) {
            recordFallback("delete", "schema_unavailable");
            throw new IllegalStateException("Vector index schema unavailable");
        }
        try {
            String placeholders = String.join(", ", Collections.nCopies(unique.size(), "?"));
            String sql = "DELETE FROM " + fullTable + " WHERE source_id IN (" + placeholders + ")";
            jdbcTemplate.update(sql, unique.toArray());
            metricsDelete("mixed", "ok", unique.size());
            log.info("[VECTOR-INDEX] delete done table={} requested={} durationMs={}",
                    fullTable, unique.size(), Math.max(0L, System.currentTimeMillis() - start));
        } catch (Exception e) {
            recordFallback("delete", classifyDbError(e));
            metricsDelete("mixed", "failed", unique.size());
            trace("delete", "degraded", System.currentTimeMillis() - start,
                    Map.of("table", fullTable, "error", safeError(e)));
            log.warn("[VECTOR-INDEX] delete failed table={} count={} error={}",
                    fullTable, unique.size(), message(e));
            throw new IllegalStateException("Vector index delete failed: " + safeError(e));
        }
    }

    @Override
    public void delete(Filter.Expression expression) {
        log.warn("[VECTOR-INDEX] filter-expression delete is not supported by derived vector store");
        throw new UnsupportedOperationException("delete(Filter.Expression) is not supported");
    }

    // ========== Read ==========

    @Override
    public List<Document> similaritySearch(SearchRequest request) {
        return similaritySearch(request, null);
    }

    @Override
    public List<Document> similaritySearch(SearchRequest request, VectorQueryFilter filter) {
        long start = System.currentTimeMillis();
        if (!enabled) {
            recordFallback("search", "disabled");
            return List.of();
        }
        if (request == null || request.getQuery() == null || request.getQuery().isBlank()
                || request.getTopK() <= 0) {
            return List.of();
        }
        if (embeddingModel == null || !embeddingEnabled) {
            log.warn("[VECTOR-INDEX] embedding provider unavailable/disabled; vector search skipped");
            recordFallback("search", "embedding_unavailable");
            metricsSearch(sourceTypeOf(filter), "degraded", System.currentTimeMillis() - start);
            return List.of();
        }
        if (!ensureSchema()) {
            recordFallback("search", "schema_unavailable");
            metricsSearch(sourceTypeOf(filter), "degraded", System.currentTimeMillis() - start);
            return List.of();
        }
        float[] queryVector;
        try {
            queryVector = embeddingModel.embed(request.getQuery());
        } catch (Exception e) {
            log.warn("[VECTOR-INDEX] query embedding failed table={} error={}", fullTable, message(e));
            recordFallback("search", "embedding_error");
            trace("search", "degraded", System.currentTimeMillis() - start,
                    Map.of("table", fullTable, "error", safeError(e)));
            metricsSearch(sourceTypeOf(filter), "degraded", System.currentTimeMillis() - start);
            return List.of();
        }
        if (queryVector == null || queryVector.length != dimensions) {
            log.warn("[VECTOR-INDEX] query embedding dimension mismatch table={} expected={} actual={}",
                    fullTable, dimensions, queryVector == null ? 0 : queryVector.length);
            recordFallback("search", "dimension_mismatch");
            metricsSearch(sourceTypeOf(filter), "degraded", System.currentTimeMillis() - start);
            return List.of();
        }
        String vectorLiteral;
        try {
            vectorLiteral = toVectorLiteral(queryVector);
        } catch (IllegalArgumentException e) {
            log.warn("[VECTOR-INDEX] invalid query embedding table={} error={}", fullTable, e.getMessage());
            recordFallback("search", "embedding_invalid");
            metricsSearch(sourceTypeOf(filter), "degraded", System.currentTimeMillis() - start);
            return List.of();
        }

        int topK = request.getTopK() > 0 ? request.getTopK() : defaultTopK;
        double threshold = Double.isNaN(request.getSimilarityThreshold())
                ? defaultThreshold : request.getSimilarityThreshold();
        threshold = Math.max(0.0, Math.min(1.0, threshold));

        StringBuilder sql = new StringBuilder();
        sql.append("SELECT source_type, source_id, document_id, memory_id, metadata::text AS metadata, ")
                .append("1 - (embedding <=> CAST(? AS vector)) AS score FROM ")
                .append(fullTable)
                .append(" WHERE embedding_model = ? AND dimensions = ? ")
                .append("AND (1 - (embedding <=> CAST(? AS vector))) >= ?");
        List<Object> args = new ArrayList<>();
        args.add(vectorLiteral);
        args.add(embeddingModelName);
        args.add(dimensions);
        args.add(vectorLiteral);
        args.add(threshold);

        appendFilter(sql, args, filter);

        sql.append(" ORDER BY embedding <=> CAST(? AS vector) LIMIT ?");
        args.add(vectorLiteral);
        args.add(topK);

        try {
            List<Document> results = jdbcTemplate.query(sql.toString(), args.toArray(),
                    (rs, rowNum) -> {
                        String sourceType = rs.getString("source_type");
                        String sourceId = rs.getString("source_id");
                        Map<String, Object> metadata = parseMetadata(rs.getString("metadata"));
                        if (metadata.get("type") == null) {
                            metadata.put("type", sourceTypeToDocumentType(sourceType));
                        }
                        metadata.putIfAbsent("sourceType", sourceType);
                        if (VectorIndexSettings.SOURCE_TYPE_KNOWLEDGE.equals(sourceType)) {
                            metadata.putIfAbsent("chunkId", sourceId);
                            String documentId = rs.getString("document_id");
                            if (documentId != null) {
                                metadata.putIfAbsent("documentId", documentId);
                            }
                        } else if (VectorIndexSettings.SOURCE_TYPE_MEMORY.equals(sourceType)) {
                            metadata.putIfAbsent("memoryId", sourceId);
                        }
                        double score = rs.getDouble("score");
                        if (rs.wasNull() || Double.isNaN(score)) {
                            score = 0.0;
                        }
                        return Document.builder()
                                .id(sourceId)
                                .text("")
                                .metadata(metadata)
                                .score(score)
                                .build();
                    });
            List<Document> safe = results == null ? List.of() : results;
            long duration = Math.max(0L, System.currentTimeMillis() - start);
            metricsSearch(sourceTypeOf(filter), safe.isEmpty() ? "empty" : "ok", duration);
            return safe;
        } catch (Exception e) {
            log.warn("[VECTOR-INDEX] similarity search failed table={} error={}", fullTable, message(e));
            recordFallback("search", classifyDbError(e));
            trace("search", "degraded", System.currentTimeMillis() - start,
                    Map.of("table", fullTable, "error", safeError(e)));
            metricsSearch(sourceTypeOf(filter), "degraded", System.currentTimeMillis() - start);
            return List.of();
        }
    }

    private void appendFilter(StringBuilder sql, List<Object> args, VectorQueryFilter filter) {
        if (filter == null) {
            return;
        }
        String sourceType = filter.sourceType();
        if (sourceType != null && !sourceType.isBlank()) {
            sql.append(" AND source_type = ?");
            args.add(sourceType);
        }
        if (filter.status() != null && !filter.status().isBlank()) {
            sql.append(" AND status = ?");
            args.add(filter.status());
        }
        if (VectorIndexSettings.SOURCE_TYPE_KNOWLEDGE.equals(sourceType)) {
            if (filter.userId() != null) {
                sql.append(" AND (visibility = 'shared' OR user_id = ?)");
                args.add(filter.userId());
            }
            if (filter.collection() != null && !filter.collection().isBlank()) {
                sql.append(" AND collection = ?");
                args.add(filter.collection());
            }
            if (filter.documentId() != null && !filter.documentId().isBlank()) {
                sql.append(" AND document_id = ?");
                args.add(filter.documentId());
            }
        } else if (VectorIndexSettings.SOURCE_TYPE_MEMORY.equals(sourceType)) {
            if (filter.userId() != null) {
                sql.append(" AND user_id = ?");
                args.add(filter.userId());
            }
            if (filter.scopeType() != null && !filter.scopeType().isBlank()) {
                sql.append(" AND (scope_type IS NULL OR scope_type = ?)");
                args.add(filter.scopeType());
            }
            if (filter.scopeId() != null && !filter.scopeId().isBlank()) {
                sql.append(" AND (scope_id IS NULL OR scope_id = ?)");
                args.add(filter.scopeId());
            }
        } else {
            if (filter.userId() != null) {
                sql.append(" AND user_id = ?");
                args.add(filter.userId());
            }
            if (filter.collection() != null && !filter.collection().isBlank()) {
                sql.append(" AND collection = ?");
                args.add(filter.collection());
            }
            if (filter.documentId() != null && !filter.documentId().isBlank()) {
                sql.append(" AND document_id = ?");
                args.add(filter.documentId());
            }
        }
    }

    // ========== Existing-row lookup ==========

    private Map<String, ExistingRow> loadExisting(List<PreparedDoc> docs) {
        Set<String> ids = new LinkedHashSet<>();
        for (PreparedDoc doc : docs) {
            ids.add(doc.sourceId);
        }
        String placeholders = String.join(", ", Collections.nCopies(ids.size(), "?"));
        String sql = "SELECT source_type, source_id, content_hash, embedding_model, dimensions FROM "
                + fullTable + " WHERE source_id IN (" + placeholders + ")";
        List<ExistingRow> rows = jdbcTemplate.query(sql, ids.toArray(),
                (rs, rowNum) -> new ExistingRow(
                        rs.getString("source_type"),
                        rs.getString("source_id"),
                        rs.getString("content_hash"),
                        rs.getString("embedding_model"),
                        rs.getInt("dimensions")));
        Map<String, ExistingRow> byKey = new HashMap<>();
        if (rows != null) {
            for (ExistingRow row : rows) {
                if (row != null && row.sourceId != null) {
                    byKey.put(existingKey(row.sourceType, row.sourceId), row);
                }
            }
        }
        return byKey;
    }

    private static String existingKey(String sourceType, String sourceId) {
        return sourceType + "\u0000" + sourceId;
    }

    // ========== Helpers ==========

    private static String resolveSourceType(Document document) {
        Map<String, Object> metadata = document.getMetadata() == null ? Map.of() : document.getMetadata();
        String type = str(metadata, "type");
        if ("knowledge".equalsIgnoreCase(type) || VectorIndexSettings.SOURCE_TYPE_KNOWLEDGE.equalsIgnoreCase(type)) {
            return VectorIndexSettings.SOURCE_TYPE_KNOWLEDGE;
        }
        if ("memory".equalsIgnoreCase(type) || VectorIndexSettings.SOURCE_TYPE_MEMORY.equalsIgnoreCase(type)) {
            return VectorIndexSettings.SOURCE_TYPE_MEMORY;
        }
        if (metadata.get("memoryId") != null) {
            return VectorIndexSettings.SOURCE_TYPE_MEMORY;
        }
        if (metadata.get("chunkId") != null || metadata.get("documentId") != null) {
            return VectorIndexSettings.SOURCE_TYPE_KNOWLEDGE;
        }
        return null;
    }

    private static String sourceTypeToDocumentType(String sourceType) {
        if (VectorIndexSettings.SOURCE_TYPE_KNOWLEDGE.equals(sourceType)) {
            return "knowledge";
        }
        if (VectorIndexSettings.SOURCE_TYPE_MEMORY.equals(sourceType)) {
            return "memory";
        }
        return sourceType;
    }

    private static String sourceTypeOf(VectorQueryFilter filter) {
        return filter == null || filter.sourceType() == null ? "mixed" : filter.sourceType();
    }

    private static Map<String, Object> sanitizeMetadata(Map<String, Object> raw) {
        Map<String, Object> safe = new LinkedHashMap<>();
        if (raw == null || raw.isEmpty()) {
            return safe;
        }
        for (Map.Entry<String, Object> entry : raw.entrySet()) {
            String key = entry.getKey();
            if (key == null || key.isBlank()
                    || "content".equalsIgnoreCase(key) || "text".equalsIgnoreCase(key)
                    || "embedding".equalsIgnoreCase(key)) {
                continue;
            }
            Object value = entry.getValue();
            if (value == null) {
                continue;
            }
            safe.put(key, value);
        }
        return safe;
    }

    private String writeMetadata(Map<String, Object> metadata) {
        try {
            return objectMapper.writeValueAsString(metadata == null ? Map.of() : metadata);
        } catch (Exception e) {
            return "{}";
        }
    }

    private Map<String, Object> parseMetadata(String json) {
        if (json == null || json.isBlank()) {
            return new LinkedHashMap<>();
        }
        try {
            Map<String, Object> parsed = objectMapper.readValue(json,
                    new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {});
            return parsed == null ? new LinkedHashMap<>() : new LinkedHashMap<>(parsed);
        } catch (Exception e) {
            return new LinkedHashMap<>();
        }
    }

    private static String str(Map<String, Object> metadata, String key) {
        if (metadata == null) {
            return null;
        }
        Object value = metadata.get(key);
        if (value == null) {
            return null;
        }
        String text = String.valueOf(value).trim();
        return text.isEmpty() ? null : text;
    }

    private static Object firstPresent(Map<String, Object> metadata, String... keys) {
        if (metadata == null) {
            return null;
        }
        for (String key : keys) {
            Object value = metadata.get(key);
            if (value != null && !String.valueOf(value).isBlank()) {
                return value;
            }
        }
        return null;
    }

    private static Long parseLong(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Number number) {
            return number.longValue();
        }
        try {
            return Long.parseLong(String.valueOf(value).trim());
        } catch (Exception e) {
            return null;
        }
    }

    private static Integer parseInt(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Number number) {
            return number.intValue();
        }
        try {
            return Integer.parseInt(String.valueOf(value).trim());
        } catch (Exception e) {
            return null;
        }
    }

    private static String firstNonBlank(String first, String second) {
        if (first != null && !first.isBlank()) {
            return first;
        }
        if (second != null && !second.isBlank()) {
            return second;
        }
        return null;
    }

    static String toVectorLiteral(float[] vector) {
        StringBuilder sb = new StringBuilder(vector.length * 10 + 2);
        sb.append('[');
        for (int i = 0; i < vector.length; i++) {
            float v = vector[i];
            if (Float.isNaN(v) || Float.isInfinite(v)) {
                throw new IllegalArgumentException("non-finite embedding value");
            }
            if (i > 0) {
                sb.append(',');
            }
            sb.append(Float.toString(v));
        }
        sb.append(']');
        return sb.toString();
    }

    static String sha256(String text) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                hex.append(Character.forDigit((b >> 4) & 0xF, 16));
                hex.append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static void addError(List<String> errors, String error) {
        if (errors.size() < MAX_ERRORS && error != null) {
            errors.add(error.length() <= 500 ? error : error.substring(0, 500));
        }
    }

    private void metricsIndex(int indexed, int skipped, int failed, long duration) {
        if (metrics != null) {
            metrics.recordIndex("mixed", indexed, skipped, failed, duration);
        }
    }

    private void metricsSearch(String sourceType, String result, long duration) {
        if (metrics != null) {
            metrics.recordSearch(sourceType, result, duration);
        }
    }

    private void metricsDelete(String sourceType, String result, int count) {
        if (metrics != null) {
            metrics.recordDelete(sourceType, result, count);
        }
    }

    private void recordFallback(String operation, String reason) {
        if (metrics != null) {
            metrics.recordFallback(operation, reason);
        }
    }

    private void trace(String name, String status, long duration, Map<String, Object> attrs) {
        if (traceRecorder == null) {
            return;
        }
        try {
            traceRecorder.record("vector_index", name, status, Math.max(0L, duration),
                    attrs == null ? new LinkedHashMap<>() : new LinkedHashMap<>(attrs));
        } catch (Exception ignored) {
            // Trace failures must never affect the vector index path.
        }
    }

    private static String classifyDbError(Throwable error) {
        String message = error == null ? null : error.getMessage();
        if (message != null) {
            String lower = message.toLowerCase(Locale.ROOT);
            if (lower.contains("does not exist") || lower.contains("relation") && lower.contains("not exist")) {
                return "table_missing";
            }
            if (lower.contains("dimension") || lower.contains("vector")) {
                return "dimension_mismatch";
            }
            if (lower.contains("connection") || lower.contains("timeout") || lower.contains("refused")) {
                return "connection_error";
            }
        }
        return "db_error";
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

    private record PreparedDoc(String sourceId, String sourceType, String text,
                               Map<String, Object> metadata, String contentHash) {
    }

    private record ExistingRow(String sourceType, String sourceId, String contentHash,
                               String embeddingModel, int dimensions) {
    }
}
