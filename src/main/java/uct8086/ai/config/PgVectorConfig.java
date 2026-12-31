package uct8086.ai.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.observability.TraceRecorder;
import uct8086.ai.vector.LegacyPublicVectorStore;
import uct8086.ai.vector.PgDerivedVectorStore;
import uct8086.ai.vector.VectorIndexMetrics;
import uct8086.ai.vector.VectorIndexSettings;

import java.util.List;

/**
 * PostgreSQL/pgvector wiring for the derived vector index.
 *
 * <p>Business truth tables and the derived vector index live in the same PostgreSQL
 * database and reuse the primary Hikari {@code DataSource}/{@code JdbcTemplate}
 * ({@link PostgresJdbcConfig}); there is no separate vector pool or second database
 * runtime. When {@code uct8086.ai.vector.enabled=false} the beans degrade to
 * disabled/no-op implementations so the application still starts and lexical
 * PostgreSQL retrieval keeps working. Every vector operation fails open: a missing
 * extension/table or embedding provider never blocks the main chat path.
 *
 * <p>{@code pgVectorStore} remains a delete-only adapter over the legacy
 * {@code public.vector_store} table for {@code LegacyKnowledgeMigrator}; new writes go
 * to the derived index table ({@code uct8086.ai.vector.table}, default
 * {@code harness_vector_index}) via {@code harnessVectorStore}.
 */
@Configuration
public class PgVectorConfig {

    private static final Logger log = LoggerFactory.getLogger(PgVectorConfig.class);

    @Bean("pgVectorJdbcTemplate")
    public JdbcTemplate pgVectorJdbcTemplate(
            @Qualifier("primaryJdbcTemplate") JdbcTemplate primaryJdbcTemplate) {
        // pgvector is a derived index in the same PostgreSQL database; reuse the primary pool.
        return primaryJdbcTemplate;
    }

    /**
     * Unified derived vector index store for knowledge chunks and memories. Shares the
     * primary PostgreSQL pool and transaction manager.
     */
    @Bean("harnessVectorStore")
    public PgDerivedVectorStore harnessVectorStore(
            @Qualifier("pgVectorJdbcTemplate") JdbcTemplate jdbcTemplate,
            HarnessProperties properties,
            ApplicationContext applicationContext,
            ObjectProvider<VectorIndexMetrics> metricsProvider,
            ObjectProvider<TraceRecorder> traceProvider) {
        EmbeddingModel embeddingModel = resolveEmbeddingModel(applicationContext);
        PgDerivedVectorStore store = new PgDerivedVectorStore(
                jdbcTemplate,
                properties,
                embeddingModel,
                metricsProvider.getIfAvailable(),
                traceProvider.getIfAvailable());
        log.info("[VECTOR-INDEX] derived vector store initialized enabled={} embeddingAvailable={} table={}",
                store.isEnabled(), store.isAvailable(), store.getTable());
        return store;
    }

    /**
     * Delete-only adapter over the legacy {@code public.vector_store} table used by
     * {@code LegacyKnowledgeMigrator} to remove already-migrated rows. The legacy table is
     * never created or read by normal knowledge/memory retrieval.
     */
    @Bean("pgVectorStore")
    public VectorStore pgVectorStore(
            @Qualifier("pgVectorJdbcTemplate") JdbcTemplate jdbcTemplate,
            HarnessProperties properties) {
        return new LegacyPublicVectorStore(jdbcTemplate, VectorIndexSettings.enabled(properties));
    }

    /**
     * Resolve the embedding model lazily: prefer the local Ollama bean, otherwise the
     * first available {@link EmbeddingModel}. Missing/disabled provider -> {@code null}
     * so vector operations fail open without requiring an external model.
     */
    private static EmbeddingModel resolveEmbeddingModel(ApplicationContext context) {
        if (context == null) {
            return null;
        }
        try {
            if (context.containsBean("ollamaEmbeddingModel")) {
                return context.getBean("ollamaEmbeddingModel", EmbeddingModel.class);
            }
        } catch (Exception e) {
            log.debug("[VECTOR-INDEX] ollamaEmbeddingModel not available: {}", e.getMessage());
        }
        try {
            List<EmbeddingModel> models = context.getBeanProvider(EmbeddingModel.class)
                    .stream().toList();
            if (!models.isEmpty()) {
                return models.get(0);
            }
        } catch (Exception e) {
            log.debug("[VECTOR-INDEX] no embedding model bean available: {}", e.getMessage());
        }
        return null;
    }

}
