package uct8086.ai.eval;

import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/** Content/BCrypt validation of the PostgreSQL mofete seed SQL files (no database connection). */
class EvalSeedSqlTest {

    private static final Path SCHEMA_SQL = Path.of("docker/postgres/init/03-business-schema.sql");
    private static final Path SEED_SQL = Path.of("docker/postgres/init/04-seed.sql");
    private static final Path MIGRATE_SH = Path.of("docker/postgres/migrate.sh");

    private static String mofeteHashFrom(String sql) {
        Matcher matcher = Pattern.compile(
                        "'mofete',\\s*'(\\$2[aby]\\$\\d\\d\\$[./A-Za-z0-9]{53})'")
                .matcher(sql);
        assertThat(matcher.find()).as("mofete BCrypt hash in seed SQL").isTrue();
        return matcher.group(1);
    }

    @Test
    void seedSqlSeedsRoleEvalAndMofeteWithValidBcryptHash() throws Exception {
        String sql = Files.readString(SEED_SQL, StandardCharsets.UTF_8);
        assertThat(sql).contains("ROLE_EVAL")
                .contains("mofete")
                .contains("ON CONFLICT (username) DO NOTHING")
                .contains("ON CONFLICT (user_id, role_id) DO NOTHING")
                .contains("setval(pg_get_serial_sequence('auth_user', 'id')");
        String hash = mofeteHashFrom(sql);
        assertThat(new BCryptPasswordEncoder().matches("mofete123", hash)).isTrue();
        assertThat(sql).containsPattern("WHERE u\\.username = 'mofete' AND r\\.name = 'ROLE_EVAL'");
    }

    @Test
    void schemaAndSeedKeepAlignedUserAndRoleIds() throws Exception {
        String schema = Files.readString(SCHEMA_SQL, StandardCharsets.UTF_8);
        String seed = Files.readString(SEED_SQL, StandardCharsets.UTF_8);
        assertThat(schema)
                .contains("CREATE TABLE IF NOT EXISTS auth_user (")
                .contains("id            BIGSERIAL    PRIMARY KEY")
                .contains("enabled       BOOLEAN      NOT NULL DEFAULT TRUE")
                .contains("CONSTRAINT uk_username UNIQUE (username)")
                .contains("CREATE UNIQUE INDEX IF NOT EXISTS uk_username_lower ON auth_user (LOWER(username))");
        assertThat(seed)
                .contains("(1, 'ROLE_USER', '普通用户')")
                .contains("(2, 'ROLE_ADMIN', '管理员')")
                .contains("(3, 'ROLE_EVAL', '评测专用用户')")
                .contains("VALUES (1, 'admin'")
                .contains("VALUES (3, 'Cruise'")
                .contains("VALUES (4, 'mofete'");
        assertThat(seed.toUpperCase()).doesNotContain("CREATE TABLE").doesNotContain("ALTER TABLE")
                .doesNotContain("ON DUPLICATE KEY");
    }

    @Test
    void migrateShAppliesEvalSeedAndVerifiesUserRole() throws Exception {
        String sh = Files.readString(MIGRATE_SH, StandardCharsets.UTF_8);
        assertThat(sh).contains("04-seed.sql")
                .contains("ROLE_EVAL")
                .contains("mofete")
                .contains("seed mofete/ROLE_EVAL is missing");
    }
}
