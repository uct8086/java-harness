package uct8086.ai.core.context;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/** Content validation for the PostgreSQL context-summary schema/migrate.sh wiring (no DB). */
class ContextSummarySqlTest {

    private static final Path SCHEMA_SQL = Path.of("docker/postgres/init/03-business-schema.sql");
    private static final Path MIGRATE_SH = Path.of("docker/postgres/migrate.sh");

    @Test
    void schemaCreatesIdempotentSessionSummaryTable() throws Exception {
        String sql = Files.readString(SCHEMA_SQL, StandardCharsets.UTF_8);
        assertThat(sql)
                .contains("CREATE TABLE IF NOT EXISTS harness_session_summary (")
                .contains("session_id           VARCHAR(64)  NOT NULL")
                .contains("user_id              BIGINT       NOT NULL")
                .contains("version              INTEGER      NOT NULL")
                .contains("up_to_message_id     BIGINT       NOT NULL DEFAULT 0")
                .contains("summary_text         TEXT")
                .contains("summary_json         TEXT")
                .contains("pinned_facts_json    TEXT")
                .contains("token_count          INTEGER      NOT NULL DEFAULT 0")
                .contains("source_message_count INTEGER      NOT NULL DEFAULT 0")
                .contains("model                VARCHAR(128)")
                .contains("prompt_version       VARCHAR(64)")
                .contains("duration_ms          BIGINT")
                .contains("created_at           TIMESTAMP(3) NOT NULL")
                .contains("CONSTRAINT uk_session_summary_session_version UNIQUE (session_id, version)")
                .contains("CREATE INDEX IF NOT EXISTS idx_session_summary_user_session");
        assertThat(sql.toUpperCase()).doesNotContain("DROP TABLE").doesNotContain("ENGINE = INNODB");
    }

    @Test
    void migrateShAppliesIdempotentSchemaAndVerifiesSummaryTable() throws Exception {
        String sh = Files.readString(MIGRATE_SH, StandardCharsets.UTF_8);
        assertThat(sh)
                .contains("01-extensions.sql 02-vector-index.sql 03-business-schema.sql 04-seed.sql")
                .contains("03-business-schema.sql")
                .contains("harness_session_summary")
                .contains("table '${table}' is missing after migration")
                .contains("psql -h")
                .contains("ON_ERROR_STOP=1")
                .doesNotContain("mysql");
    }
}
