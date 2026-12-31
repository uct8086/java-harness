package uct8086.ai.eval;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/** Content validation for the eval v4 canary-event PostgreSQL schema/migrate.sh wiring (no DB). */
class EvalCanarySqlTest {

    private static final Path SCHEMA_SQL = Path.of("docker/postgres/init/03-business-schema.sql");
    private static final Path MIGRATE_SH = Path.of("docker/postgres/migrate.sh");

    @Test
    void schemaCreatesIdempotentCanaryEventTable() throws Exception {
        String sql = Files.readString(SCHEMA_SQL, StandardCharsets.UTF_8);
        assertThat(sql)
                .contains("CREATE TABLE IF NOT EXISTS eval_canary_event (")
                .contains("id                 BIGSERIAL    PRIMARY KEY")
                .contains("run_id             VARCHAR(36)")
                .contains("suite_id           VARCHAR(128) NOT NULL")
                .contains("triggered_by       VARCHAR(16)  NOT NULL")
                .contains("alert_triggered    BOOLEAN      NOT NULL DEFAULT FALSE")
                .contains("alert_reasons_json TEXT")
                .contains("webhook_status     VARCHAR(24)")
                .contains("webhook_error      VARCHAR(500)")
                .contains("pass_at1           DOUBLE PRECISION")
                .contains("gate_passed        BOOLEAN")
                .contains("created_at         TIMESTAMP(3) NOT NULL")
                .contains("CREATE INDEX IF NOT EXISTS idx_eval_canary_event_time ON eval_canary_event (created_at)")
                .contains("CREATE INDEX IF NOT EXISTS idx_eval_canary_event_run ON eval_canary_event (run_id)");
        assertThat(sql).doesNotContain("`").doesNotContain("ENGINE = InnoDB");
    }

    @Test
    void migrateShDetectsAndAppliesCanaryEventTable() throws Exception {
        String sh = Files.readString(MIGRATE_SH, StandardCharsets.UTF_8);
        assertThat(sh).contains("03-business-schema.sql")
                .contains("eval_canary_event")
                .contains("table '${table}' is missing after migration");
    }
}
