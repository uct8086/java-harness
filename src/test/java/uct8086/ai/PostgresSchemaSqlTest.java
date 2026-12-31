package uct8086.ai;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Static PostgreSQL single-datasource wiring checks (no external DB required):
 * authoritative PG schema/seed/migrate scripts, migration tooling, compose/env,
 * pom driver and mapper SQL dialect.
 */
class PostgresSchemaSqlTest {

    private static final String SCHEMA_PATH = "docker/postgres/init/03-business-schema.sql";

    private static String read(String path) throws Exception {
        return Files.readString(Path.of(path), StandardCharsets.UTF_8);
    }

    @Test
    void pgInitContainsAllBusinessTablesAndVectorIndexWithPgTrgm() throws Exception {
        String schema = read(SCHEMA_PATH);
        String extensions = read("docker/postgres/init/01-extensions.sql");
        String vector = read("docker/postgres/init/02-vector-index.sql");
        String seed = read("docker/postgres/init/04-seed.sql");
        assertThat(extensions)
                .contains("CREATE EXTENSION IF NOT EXISTS vector;")
                .contains("CREATE EXTENSION IF NOT EXISTS pg_trgm;")
                .contains("CREATE EXTENSION IF NOT EXISTS \"uuid-ossp\";");
        List<String> tables = List.of(
                "harness_session", "harness_message", "auth_user", "auth_role", "auth_user_role",
                "harness_memory", "harness_memory_history", "cost_usage", "harness_skill",
                "harness_knowledge_document", "harness_knowledge_chunk", "harness_knowledge_wiki",
                "harness_trace_event", "eval_run", "eval_trial", "harness_mcp_server",
                "eval_custom_case", "eval_canary_event", "harness_tool_invocation",
                "eval_judge_review", "harness_session_summary", "test_case");
        for (String table : tables) {
            assertThat(schema).contains("CREATE TABLE IF NOT EXISTS " + table + " (");
        }
        assertThat(schema)
                .contains("USING gin (LOWER(COALESCE(title, '') || ' ' || COALESCE(content, '')) gin_trgm_ops)")
                .contains("USING gin (LOWER(COALESCE(title, '') || ' ' || COALESCE(topic, '') || ' '")
                .contains("CREATE UNIQUE INDEX IF NOT EXISTS uk_username_lower ON auth_user (LOWER(username))")
                .contains("CONSTRAINT uk_eval_trial_run_case_epoch UNIQUE (run_id, case_id, epoch)")
                .contains("CONSTRAINT uk_tool_invocation_idem UNIQUE (user_id, idempotency_key)")
                .contains("CONSTRAINT uk_eval_judge_review_trial UNIQUE (trial_id)")
                .contains("CONSTRAINT uk_session_summary_session_version UNIQUE (session_id, version)")
                .doesNotContain("`")
                .doesNotContain("MATCH(")
                .doesNotContain("ON DUPLICATE KEY")
                .doesNotContain("ENGINE = InnoDB");
        assertThat(vector)
                .contains("CREATE TABLE IF NOT EXISTS public.harness_vector_index")
                .contains("vector(1024)")
                .contains("CONSTRAINT uq_harness_vector_index_source UNIQUE (source_type, source_id)")
                .contains("USING hnsw (embedding vector_cosine_ops)")
                .doesNotContain("MySQL 为真相源");
        assertThat(seed)
                .contains("ON CONFLICT (name) DO UPDATE")
                .contains("ON CONFLICT (username) DO NOTHING")
                .contains("ON CONFLICT (user_id, role_id) DO NOTHING")
                .doesNotContain("ON DUPLICATE KEY");
    }

    @Test
    void migrateAndBackupScriptsSupportIdempotentVerifiedMigration() throws Exception {
        String migratePy = read("scripts/migrate-mysql-to-postgres.py");
        String migrateSh = read("docker/postgres/migrate.sh");
        String backupSh = read("scripts/backup-mysql.sh");
        assertThat(migratePy)
                .contains("--copy-vector-from-db")
                .contains("--dry-run")
                .contains("--tables")
                .contains("--truncate-target")
                .contains("ON CONFLICT")
                .contains("setval")
                .contains("table_checksum")
                .contains("verify_tables")
                .contains("source MySQL was not modified")
                .doesNotContain("root.2026")
                .doesNotContain("321432");
        assertThat(migrateSh)
                .contains("01-extensions.sql 02-vector-index.sql 03-business-schema.sql 04-seed.sql")
                .contains("ON_ERROR_STOP=1")
                .contains("harness_vector_index")
                .doesNotContain("mysql");
        assertThat(backupSh)
                .contains("--single-transaction")
                .contains("mysqldump")
                .contains("MYSQL_PASSWORD")
                .doesNotContain("DROP DATABASE");
        assertThat(Files.exists(Path.of("scripts/migrate-mysql-to-postgres.py"))).isTrue();
        assertThat(Files.exists(Path.of("scripts/backup-mysql.sh"))).isTrue();
    }

