package uct8086.ai.eval;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/** Content validation for the eval v5 (A/B experiment columns) migration/init/migrate.sh wiring. */
class EvalExperimentSqlTest {

    private static final Path INIT_SQL = Path.of("docker/mysql/init/init.sql");
    private static final Path EVAL_V5_SQL = Path.of("docker/mysql/init/migration_add_eval_v5.sql");
    private static final Path MIGRATE_SH = Path.of("docker/mysql/migrate.sh");

    @Test
    void migrationAddEvalV5AddsExperimentColumnsIdempotentlyForMySql8() throws Exception {
        String sql = Files.readString(EVAL_V5_SQL, StandardCharsets.UTF_8);
        assertThat(sql).contains("migration_add_eval_v5.sql")
                .contains("mysql -h 127.0.0.1 -P 3306 -u root -p uct8086_ai")
                .contains("information_schema.COLUMNS")
                .contains("PREPARE stmt FROM @sql")
                .contains("EXECUTE stmt")
                .contains("DEALLOCATE PREPARE stmt")
                .contains("`experiment_id` VARCHAR(36) NULL")
                .contains("`experiment_name` VARCHAR(200) NULL")
                .contains("`variant_name` VARCHAR(64) NULL")
                .contains("information_schema.STATISTICS")
                .contains("`idx_eval_run_experiment` (`experiment_id`)");
        // MySQL 8 does not support ADD COLUMN IF NOT EXISTS; the script uses dynamic SQL instead.
        assertThat(sql.toUpperCase()).doesNotContain("ADD COLUMN IF NOT EXISTS")
                .doesNotContain("DROP TABLE")
                .doesNotContain("DROP COLUMN");
    }

    @Test
    void initSqlIncludesExperimentColumnsIndexAndMigrationNote() throws Exception {
        String init = Files.readString(INIT_SQL, StandardCharsets.UTF_8);
        assertThat(init).contains("`experiment_id`   VARCHAR(36)  NULL")
                .contains("`experiment_name` VARCHAR(200) NULL")
                .contains("`variant_name`    VARCHAR(64)  NULL")
                .contains("KEY `idx_eval_run_experiment` (`experiment_id`)")
                .contains("migration_add_eval_v5.sql");
    }

    @Test
    void migrateShDetectsAndAppliesEvalV5ColumnsAndIndex() throws Exception {
        String sh = Files.readString(MIGRATE_SH, StandardCharsets.UTF_8);
        assertThat(sh).contains("index_exists()")
                .contains("migration_add_eval_v5.sql")
                .contains("need_eval_v5_migration=1")
                .contains("apply_migration migration_add_eval_v5.sql")
                .contains("skip migration_add_eval_v5.sql (eval_run experiment columns + index already exist)")
                .contains("column 'eval_run.${column}' is still missing after migration")
                .contains("index 'eval_run.idx_eval_run_experiment' is still missing after migration");
    }
}
