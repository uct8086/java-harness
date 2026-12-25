package uct8086.ai.eval;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/** Content validation for the eval v4 migration/init/migrate.sh wiring (no DB connection). */
class EvalCanarySqlTest {

    private static final Path INIT_SQL = Path.of("docker/mysql/init/init.sql");
    private static final Path EVAL_V4_SQL = Path.of("docker/mysql/init/migration_add_eval_v4.sql");
    private static final Path MIGRATE_SH = Path.of("docker/mysql/migrate.sh");

    @Test
    void migrationAddEvalV4CreatesIdempotentCanaryEventTable() throws Exception {
        String sql = Files.readString(EVAL_V4_SQL, StandardCharsets.UTF_8);
        assertThat(sql).contains("migration_add_eval_v4.sql")
                .contains("mysql -h 127.0.0.1 -P 3306 -u root -p uct8086_ai")
                .contains("CREATE TABLE IF NOT EXISTS `eval_canary_event`")
                .contains("`id` BIGINT NOT NULL AUTO_INCREMENT")
                .contains("`run_id` VARCHAR(36) NULL")
                .contains("`suite_id` VARCHAR(128) NOT NULL")
                .contains("`triggered_by` VARCHAR(16) NOT NULL COMMENT 'SCHEDULE|MANUAL'")
                .contains("`alert_triggered` TINYINT(1) NOT NULL DEFAULT 0")
                .contains("`alert_reasons_json` LONGTEXT NULL")
                .contains("`webhook_status` VARCHAR(24) NULL COMMENT 'NOT_NEEDED|SENT|FAILED|DISABLED|COOLDOWN'")
                .contains("`webhook_error` VARCHAR(500) NULL")
                .contains("`pass_at1` DOUBLE NULL")
                .contains("`gate_passed` TINYINT(1) NULL")
                .contains("`created_at` DATETIME(3) NOT NULL")
                .contains("PRIMARY KEY (`id`)")
                .contains("KEY `idx_eval_canary_event_time` (`created_at`)")
                .contains("KEY `idx_eval_canary_event_run` (`run_id`)")
                .contains("ENGINE=InnoDB")
                .contains("utf8mb4_unicode_ci")
                .contains("评测Canary事件与告警记录");
        assertThat(sql.toUpperCase()).doesNotContain("ALTER TABLE").doesNotContain("DROP TABLE");
    }

    @Test
    void initSqlIncludesCanaryEventTableAndMigrationNote() throws Exception {
        String init = Files.readString(INIT_SQL, StandardCharsets.UTF_8);
        assertThat(init).contains("CREATE TABLE IF NOT EXISTS `eval_canary_event`")
                .contains("`triggered_by` VARCHAR(16) NOT NULL COMMENT 'SCHEDULE|MANUAL'")
                .contains("KEY `idx_eval_canary_event_time` (`created_at`)")
                .contains("KEY `idx_eval_canary_event_run` (`run_id`)")
                .contains("migration_add_eval_v4.sql")
                .contains("评测Canary事件与告警记录");
    }

    @Test
    void migrateShDetectsAndAppliesEvalV4Table() throws Exception {
        String sh = Files.readString(MIGRATE_SH, StandardCharsets.UTF_8);
        assertThat(sh).contains("migration_add_eval_v4.sql")
                .contains("if ! table_exists eval_canary_event; then")
                .contains("apply_migration migration_add_eval_v4.sql")
                .contains("skip migration_add_eval_v4.sql (eval_canary_event already exists)")
                .contains("table 'eval_canary_event' is still missing after migration")
                .contains("eval_canary_event");
    }
}
