package uct8086.ai.eval;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/** Content validation for the eval v6 (judge human review table) migration/init/migrate.sh wiring. */
class EvalJudgeReviewSqlTest {

    private static final Path INIT_SQL = Path.of("docker/mysql/init/init.sql");
    private static final Path EVAL_V6_SQL = Path.of("docker/mysql/init/migration_add_eval_v6.sql");
    private static final Path MIGRATE_SH = Path.of("docker/mysql/migrate.sh");

    @Test
    void migrationAddEvalV6CreatesIdempotentJudgeReviewTable() throws Exception {
        String sql = Files.readString(EVAL_V6_SQL, StandardCharsets.UTF_8);
        assertThat(sql).contains("migration_add_eval_v6.sql")
                .contains("mysql -h 127.0.0.1 -P 3306 -u root -p uct8086_ai")
                .contains("CREATE TABLE IF NOT EXISTS `eval_judge_review`")
                .contains("`id`")
                .contains("VARCHAR(36)")
                .contains("`trial_id`")
                .contains("`run_id`")
                .contains("`suite_id`")
                .contains("`case_id`")
                .contains("`epoch`")
                .contains("`reviewer_user_id`")
                .contains("`reviewer_username`")
                .contains("`human_pass`")
                .contains("`human_score`")
                .contains("DECIMAL(5,4)")
                .contains("`note`")
                .contains("VARCHAR(1000)")
                .contains("`judge_verdict`")
                .contains("`judge_pass`")
                .contains("`judge_source`")
                .contains("`created_at`")
                .contains("`updated_at`")
                .contains("PRIMARY KEY (`id`)")
                .contains("UNIQUE KEY `uk_eval_judge_review_trial` (`trial_id`)")
                .contains("KEY `idx_eval_judge_review_run` (`run_id`)")
                .contains("KEY `idx_eval_judge_review_suite` (`suite_id`)")
                .contains("ENGINE=InnoDB")
                .contains("utf8mb4_unicode_ci")
                .contains("LLM Judge 人工复核记录表");
        assertThat(sql.toUpperCase()).doesNotContain("DROP TABLE").doesNotContain("DROP COLUMN");
    }

    @Test
    void initSqlIncludesJudgeReviewTableAndMigrationNote() throws Exception {
        String init = Files.readString(INIT_SQL, StandardCharsets.UTF_8);
        assertThat(init).contains("CREATE TABLE IF NOT EXISTS `eval_judge_review`")
                .contains("UNIQUE KEY `uk_eval_judge_review_trial` (`trial_id`)")
                .contains("KEY `idx_eval_judge_review_run` (`run_id`)")
                .contains("KEY `idx_eval_judge_review_suite` (`suite_id`)")
                .contains("migration_add_eval_v6.sql")
                .contains("LLM Judge 人工复核记录表");
    }

    @Test
    void migrateShDetectsAndAppliesEvalV6Table() throws Exception {
        String sh = Files.readString(MIGRATE_SH, StandardCharsets.UTF_8);
        assertThat(sh).contains("migration_add_eval_v6.sql")
                .contains("if ! table_exists eval_judge_review; then")
                .contains("apply_migration migration_add_eval_v6.sql")
                .contains("skip migration_add_eval_v6.sql (eval_judge_review already exists)")
                .contains("table 'eval_judge_review' is still missing after migration")
                .contains("eval_judge_review");
    }
}
