package uct8086.ai.eval;

import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/** Content/BCrypt validation of the mofete seed SQL files (no database connection). */
class EvalSeedSqlTest {

    private static final Path INIT_SQL = Path.of("docker/mysql/init/init.sql");
    private static final Path EVAL_V2_SQL = Path.of("docker/mysql/init/migration_add_eval_v2.sql");
    private static final Path MIGRATE_SH = Path.of("docker/mysql/migrate.sh");

    private static String mofeteHashFrom(String sql) {
        Matcher matcher = Pattern.compile(
                        "'mofete',\\s*'(\\$2[aby]\\$\\d\\d\\$[./A-Za-z0-9]{53})'")
                .matcher(sql);
        assertThat(matcher.find()).as("mofete BCrypt hash in seed SQL").isTrue();
        return matcher.group(1);
    }

    @Test
    void initSqlSeedsRoleEvalAndMofeteWithValidBcryptHash() throws Exception {
        String sql = Files.readString(INIT_SQL, StandardCharsets.UTF_8);
        assertThat(sql).contains("ROLE_EVAL")
                .contains("评测专用用户")
                .contains("评测专用账号")
                .contains("ON DUPLICATE KEY UPDATE");
        String hash = mofeteHashFrom(sql);
        assertThat(new BCryptPasswordEncoder().matches("mofete123", hash)).isTrue();
        assertThat(sql).containsPattern("WHERE u\\.username = 'mofete' AND r\\.name = 'ROLE_EVAL'");
    }

    @Test
    void migrationAddEvalV2IsIdempotentSeedOnlyAndMatchesPassword() throws Exception {
        String sql = Files.readString(EVAL_V2_SQL, StandardCharsets.UTF_8);
        assertThat(sql).contains("migration_add_eval_v2.sql")
                .contains("mysql -h 127.0.0.1 -P 3306 -u root -p uct8086_ai")
                .contains("ROLE_EVAL")
                .contains("评测专用用户")
                .contains("评测专用账号")
                .contains("ON DUPLICATE KEY UPDATE");
        assertThat(sql.toUpperCase()).doesNotContain("CREATE TABLE")
                .doesNotContain("ALTER TABLE");
        String hash = mofeteHashFrom(sql);
        assertThat(new BCryptPasswordEncoder().matches("mofete123", hash)).isTrue();
        assertThat(hash).isEqualTo(mofeteHashFrom(
                Files.readString(INIT_SQL, StandardCharsets.UTF_8)));
    }

    @Test
    void migrateShAppliesEvalV2SeedAndVerifiesUserRole() throws Exception {
        String sh = Files.readString(MIGRATE_SH, StandardCharsets.UTF_8);
        assertThat(sh).contains("migration_add_eval_v2.sql")
                .contains("eval_seed_exists")
                .contains("ROLE_EVAL")
                .contains("mofete");
    }
}
