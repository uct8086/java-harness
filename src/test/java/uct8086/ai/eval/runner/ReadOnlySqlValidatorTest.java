package uct8086.ai.eval.runner;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ReadOnlySqlValidatorTest {

    @Test
    void acceptsReadOnlyStatementsAndStripsSingleTrailingSemicolon() {
        assertThat(ReadOnlySqlValidator.validateAndNormalize(
                "SELECT COUNT(*) FROM harness_session WHERE user_id = 3"))
                .isEqualTo("SELECT COUNT(*) FROM harness_session WHERE user_id = 3");
        assertThat(ReadOnlySqlValidator.validateAndNormalize("  select 1 ;  ")).isEqualTo("select 1");
        assertThat(ReadOnlySqlValidator.validateAndNormalize(
                "WITH x AS (SELECT 1 AS n) SELECT n FROM x")).startsWith("WITH");
        assertThat(ReadOnlySqlValidator.validateAndNormalize("SHOW TABLES")).isEqualTo("SHOW TABLES");
        assertThat(ReadOnlySqlValidator.validateAndNormalize("DESCRIBE harness_session"))
                .isEqualTo("DESCRIBE harness_session");
        assertThat(ReadOnlySqlValidator.validateAndNormalize("EXPLAIN SELECT 1"))
                .isEqualTo("EXPLAIN SELECT 1");
        assertThat(ReadOnlySqlValidator.validateAndNormalize(
                "SELECT 'safe text' AS label /* hint */ -- comment"))
                .contains("SELECT");
    }

    @Test
    void rejectsBlankAndMultiStatementSql() {
        assertThatThrownBy(() -> ReadOnlySqlValidator.validateAndNormalize(null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("blank");
        assertThatThrownBy(() -> ReadOnlySqlValidator.validateAndNormalize("   "))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("blank");
        assertThatThrownBy(() -> ReadOnlySqlValidator.validateAndNormalize("SELECT 1; SELECT 2"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("multiple statements");
        assertThatThrownBy(() -> ReadOnlySqlValidator.validateAndNormalize(
                "SELECT 1; DELETE FROM harness_session"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("semicolons");
    }

    @Test
    void rejectsWritesAndDdlEvenInCte() {
        for (String sql : new String[]{
                "INSERT INTO harness_session(id) VALUES ('x')",
                "UPDATE harness_session SET user_id = 1",
                "DELETE FROM harness_session",
                "DROP TABLE harness_session",
                "ALTER TABLE harness_session ADD COLUMN x INT",
                "CREATE TABLE t (id INT)",
                "TRUNCATE TABLE harness_session",
                "SET autocommit = 0",
                "CALL some_proc()",
                "WITH x AS (SELECT 1) DELETE FROM harness_session",
                "SELECT * FROM harness_session INTO OUTFILE '/tmp/x'",
                "GRANT ALL ON *.* TO 'x'"}) {
            assertThatThrownBy(() -> ReadOnlySqlValidator.validateAndNormalize(sql))
                    .as(sql)
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }
}
