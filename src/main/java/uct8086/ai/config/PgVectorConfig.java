package uct8086.ai.config;

import com.zaxxer.hikari.HikariDataSource;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.pgvector.PgVectorStore;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import uct8086.ai.core.config.HarnessProperties;

@Configuration
public class PgVectorConfig {

    @Value("${pgvector.datasource.url}")
    private String url;

    @Value("${pgvector.datasource.username}")
    private String username;

    @Value("${pgvector.datasource.password}")
    private String password;

    /**
     * Dedicated JDBC access to the legacy {@code public.vector_store} table, used by
     * {@code LegacyKnowledgeMigrator} to scan historical knowledge vectors that predate
     * the isolated {@code knowledge_chunk_vec} table. Existing {@link #pgVectorStore}
     * and {@link #knowledgeVectorStore} behavior is unchanged.
     */
    @Bean("pgVectorJdbcTemplate")
    public JdbcTemplate pgVectorJdbcTemplate() {
        return new JdbcTemplate(createDataSource());
    }

    @Bean("pgVectorStore")
    public VectorStore pgVectorStore(
            @Qualifier("ollamaEmbeddingModel") EmbeddingModel embeddingModel) {
        HikariDataSource ds = createDataSource();

        return PgVectorStore.builder(new JdbcTemplate(ds), embeddingModel)
                .initializeSchema(true)
                .dimensions(1024)
                .build();
    }

    /**
     * Isolated vector table for the knowledge base (RAG v2), so knowledge vectors no
     * longer share {@code public.vector_store} with memory vectors. Table name,
     * dimensions and schema initialization are configurable via {@code uct8086.ai.rag.*}.
     */
    @Bean("knowledgeVectorStore")
    public VectorStore knowledgeVectorStore(
            @Qualifier("ollamaEmbeddingModel") EmbeddingModel embeddingModel,
            HarnessProperties properties) {
        HarnessProperties.Rag rag = properties.getRag();
        String table = rag.getVectorTable() != null && !rag.getVectorTable().isBlank()
                ? rag.getVectorTable().trim() : "knowledge_chunk_vec";
        int dimensions = rag.getDimensions() > 0 ? rag.getDimensions() : 1024;
        HikariDataSource ds = createDataSource();

        return PgVectorStore.builder(new JdbcTemplate(ds), embeddingModel)
                .initializeSchema(true)
                .dimensions(dimensions)
                .vectorTableName(table)
                .build();
    }

    private HikariDataSource createDataSource() {
        HikariDataSource ds = new HikariDataSource();
        ds.setJdbcUrl(url);
        ds.setUsername(username);
        ds.setPassword(password);
        ds.setMaximumPoolSize(5);
        ds.setMinimumIdle(1);
        return ds;
    }
}
