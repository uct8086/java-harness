package uct8086.ai.eval;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/** Content validation for the eval v3 custom-case PostgreSQL schema/migrate.sh wiring (no DB). */
class EvalCustomCaseSqlTest {

    private static final Path SCHEMA_SQL = Path.of("docker/postgres/init/03-business-schema.sql");
    private static final Path MIGRATE_SH = Path.of("docker/postgres/migrate.sh");

    @Test
    void schemaCreatesIdempotentCustomCaseTable() throws Exception {
        String sql = Files.readString(SCHEMA_SQL, StandardCharsets.UTF_8);
        assertThat(sql)
                .contains("CREATE TABLE IF NOT EXISTS eval_custom_case (")
                .contains("suite_id          VARCHAR(128) NOT NULL")
                .contains("case_id           VARCHAR(128) NOT NULL")
                .contains("version           INTEGER      NOT NULL DEFAULT 1")
                .contains("case_json         TEXT         NOT NULL")
                .contains("enabled           BOOLEAN      NOT NULL DEFAULT TRUE")
                .contains("source_trace_id   VARCHAR(64)")
                .contains("source_session_id VARCHAR(64)")
                .contains("source_trial_id   VARCHAR(36)")
                .contains("created_by        BIGINT")
                .contains("created_at        TIMESTAMP(3) NOT NULL")
                .contains("updated_at        TIMESTAMP(3) NOT NULL")
                .contains("PRIMARY KEY (suite_id, case_id)")
                .contains("CREATE INDEX IF NOT EXISTS idx_eval_custom_case_updated ON eval_custom_case (updated_at)");
        assertThat(sql).doesNotContain("`").doesNotContain("ENGINE=InnoDB");
    }

    @Test
    void migrateShDetectsAndAppliesCustomCaseTable() throws Exception {
        String sh = Files.readString(MIGRATE_SH, StandardCharsets.UTF_8);
        assertThat(sh).contains("03-business-schema.sql")
                .contains("eval_custom_case")
                .contains("table '${table}' is missing after migration");
    }
}
