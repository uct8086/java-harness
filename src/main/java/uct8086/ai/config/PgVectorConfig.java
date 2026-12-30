package uct8086.ai.config;

import com.zaxxer.hikari.HikariDataSource;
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

import javax.sql.DataSource;
import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.List;

/**
 * Dedicated PostgreSQL/pgvector wiring, fully isolated from the primary MySQL
 * {@code DataSource} and its transactions.
 *
 * <p>When {@code uct8086.ai.vector.enabled=false} no Hikari pool is created and the
 * beans degrade to disabled/no-op implementations so the application still starts and
 * lexical MySQL retrieval keeps working. Pool creation is lazy/fail-open: a missing or
 * unreachable PostgreSQL server never blocks startup; the first vector operation logs a
 * warning and degrades.
 *
 * <p>{@code pgVectorStore} remains a delete-only adapter over the legacy
 * {@code public.vector_store} table for {@code LegacyKnowledgeMigrator}; new writes go
 * to the derived index table ({@code uct8086.ai.vector.table}, default
 * {@code harness_vector_index}) via {@code harnessVectorStore}.
 */
@Configuration
public class PgVectorConfig {

    private static final Logger log = LoggerFactory.getLogger(PgVectorConfig.class);

    /** Owns the dedicated PostgreSQL pool without exposing a {@link DataSource} bean. */
    public static class VectorJdbcRuntime implements AutoCloseable {

        private final HikariDataSource dataSource;
        private final JdbcTemplate jdbcTemplate;

        VectorJdbcRuntime(HikariDataSource dataSource, JdbcTemplate jdbcTemplate) {
            this.dataSource = dataSource;
            this.jdbcTemplate = jdbcTemplate;
        }

        public JdbcTemplate jdbcTemplate() {
            return jdbcTemplate;
        }

        @Override
        public void close() {
            if (dataSource != null) {
                try {
                    dataSource.close();
                } catch (Exception e) {
                    log.debug("[VECTOR-INDEX] failed to close pgvector pool: {}", e.getMessage());
                }
            }
        }
    }

    @Bean("vectorJdbcRuntime")
    public VectorJdbcRuntime vectorJdbcRuntime(HarnessProperties properties) {
        HarnessProperties.Vector cfg = properties == null ? null : properties.getVector();
        boolean enabled = VectorIndexSettings.enabled(properties);
        if (!enabled) {
            log.info("[VECTOR-INDEX] PostgreSQL vector index disabled by configuration; lexical retrieval only");
            return new VectorJdbcRuntime(null, new JdbcTemplate(new DisabledDataSource()));
        }
        String url = cfg != null && cfg.getUrl() != null && !cfg.getUrl().isBlank()
                ? cfg.getUrl().trim()
                : "jdbc:postgresql://localhost:5432/postgres";
        HikariDataSource ds = new HikariDataSource();
        ds.setPoolName("harness-vector-pg");
        ds.setJdbcUrl(url);
        ds.setUsername(cfg != null ? cfg.getUsername() : null);
        ds.setPassword(cfg != null ? cfg.getPassword() : null);
        ds.setMaximumPoolSize(VectorIndexSettings.maxPoolSize(properties));
        ds.setMinimumIdle(0);
        ds.setConnectionTimeout(Math.max(250L, VectorIndexSettings.connectionTimeoutMs(properties)));
        // Lazy initialization: an unavailable PostgreSQL must not block application startup.
        ds.setInitializationFailTimeout(-1L);
        log.info("[VECTOR-INDEX] dedicated PostgreSQL pool configured table={} dimensions={} poolSize={}",
                VectorIndexSettings.fullTable(properties),
                VectorIndexSettings.dimensions(properties),
                VectorIndexSettings.maxPoolSize(properties));
        return new VectorJdbcRuntime(ds, new JdbcTemplate(ds));
    }

    @Bean("pgVectorJdbcTemplate")
    public JdbcTemplate pgVectorJdbcTemplate(
            @Qualifier("vectorJdbcRuntime") VectorJdbcRuntime runtime) {
        return runtime.jdbcTemplate();
    }

    /**
     * Unified derived vector index store for knowledge chunks and memories. Shares the
     * dedicated PostgreSQL pool; never touches the MySQL datasource.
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

    /** DataSource used when the vector index is disabled; any connection attempt fails fast. */
    private static final class DisabledDataSource implements DataSource {

        @Override
        public Connection getConnection() throws SQLException {
            throw new SQLException("PostgreSQL vector index is disabled");
        }

        @Override
        public Connection getConnection(String username, String password) throws SQLException {
            throw new SQLException("PostgreSQL vector index is disabled");
        }

        @Override
        public PrintWriter getLogWriter() {
            return null;
        }

        @Override
        public void setLogWriter(PrintWriter out) {
        }

        @Override
        public void setLoginTimeout(int seconds) {
        }

        @Override
        public int getLoginTimeout() {
            return 0;
        }

        @Override
        public java.util.logging.Logger getParentLogger() throws SQLFeatureNotSupportedException {
            throw new SQLFeatureNotSupportedException("not supported");
        }

        @Override
        public <T> T unwrap(Class<T> iface) throws SQLException {
            throw new SQLException("not a wrapper");
        }

        @Override
        public boolean isWrapperFor(Class<?> iface) {
            return false;
        }
    }
}
