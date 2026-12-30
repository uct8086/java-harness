package uct8086.ai.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;

/**
 * Explicit primary MySQL {@link JdbcTemplate} (wrapping the Spring Boot auto-configured
 * MySQL {@link DataSource}).
 *
 * <p>A separate {@code pgVectorJdbcTemplate} bean exists for the isolated PostgreSQL
 * vector datasource; marking the MySQL template {@code @Primary} guarantees that
 * unqualified {@code JdbcTemplate} injection (e.g. eval outcome DB queries) continues to
 * use MySQL and never accidentally targets PostgreSQL.
 */
@Configuration
public class MySqlJdbcConfig {

    @Bean
    @Primary
    public JdbcTemplate mysqlJdbcTemplate(DataSource dataSource) {
        return new JdbcTemplate(dataSource);
    }
}
