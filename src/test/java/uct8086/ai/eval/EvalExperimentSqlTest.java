package uct8086.ai.eval;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/** Content validation for the eval v5 A/B experiment columns in PostgreSQL schema/migrate.sh. */
class EvalExperimentSqlTest {

    private static final Path SCHEMA_SQL = Path.of("docker/postgres/init/03-business-schema.sql");
    private static final Path MIGRATE_SH = Path.of("docker/postgres/migrate.sh");

    @Test
    void schemaIncludesExperimentColumnsAndIndex() throws Exception {
        String sql = Files.readString(SCHEMA_SQL, StandardCharsets.UTF_8);
        assertThat(sql)
                .contains("experiment_id   VARCHAR(36)")
                .contains("experiment_name VARCHAR(200)")
                .contains("variant_name    VARCHAR(64)")
                .contains("CREATE INDEX IF NOT EXISTS idx_eval_run_experiment ON eval_run (experiment_id)");
        assertThat(sql.toUpperCase()).doesNotContain("PREPARE STMT").doesNotContain("DROP COLUMN");
    }

    @Test
    void migrateShAppliesSchemaContainingExperimentColumnsAndIndex() throws Exception {
        String sh = Files.readString(MIGRATE_SH, StandardCharsets.UTF_8);
        assertThat(sh).contains("03-business-schema.sql")
                .contains("eval_run")
                .contains("table '${table}' is missing after migration");
    }
}