    @Test
    void runtimeConfigUsesPostgresOnlyAndKeepsVectorCompatibility() throws Exception {
        String pom = read("pom.xml");
        String compose = read("docker-compose.yml");
        String envExample = read(".env.example");
        String appYml = read("src/main/resources/application.yml");
        assertThat(pom)
                .contains("<artifactId>postgresql</artifactId>")
                .doesNotContain("mysql-connector-j");
        assertThat(compose)
                .contains("pgvector/pgvector:pg16")
                .contains("SPRING_DATASOURCE_URL")
                .contains("SPRING_DATASOURCE_USERNAME")
                .contains("SPRING_DATASOURCE_PASSWORD")
                .contains("POSTGRES_PASSWORD")
                .contains("VECTOR_STORE_ENABLED")
                .doesNotContain("MYSQL_HOST")
                .doesNotContain("MYSQL_PASSWORD")
                .doesNotContain("mysql:8.0")
                .doesNotContain("bundled-mysql");
        assertThat(envExample)
                .contains("POSTGRES_DB=uct8086_ai")
                .contains("POSTGRES_USER=")
                .contains("POSTGRES_PASSWORD=")
                .contains("VECTOR_STORE_ENABLED=")
                .doesNotContain("MYSQL_HOST=")
                .doesNotContain("MYSQL_PASSWORD=")
                .doesNotContain("BUNDLED_MYSQL");
        assertThat(appYml)
                .contains("driver-class-name: org.postgresql.Driver")
                .contains("POSTGRES_DB:uct8086_ai")
                .contains("VECTOR_STORE_ENABLED")
                .contains("harness_vector_index")
                .doesNotContain("com.mysql.cj.jdbc.Driver")
                .doesNotContain("jdbc:mysql:")
                .doesNotContain("MYSQL_HOST")
                .doesNotContain("MYSQL_PASSWORD");
        assertThat(Files.exists(Path.of("docker-compose.bundled-mysql.yml"))).isFalse();
    }

    @Test
    void mapperSqlUsesPostgresDialect() throws Exception {
        List<String> mapperFiles = List.of(
                "src/main/java/uct8086/ai/persistence/SessionMapper.java",
                "src/main/java/uct8086/ai/rag/persistence/KnowledgeDocumentMapper.java",
                "src/main/java/uct8086/ai/rag/persistence/KnowledgeChunkMapper.java",
                "src/main/java/uct8086/ai/rag/persistence/KnowledgeWikiMapper.java",
                "src/main/java/uct8086/ai/eval/persistence/EvalCustomCaseMapper.java",
                "src/main/java/uct8086/ai/eval/persistence/EvalCanaryEventMapper.java"
        );
        for (String file : mapperFiles) {
            String text = read(file);
            assertThat(text).as(file)
                    .doesNotContain("`")
                    .doesNotContain("MATCH(")
                    .doesNotContain("AGAINST")
                    .doesNotContain("ON DUPLICATE KEY")
                    .doesNotContain("LIMIT #{offset}, #{limit}");
        }
        String chunk = read("src/main/java/uct8086/ai/rag/persistence/KnowledgeChunkMapper.java");
        assertThat(chunk)
                .contains("word_similarity")
                .contains("LIKE CONCAT('%', LOWER(#{query}), '%')");
        String session = read("src/main/java/uct8086/ai/persistence/SessionMapper.java");
        assertThat(session)
                .contains("internal = FALSE")
                .contains("LIMIT #{limit} OFFSET #{offset}");
        assertThat(Files.exists(Path.of("src/main/java/uct8086/ai/config/PostgresJdbcConfig.java"))).isTrue();
        assertThat(Files.exists(Path.of("src/main/java/uct8086/ai/config/MySqlJdbcConfig.java"))).isFalse();
    }
}
