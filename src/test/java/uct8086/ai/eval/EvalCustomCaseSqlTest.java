package uct8086.ai.eval;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/** Content validation for the eval v3 migration/init/migrate.sh wiring (no DB connection). */
class EvalCustomCaseSqlTest {

    private static final Path INIT_SQL = Path.of("docker/mysql/init/init.sql");
    private static final Path EVAL_V3_SQL = Path.of("docker/mysql/init/migration_add_eval_v3.sql");
    private static final Path MIGRATE_SH = Path.of("docker/mysql/migrate.sh");

    @Test
    void migrationAddEvalV3CreatesIdempotentCustomCaseTable() throws Exception {
        String sql = Files.readString(EVAL_V3_SQL, StandardCharsets.UTF_8);
        assertThat(sql).contains("migration_add_eval_v3.sql")
                .contains("mysql -h 127.0.0.1 -P 3306 -u root -p uct8086_ai")
                .contains("CREATE TABLE IF NOT EXISTS `eval_custom_case`")
                .contains("`suite_id` VARCHAR(128) NOT NULL")
                .contains("`case_id` VARCHAR(128) NOT NULL")
                .contains("`version` INT NOT NULL DEFAULT 1")
                .contains("`case_json` LONGTEXT NOT NULL")
                .contains("`enabled` TINYINT(1) NOT NULL DEFAULT 1")
                .contains("`source_trace_id` VARCHAR(64) NULL")
                .contains("`source_session_id` VARCHAR(64) NULL")
                .contains("`source_trial_id` VARCHAR(36) NULL")
                .contains("`created_by` BIGINT NULL")
                .contains("`created_at` DATETIME(3) NOT NULL")
                .contains("`updated_at` DATETIME(3) NOT NULL")
                .contains("PRIMARY KEY (`suite_id`, `case_id`)")
                .contains("KEY `idx_eval_custom_case_updated` (`updated_at`)")
                .contains("ENGINE=InnoDB")
                .contains("utf8mb4_unicode_ci")
                .contains("评测自定义/回灌用例表");
        assertThat(sql.toUpperCase()).doesNotContain("ALTER TABLE").doesNotContain("DROP TABLE");
    }

    @Test
    void initSqlIncludesCustomCaseTableAndMigrationNote() throws Exception {
        String init = Files.readString(INIT_SQL, StandardCharsets.UTF_8);
        assertThat(init).contains("CREATE TABLE IF NOT EXISTS `eval_custom_case`")
                .contains("PRIMARY KEY (`suite_id`, `case_id`)")
                .contains("KEY `idx_eval_custom_case_updated` (`updated_at`)")
                .contains("migration_add_eval_v3.sql")
                .contains("评测自定义/回灌用例表");
    }

    @Test
    void migrateShDetectsAndAppliesEvalV3Table() throws Exception {
        String sh = Files.readString(MIGRATE_SH, StandardCharsets.UTF_8);
        assertThat(sh).contains("migration_add_eval_v3.sql")
                .contains("if ! table_exists eval_custom_case; then")
                .contains("apply_migration migration_add_eval_v3.sql")
                .contains("skip migration_add_eval_v3.sql (eval_custom_case already exists)")
                .contains("table 'eval_custom_case' is still missing after migration")
                .contains("eval_custom_case");
    }
}
