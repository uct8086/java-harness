package uct8086.ai.vector;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.embedding.EmbeddingResponse;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import uct8086.ai.core.config.HarnessProperties;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Opt-in PostgreSQL/pgvector integration test. Disabled unless {@code PGVECTOR_IT_URL}
 * is explicitly provided (so CI without Docker/PostgreSQL never fails).
 *
 * <p>Example:
 * {@code PGVECTOR_IT_URL=jdbc:postgresql://localhost:5433/postgres PGVECTOR_IT_USER=postgres
 * PGVECTOR_IT_PASSWORD=321432 mvn -Dtest=PgVectorIntegrationTest test}
 */
@EnabledIfEnvironmentVariable(named = "PGVECTOR_IT_URL", matches = ".+")
class PgVectorIntegrationTest {

    /** Deterministic 3-dim embedding provider so the test never depends on Ollama. */
    private static final class DeterministicEmbeddingModel implements EmbeddingModel {
        @Override
        public EmbeddingResponse call(EmbeddingRequest request) {
            throw new UnsupportedOperationException("not used");
        }

        @Override
        public float[] embed(Document document) {
            return embed(document == null ? "" : document.getText());
        }

        @Override
        public float[] embed(String text) {
            String value = text == null ? "" : text;
            if (value.contains("java")) {
                return new float[]{0.9f, 0.1f, 0.0f};
            }
            if (value.contains("tea")) {
                return new float[]{0.0f, 0.1f, 0.9f};
            }
            return new float[]{0.3f, 0.3f, 0.3f};
        }
    }

    @Test
    void upsertSearchFiltersAndIdempotentSkipAgainstRealPgvector() {
        String url = System.getenv("PGVECTOR_IT_URL");
        String user = System.getenv().getOrDefault("PGVECTOR_IT_USER", "postgres");
        String password = System.getenv().getOrDefault("PGVECTOR_IT_PASSWORD", "");
        String table = "harness_vector_index_it_" + Long.toString(System.nanoTime(), 36);

        DriverManagerDataSource dataSource = new DriverManagerDataSource(url, user, password);
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        HarnessProperties properties = new HarnessProperties();
        properties.getVector().setEnabled(true);
        properties.getVector().setSchema("public");
        properties.getVector().setTable(table);
        properties.getVector().setDimensions(3);
        properties.getVector().setEmbeddingModel("it-model");
        properties.getVector().setAutoCreateSchema(true);
        properties.getVector().setRetryCount(0);

        PgDerivedVectorStore store = new PgDerivedVectorStore(jdbc, properties,
                new DeterministicEmbeddingModel(), null, null);
        try {
            Document knowledge = new Document("c1", "java runtime notes", Map.of(
                    "type", "knowledge",
                    "documentId", "d1",
                    "chunkId", "c1",
                    "ownerUserId", "7",
                    "visibility", "private",
                    "collection", "docs",
                    "status", "active",
                    "contentHash", "h1"));
            Document memory = new Document("m1", "prefers tea", Map.of(
                    "type", "memory",
                    "userId", 7L,
                    "memoryId", "m1",
                    "category", "preference",
                    "kind", "fact",
                    "status", "active",
                    "scopeType", "user",
                    "scopeId", "7",
                    "contentHash", "h2"));

            VectorUpsertResult first = store.upsert(List.of(knowledge, memory), false);
            assertThat(first.success()).isTrue();
            assertThat(first.indexed()).isEqualTo(2);

            VectorUpsertResult second = store.upsert(List.of(knowledge, memory), false);
            assertThat(second.indexed()).isZero();
            assertThat(second.skipped()).isEqualTo(2);

            List<Document> knowledgeHits = store.similaritySearch(
                    SearchRequest.builder().query("java").topK(5).similarityThreshold(0.5).build(),
                    VectorQueryFilter.knowledge(7L, "docs", "d1"));
            assertThat(knowledgeHits).isNotEmpty();
            assertThat(knowledgeHits.get(0).getId()).isEqualTo("c1");
            assertThat(knowledgeHits.get(0).getText()).isEmpty();

            // Another user cannot see the private knowledge vector.
            assertThat(store.similaritySearch(
                    SearchRequest.builder().query("java").topK(5).similarityThreshold(0.0).build(),
                    VectorQueryFilter.knowledge(8L, "docs", null))).isEmpty();

            List<Document> memoryHits = store.similaritySearch(
                    SearchRequest.builder().query("tea").topK(5).similarityThreshold(0.5).build(),
                    VectorQueryFilter.memory(7L));
            assertThat(memoryHits).isNotEmpty();
            assertThat(memoryHits.get(0).getId()).isEqualTo("m1");
            assertThat(store.similaritySearch(
                    SearchRequest.builder().query("tea").topK(5).similarityThreshold(0.0).build(),
                    VectorQueryFilter.memory(8L))).isEmpty();

            store.delete(List.of("c1"));
            assertThat(store.similaritySearch(
                    SearchRequest.builder().query("java").topK(5).similarityThreshold(0.0).build(),
                    VectorQueryFilter.knowledge(7L, "docs", null))).isEmpty();
        } finally {
            try {
                jdbc.execute("DROP TABLE IF EXISTS public." + table);
            } catch (Exception ignored) {
                // best-effort cleanup
            }
        }
    }
}
