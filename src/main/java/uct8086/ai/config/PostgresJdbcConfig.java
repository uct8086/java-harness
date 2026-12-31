package uct8086.ai.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;

/**
 * Explicit primary PostgreSQL {@link JdbcTemplate} wrapping the Spring Boot
 * auto-configured Hikari {@link DataSource}.
 *
 * <p>PostgreSQL is the single data source for both business truth tables and the
 * derived pgvector index. The vector beans ({@code pgVectorJdbcTemplate}) reuse the
 * same primary {@link JdbcTemplate}/connection pool, so transactions and Hikari
 * behaviour are shared and no separate runtime database is needed.
 */
@Configuration
public class PostgresJdbcConfig {

    @Bean("primaryJdbcTemplate")
    @Primary
    public JdbcTemplate primaryJdbcTemplate(DataSource dataSource) {
        return new JdbcTemplate(dataSource);
    }
}
