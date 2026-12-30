package uct8086.ai.vector;

import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.io.ClassPathResource;
import uct8086.ai.core.config.HarnessProperties;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class VectorIndexSettingsTest {

    @Test
    void resolvesDefaultsAndFallbacks() {
        HarnessProperties properties = new HarnessProperties();
        assertThat(VectorIndexSettings.enabled(properties)).isTrue();
        assertThat(VectorIndexSettings.schema(properties)).isEqualTo("public");
        assertThat(VectorIndexSettings.table(properties)).isEqualTo("harness_vector_index");
        assertThat(VectorIndexSettings.fullTable(properties)).isEqualTo("public.harness_vector_index");
        assertThat(VectorIndexSettings.dimensions(properties)).isEqualTo(1024);
        assertThat(VectorIndexSettings.embeddingModel(properties)).isEqualTo("bge-m3");
        assertThat(VectorIndexSettings.defaultTopK(properties)).isEqualTo(20);
        assertThat(VectorIndexSettings.similarityThreshold(properties)).isEqualTo(0.0);

        properties.getVector().setEnabled(false);
        properties.getVector().setTable("custom_vectors");
        properties.getVector().setSchema("custom_schema");
        properties.getVector().setDimensions(0);
        properties.getRag().setDimensions(768);
        properties.getVector().setEmbeddingModel("  ");
        properties.getRag().setEmbeddingModel("nomic-embed");
        properties.getVector().setDefaultTopK(0);
        properties.getVector().setSimilarityThreshold(5.0);
        properties.getVector().setRetryCount(99);
        properties.getVector().setRetryBackoffMs(999999);

        assertThat(VectorIndexSettings.enabled(properties)).isFalse();
        assertThat(VectorIndexSettings.fullTable(properties)).isEqualTo("custom_schema.custom_vectors");
        assertThat(VectorIndexSettings.dimensions(properties)).isEqualTo(768);
        assertThat(VectorIndexSettings.embeddingModel(properties)).isEqualTo("nomic-embed");
        assertThat(VectorIndexSettings.defaultTopK(properties)).isEqualTo(20);
        assertThat(VectorIndexSettings.similarityThreshold(properties)).isEqualTo(1.0);
        assertThat(VectorIndexSettings.retryCount(properties)).isEqualTo(5);
        assertThat(VectorIndexSettings.retryBackoffMs(properties)).isEqualTo(10_000L);
    }

    @Test
    void invalidIdentifiersFallBackSafely() {
        assertThat(VectorIndexSettings.sanitizeIdentifier("bad;drop", "fallback", "test"))
                .isEqualTo("fallback");
        assertThat(VectorIndexSettings.sanitizeIdentifier("1bad", "fallback", "test"))
                .isEqualTo("fallback");
        assertThat(VectorIndexSettings.sanitizeIdentifier("Good_Name1", "fallback", "test"))
                .isEqualTo("Good_Name1");
        assertThat(VectorIndexSettings.sanitizeIdentifier(" ", "fallback", "test"))
                .isEqualTo("fallback");
        String longName = VectorIndexSettings.nameFor("t".repeat(80), "idx_", "filter");
        assertThat(longName.length()).isLessThanOrEqualTo(63);
        assertThat(longName).startsWith("idx_").endsWith("_filter");
    }

    @Test
    void vectorQueryFilterFactoriesSetExpectedScope() {
        VectorQueryFilter knowledge = VectorQueryFilter.knowledge(7L, "docs", "d1");
        assertThat(knowledge.sourceType()).isEqualTo("knowledge_chunk");
        assertThat(knowledge.userId()).isEqualTo(7L);
        assertThat(knowledge.collection()).isEqualTo("docs");
        assertThat(knowledge.documentId()).isEqualTo("d1");
        assertThat(knowledge.status()).isEqualTo("active");

        VectorQueryFilter memory = VectorQueryFilter.memory(7L);
        assertThat(memory.sourceType()).isEqualTo("memory");
        assertThat(memory.status()).isEqualTo("active");
        assertThat(memory.scopeType()).isEqualTo("user");
        assertThat(memory.scopeId()).isEqualTo("7");
    }

    @Test
    void applicationYamlDeclaresVectorSettingsAndRemainsValidYaml() throws Exception {
        YamlPropertySourceLoader loader = new YamlPropertySourceLoader();
        List<org.springframework.core.env.PropertySource<?>> sources =
                loader.load("application.yml", new ClassPathResource("application.yml"));
        assertThat(sources).isNotEmpty();
        boolean hasVector = sources.stream().anyMatch(source ->
                source.getProperty("uct8086.ai.vector.enabled") != null
                        && source.getProperty("uct8086.ai.vector.table") != null
                        && source.getProperty("uct8086.ai.vector.url") != null
                        && source.getProperty("uct8086.ai.vector.username") != null
                        && source.getProperty("uct8086.ai.vector.password") != null
                        && source.getProperty("uct8086.ai.vector.dimensions") != null
                        && source.getProperty("uct8086.ai.vector.embedding-enabled") != null
                        && source.getProperty("uct8086.ai.vector.default-top-k") != null
                        && source.getProperty("uct8086.ai.vector.similarity-threshold") != null);
        assertThat(hasVector).isTrue();
    }
}
