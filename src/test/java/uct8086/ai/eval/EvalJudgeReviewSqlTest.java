package uct8086.ai.eval;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/** Content validation for the eval v6 judge-review PostgreSQL schema/migrate.sh wiring (no DB). */
class EvalJudgeReviewSqlTest {

    private static final Path SCHEMA_SQL = Path.of("docker/postgres/init/03-business-schema.sql");
    private static final Path MIGRATE_SH = Path.of("docker/postgres/migrate.sh");

    @Test
    void schemaCreatesIdempotentJudgeReviewTable() throws Exception {
        String sql = Files.readString(SCHEMA_SQL, StandardCharsets.UTF_8);
        assertThat(sql)
                .contains("CREATE TABLE IF NOT EXISTS eval_judge_review (")
                .contains("id                VARCHAR(36)  PRIMARY KEY")
                .contains("trial_id          VARCHAR(36)  NOT NULL")
                .contains("run_id            VARCHAR(36)  NOT NULL")
                .contains("suite_id          VARCHAR(128) NOT NULL")
                .contains("case_id           VARCHAR(128) NOT NULL")
                .contains("epoch             INTEGER      NOT NULL DEFAULT 1")
                .contains("reviewer_user_id  BIGINT       NOT NULL")
                .contains("reviewer_username VARCHAR(128)")
                .contains("human_pass        BOOLEAN      NOT NULL")
                .contains("human_score       NUMERIC(5,4)")
                .contains("note              VARCHAR(1000)")
                .contains("judge_verdict     VARCHAR(24)")
                .contains("judge_pass        BOOLEAN")
                .contains("judge_source      VARCHAR(32)")
                .contains("created_at        TIMESTAMP(3) NOT NULL")
                .contains("updated_at        TIMESTAMP(3) NOT NULL")
                .contains("CONSTRAINT uk_eval_judge_review_trial UNIQUE (trial_id)")
                .contains("CREATE INDEX IF NOT EXISTS idx_eval_judge_review_run ON eval_judge_review (run_id)")
                .contains("CREATE INDEX IF NOT EXISTS idx_eval_judge_review_suite ON eval_judge_review (suite_id)");
        assertThat(sql).doesNotContain("`").doesNotContain("ENGINE = InnoDB");
    }

    @Test
    void migrateShDetectsAndAppliesJudgeReviewTable() throws Exception {
        String sh = Files.readString(MIGRATE_SH, StandardCharsets.UTF_8);
        assertThat(sh).contains("03-business-schema.sql")
                .contains("eval_judge_review")
                .contains("table '${table}' is missing after migration");
    }
}
