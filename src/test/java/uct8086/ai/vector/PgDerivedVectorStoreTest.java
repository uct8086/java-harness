package uct8086.ai.vector;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.observability.TraceRecorder;

import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class PgDerivedVectorStoreTest {

    private JdbcTemplate jdbc;
    private EmbeddingModel embeddingModel;
    private VectorIndexMetrics metrics;
    private TraceRecorder traceRecorder;
    private HarnessProperties properties;
    private PgDerivedVectorStore store;

    @BeforeEach
    void setUp() {
        jdbc = mock(JdbcTemplate.class);
        embeddingModel = mock(EmbeddingModel.class);
        metrics = mock(VectorIndexMetrics.class);
        traceRecorder = mock(TraceRecorder.class);
        properties = new HarnessProperties();
        properties.getVector().setAutoCreateSchema(false);
        properties.getVector().setDimensions(3);
        properties.getVector().setEmbeddingModel("test-model");
        store = new PgDerivedVectorStore(jdbc, properties, embeddingModel, metrics, traceRecorder,
                new ObjectMapper());
    }

    private static Document knowledgeDoc(String id, String text, String hash) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("type", "knowledge");
        metadata.put("documentId", "d1");
        metadata.put("chunkId", id);
        metadata.put("ownerUserId", "7");
        metadata.put("visibility", "private");
        metadata.put("collection", "docs");
        metadata.put("status", "active");
        metadata.put("chunkIndex", 0);
        metadata.put("title", "Title");
        if (hash != null) {
            metadata.put("contentHash", hash);
        }
        metadata.put("version", 2);
        return new Document(id, text, metadata);
    }

    private static Document memoryDoc(String id, String text) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("type", "memory");
        metadata.put("userId", 7L);
        metadata.put("memoryId", id);
        metadata.put("category", "preference");
        metadata.put("kind", "fact");
        metadata.put("status", "active");
        metadata.put("scopeType", "user");
        metadata.put("scopeId", "7");
        metadata.put("contentHash", "mem-hash-" + id);
        return new Document(id, text, metadata);
    }

    private void stubExistingRows(List<Object[]> rows) {
        when(jdbc.query(anyString(), any(Object[].class), any(RowMapper.class))).thenAnswer(invocation -> {
            String sql = invocation.getArgument(0);
            if (!sql.startsWith("SELECT source_type, source_id, content_hash")) {
                return List.of();
            }
            RowMapper<?> mapper = invocation.getArgument(2);
            List<Object> mapped = new ArrayList<>();
            for (Object[] row : rows) {
                ResultSet rs = mock(ResultSet.class);
                when(rs.getString("source_type")).thenReturn((String) row[0]);
                when(rs.getString("source_id")).thenReturn((String) row[1]);
                when(rs.getString("content_hash")).thenReturn((String) row[2]);
                when(rs.getString("embedding_model")).thenReturn((String) row[3]);
                when(rs.getInt("dimensions")).thenReturn((Integer) row[4]);
                mapped.add(mapper.mapRow(rs, 0));
            }
            return mapped;
        });
    }

    private void stubSearchRows(List<Map<String, Object>> rows) {
        when(jdbc.query(anyString(), any(Object[].class), any(RowMapper.class))).thenAnswer(invocation -> {
            String sql = invocation.getArgument(0);
            if (!sql.contains("1 - (embedding <=> CAST(? AS vector))")) {
                return List.of();
            }
            RowMapper<?> mapper = invocation.getArgument(2);
            List<Object> mapped = new ArrayList<>();
            for (Map<String, Object> row : rows) {
                ResultSet rs = mock(ResultSet.class);
                when(rs.getString("source_type")).thenReturn((String) row.get("source_type"));
                when(rs.getString("source_id")).thenReturn((String) row.get("source_id"));
                when(rs.getString("document_id")).thenReturn((String) row.get("document_id"));
                when(rs.getString("metadata")).thenReturn((String) row.get("metadata"));
                when(rs.getDouble("score")).thenReturn((Double) row.get("score"));
                when(rs.wasNull()).thenReturn(false);
                mapped.add(mapper.mapRow(rs, 0));
            }
            return mapped;
        });
    }

    @Test
    void upsertWritesDerivedOnlyColumnsAndNeverStoresContent() {
        stubExistingRows(List.of());
        when(embeddingModel.embed("hello knowledge")).thenReturn(new float[]{0.1f, 0.2f, 0.3f});

        VectorUpsertResult result = store.upsert(
                List.of(knowledgeDoc("c1", "hello knowledge", "hash-1")), false);

        assertThat(result.success()).isTrue();
        assertThat(result.indexed()).isEqualTo(1);
        assertThat(result.skipped()).isZero();
        verify(embeddingModel).embed("hello knowledge");

        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Object[]> argsCaptor = ArgumentCaptor.forClass(Object[].class);
        verify(jdbc).update(sqlCaptor.capture(), argsCaptor.capture());
        String sql = sqlCaptor.getValue();
        assertThat(sql).contains("INSERT INTO public.harness_vector_index");
        assertThat(sql).contains("ON CONFLICT (source_type, source_id) DO UPDATE");
        assertThat(sql).doesNotContainPattern("(?i)\\bcontent\\b");
        assertThat(sql).contains("content_hash");
        assertThat(sql).doesNotContainPattern("(?i)\\bVALUES \\([^)]*content[^_]");

        Object[] args = argsCaptor.getValue();
        assertThat(args).hasSize(18);
        assertThat(args[0]).isEqualTo("knowledge_chunk");
        assertThat(args[1]).isEqualTo("c1");
        assertThat(args[2]).isEqualTo("d1");
        assertThat(args[4]).isEqualTo(7L);
        assertThat(args[5]).isEqualTo("private");
        assertThat(args[6]).isEqualTo("docs");
        assertThat(args[7]).isEqualTo("active");
        assertThat(args[12]).isEqualTo("test-model");
        assertThat(args[13]).isEqualTo(3);
        assertThat(args[14]).isEqualTo("hash-1");
        assertThat(args[15]).isEqualTo(2);
        assertThat(args[17]).isEqualTo("[0.1,0.2,0.3]");
        String metadataJson = String.valueOf(args[16]);
        assertThat(metadataJson).contains("\"type\":\"knowledge\"");
        assertThat(metadataJson).doesNotContain("hello knowledge");
    }

    @Test
    void upsertSkipsUnchangedContentButReembedsWhenHashOrModelChanges() {
        stubExistingRows(List.<Object[]>of(
                new Object[]{"knowledge_chunk", "c1", "hash-1", "test-model", 3}));
        when(embeddingModel.embed(anyString())).thenReturn(new float[]{0.1f, 0.2f, 0.3f});

        VectorUpsertResult unchanged = store.upsert(
                List.of(knowledgeDoc("c1", "same text", "hash-1")), false);
        assertThat(unchanged.indexed()).isZero();
        assertThat(unchanged.skipped()).isEqualTo(1);
        verify(embeddingModel, never()).embed(anyString());
        verify(jdbc, never()).update(anyString(), any(Object[].class));

        VectorUpsertResult changed = store.upsert(
                List.of(knowledgeDoc("c1", "new text", "hash-2")), false);
        assertThat(changed.indexed()).isEqualTo(1);
        verify(embeddingModel).embed("new text");
        verify(jdbc, times(1)).update(anyString(), any(Object[].class));

        // Force re-embeds even when hash/model/dimensions match.
        VectorUpsertResult forced = store.upsert(
                List.of(knowledgeDoc("c1", "same text", "hash-1")), true);
        assertThat(forced.indexed()).isEqualTo(1);
        verify(embeddingModel, times(1)).embed("same text");
    }

    @Test
    void upsertReembedsWhenStoredEmbeddingModelOrDimensionsDiffer() {
        stubExistingRows(List.<Object[]>of(
                new Object[]{"knowledge_chunk", "c1", "hash-1", "old-model", 3}));
        when(embeddingModel.embed(anyString())).thenReturn(new float[]{0.1f, 0.2f, 0.3f});

        VectorUpsertResult result = store.upsert(
                List.of(knowledgeDoc("c1", "same text", "hash-1")), false);

        assertThat(result.indexed()).isEqualTo(1);
        assertThat(result.skipped()).isZero();
        verify(embeddingModel).embed("same text");
    }

    @Test
    void upsertRejectsDimensionMismatchWithoutWriting() {
        stubExistingRows(List.of());
        when(embeddingModel.embed(anyString())).thenReturn(new float[]{0.1f, 0.2f});

        VectorUpsertResult result = store.upsert(
                List.of(knowledgeDoc("c1", "text", "hash-1")), false);

        assertThat(result.success()).isFalse();
        assertThat(result.failed()).isEqualTo(1);
        assertThat(result.errors()).anySatisfy(e -> assertThat(e).contains("dimension mismatch"));
        verify(jdbc, never()).update(anyString(), any(Object[].class));
        verify(metrics).recordFallback("index", "dimension_mismatch");
    }

    @Test
    void upsertFailsOpenWhenEmbeddingProviderMissingOrDisabled() {
        properties.getVector().setEnabled(false);
        PgDerivedVectorStore disabled = new PgDerivedVectorStore(jdbc, properties, embeddingModel,
                metrics, traceRecorder, new ObjectMapper());
        assertThat(disabled.isEnabled()).isFalse();
        assertThat(disabled.isAvailable()).isFalse();
        assertThat(disabled.upsert(List.of(knowledgeDoc("c1", "x", "h")), false).success()).isFalse();
        assertThat(disabled.similaritySearch(SearchRequest.builder().query("q").topK(5).build())).isEmpty();
        assertThatThrownBy(() -> disabled.add(List.of(knowledgeDoc("c1", "x", "h"))))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> disabled.delete(List.of("c1")))
                .isInstanceOf(IllegalStateException.class);
        verifyNoInteractions(embeddingModel, jdbc);

        PgDerivedVectorStore noEmbedding = new PgDerivedVectorStore(jdbc, properties, null,
                metrics, traceRecorder, new ObjectMapper());
        properties.getVector().setEnabled(true);
        PgDerivedVectorStore enabledNoEmbedding = new PgDerivedVectorStore(jdbc, properties, null,
                metrics, traceRecorder, new ObjectMapper());
        assertThat(noEmbedding.isAvailable()).isFalse();
        assertThat(enabledNoEmbedding.isAvailable()).isFalse();
        assertThat(enabledNoEmbedding.upsert(List.of(knowledgeDoc("c1", "x", "h")), false).success())
                .isFalse();
        assertThat(enabledNoEmbedding.similaritySearch(
                SearchRequest.builder().query("q").topK(5).build())).isEmpty();
    }

    @Test
    void deleteExecutesScopedDeleteAndFailsOpenOnDatabaseErrors() {
        store.delete(List.of("c1", "c2", "c1"));

        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Object[]> argsCaptor = ArgumentCaptor.forClass(Object[].class);
        verify(jdbc).update(sqlCaptor.capture(), argsCaptor.capture());
        assertThat(sqlCaptor.getValue()).isEqualTo(
                "DELETE FROM public.harness_vector_index WHERE source_id IN (?, ?)");
        assertThat(argsCaptor.getValue()).containsExactly("c1", "c2");

        when(jdbc.update(anyString(), any(Object[].class))).thenThrow(new RuntimeException("pg down"));
        assertThatThrownBy(() -> store.delete(List.of("c3"))).isInstanceOf(IllegalStateException.class);
        verify(metrics).recordFallback("delete", "db_error");
    }

    @Test
    void searchPushesFiltersIntoSqlAndMapsScoresWithoutContent() {
        stubSearchRows(List.<Map<String, Object>>of(
                Map.of("source_type", "knowledge_chunk",
                        "source_id", "c1",
                        "document_id", "d1",
                        "metadata", "{\"type\":\"knowledge\",\"documentId\":\"d1\",\"chunkId\":\"c1\",\"ownerUserId\":\"7\"}",
                        "score", 0.91),
                Map.of("source_type", "knowledge_chunk",
                        "source_id", "c2",
                        "document_id", "d1",
                        "metadata", "{\"type\":\"knowledge\",\"documentId\":\"d1\",\"chunkId\":\"c2\"}",
                        "score", 0.42)));
        when(embeddingModel.embed("query")).thenReturn(new float[]{0.1f, 0.2f, 0.3f});

        SearchRequest request = SearchRequest.builder().query("query").topK(5).similarityThreshold(0.4).build();
        List<Document> docs = store.similaritySearch(request,
                VectorQueryFilter.knowledge(7L, "docs", "d1"));

        assertThat(docs).hasSize(2);
        assertThat(docs.get(0).getId()).isEqualTo("c1");
        assertThat(docs.get(0).getText()).isEmpty();
        assertThat(docs.get(0).getScore()).isEqualTo(0.91);
        assertThat(docs.get(0).getMetadata())
                .containsEntry("type", "knowledge")
                .containsEntry("documentId", "d1")
                .containsEntry("chunkId", "c1");

        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Object[]> argsCaptor = ArgumentCaptor.forClass(Object[].class);
        verify(jdbc).query(sqlCaptor.capture(), argsCaptor.capture(), any(RowMapper.class));
        String sql = sqlCaptor.getValue();
        assertThat(sql).contains("FROM public.harness_vector_index");
        assertThat(sql).contains("embedding_model = ?");
        assertThat(sql).contains("dimensions = ?");
        assertThat(sql).contains("source_type = ?");
        assertThat(sql).contains("status = ?");
        assertThat(sql).contains("(visibility = 'shared' OR user_id = ?)");
        assertThat(sql).contains("collection = ?");
        assertThat(sql).contains("document_id = ?");
        assertThat(sql).contains("ORDER BY embedding <=> CAST(? AS vector) LIMIT ?");
        assertThat(argsCaptor.getValue()).contains("test-model", 3, 0.4, "knowledge_chunk", "active",
                7L, "docs", "d1", 5);
    }

    @Test
    void searchPushesUserAndScopeFiltersForMemory() {
        stubSearchRows(List.<Map<String, Object>>of(
                Map.of("source_type", "memory",
                        "source_id", "m1",
                        "document_id", "",
                        "metadata", "{\"type\":\"memory\",\"userId\":7,\"memoryId\":\"m1\",\"status\":\"active\"}",
                        "score", 0.88)));
        when(embeddingModel.embed("java")).thenReturn(new float[]{0.1f, 0.2f, 0.3f});

        List<Document> docs = store.similaritySearch(
                SearchRequest.builder().query("java").topK(5).similarityThreshold(0.8).build(),
                VectorQueryFilter.memory(7L));

        assertThat(docs).hasSize(1);
        assertThat(docs.get(0).getId()).isEqualTo("m1");
        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Object[]> argsCaptor = ArgumentCaptor.forClass(Object[].class);
        verify(jdbc).query(sqlCaptor.capture(), argsCaptor.capture(), any(RowMapper.class));
        String sql = sqlCaptor.getValue();
        assertThat(sql).contains("source_type = ?");
        assertThat(sql).contains("user_id = ?");
        assertThat(sql).contains("(scope_type IS NULL OR scope_type = ?)");
        assertThat(sql).contains("(scope_id IS NULL OR scope_id = ?)");
        assertThat(argsCaptor.getValue()).contains("memory", "active", 7L, "user", "7");
    }

    @Test
    void searchDegradesToEmptyOnDatabaseOrEmbeddingFailureAndOnDimensionMismatch() {
        when(embeddingModel.embed(anyString())).thenReturn(new float[]{0.1f, 0.2f, 0.3f});
        when(jdbc.query(anyString(), any(Object[].class), any(RowMapper.class)))
                .thenThrow(new RuntimeException("relation \"harness_vector_index\" does not exist"));

        List<Document> failed = store.similaritySearch(
                SearchRequest.builder().query("q").topK(5).build());
        assertThat(failed).isEmpty();
        verify(metrics).recordFallback("search", "table_missing");
        verify(traceRecorder).record(eq("vector_index"), eq("search"), eq("degraded"), any(Long.class), any());

        when(embeddingModel.embed("bad")).thenReturn(new float[]{0.1f});
        assertThat(store.similaritySearch(
                SearchRequest.builder().query("bad").topK(5).build())).isEmpty();
        verify(metrics).recordFallback("search", "dimension_mismatch");
    }

    @Test
    void schemaInitializationIsIdempotentAndCreatesHnswAndUniqueConstraint() {
        properties.getVector().setAutoCreateSchema(true);
        PgDerivedVectorStore schemaStore = new PgDerivedVectorStore(jdbc, properties, embeddingModel,
                metrics, traceRecorder, new ObjectMapper());
        assertThat(schemaStore.ensureSchema()).isTrue();
        assertThat(schemaStore.ensureSchema()).isTrue();

        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        verify(jdbc, times(4)).execute(sqlCaptor.capture());
        List<String> ddl = sqlCaptor.getAllValues();
        assertThat(ddl).anySatisfy(s -> assertThat(s).contains("CREATE EXTENSION IF NOT EXISTS vector"));
        assertThat(ddl).anySatisfy(s -> assertThat(s)
                .contains("CREATE TABLE IF NOT EXISTS public.harness_vector_index")
                .contains("embedding vector(3) NOT NULL")
                .contains("CONSTRAINT uq_harness_vector_index_source UNIQUE (source_type, source_id)"));
        assertThat(ddl).anySatisfy(s -> assertThat(s)
                .contains("USING hnsw (embedding vector_cosine_ops)"));
    }

    @Test
    void customTableAndSchemaAreValidatedAndUsedInSql() {
        properties.getVector().setSchema("my_schema");
        properties.getVector().setTable("my_vectors");
        PgDerivedVectorStore custom = new PgDerivedVectorStore(jdbc, properties, embeddingModel,
                metrics, traceRecorder, new ObjectMapper());
        assertThat(custom.getTable()).isEqualTo("my_schema.my_vectors");

        properties.getVector().setTable("bad; DROP TABLE x");
        assertThat(VectorIndexSettings.table(properties)).isEqualTo(VectorIndexSettings.DEFAULT_TABLE);
        assertThat(VectorIndexSettings.nameFor("a".repeat(80), "idx_", "filter").length())
                .isLessThanOrEqualTo(63);
    }
}
