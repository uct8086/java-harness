package uct8086.ai.core.context;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/** Content validation for the context-summary migration/init/migrate.sh wiring (no DB). */
class ContextSummarySqlTest {

    private static final Path INIT_SQL = Path.of("docker/mysql/init/init.sql");
    private static final Path MIGRATION =
            Path.of("docker/mysql/init/migration_add_context_summary_v1.sql");
    private static final Path MIGRATE_SH = Path.of("docker/mysql/migrate.sh");

    @Test
    void migrationCreatesIdempotentSessionSummaryTable() throws Exception {
        String sql = Files.readString(MIGRATION, StandardCharsets.UTF_8);
        assertThat(sql)
                .contains("migration_add_context_summary_v1.sql")
                .contains("CREATE TABLE IF NOT EXISTS `harness_session_summary`")
                .contains("`session_id`")
                .contains("`user_id`")
                .contains("`version`")
                .contains("`up_to_message_id`")
                .contains("`summary_text`")
                .contains("`summary_json`")
                .contains("`pinned_facts_json`")
                .contains("`token_count`")
                .contains("`source_message_count`")
                .contains("`model`")
                .contains("`prompt_version`")
                .contains("`duration_ms`")
                .contains("`created_at`")
                .contains("UNIQUE KEY `uk_session_summary_session_version` (`session_id`, `version`)")
                .contains("KEY `idx_session_summary_user_session` (`user_id`, `session_id`)")
                .contains("ENGINE = InnoDB")
                .contains("utf8mb4_unicode_ci");
        assertThat(sql.toUpperCase()).doesNotContain("ALTER TABLE").doesNotContain("DROP TABLE");
    }

    @Test
    void initSqlIncludesSummaryTableAndMigrationNote() throws Exception {
        String init = Files.readString(INIT_SQL, StandardCharsets.UTF_8);
        assertThat(init)
                .contains("CREATE TABLE IF NOT EXISTS `harness_session_summary`")
                .contains("UNIQUE KEY `uk_session_summary_session_version` (`session_id`, `version`)")
                .contains("migration_add_context_summary_v1.sql")
                .contains("会话上下文压缩摘要表");
    }

    @Test
    void migrateShDetectsAndAppliesContextSummaryTable() throws Exception {
        String sh = Files.readString(MIGRATE_SH, StandardCharsets.UTF_8);
        assertThat(sh)
                .contains("migration_add_context_summary_v1.sql")
                .contains("if ! table_exists harness_session_summary; then")
                .contains("apply_migration migration_add_context_summary_v1.sql")
                .contains("skip migration_add_context_summary_v1.sql (harness_session_summary already exists)")
                .contains("table 'harness_session_summary' is still missing after migration");
    }
}
