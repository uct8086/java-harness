package uct8086.ai.eval.runner;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Strict read-only SQL validator for outcome DB terminal-state queries.
 *
 * <p>Allows exactly one {@code SELECT}/{@code WITH}/{@code SHOW}/{@code DESCRIBE}/
 * {@code DESC}/{@code EXPLAIN} statement. Rejects multiple statements (any semicolon
 * after stripping one optional trailing semicolon) and any write/DDL/transaction keyword
 * outside string literals, quoted identifiers and comments.
 */
public final class ReadOnlySqlValidator {

    private static final Set<String> ALLOWED_FIRST_TOKENS = Set.of(
            "SELECT", "WITH", "SHOW", "DESCRIBE", "DESC", "EXPLAIN");
    private static final Set<String> FORBIDDEN_TOKENS = Set.of(
            "INSERT", "UPDATE", "DELETE", "DROP", "ALTER", "CREATE", "TRUNCATE", "REPLACE",
            "MERGE", "GRANT", "REVOKE", "CALL", "EXECUTE", "EXEC", "SET", "LOCK", "UNLOCK",
            "LOAD", "OUTFILE", "DUMPFILE", "INTO", "HANDLER", "SHUTDOWN", "KILL", "FLUSH",
            "RESET", "RENAME", "PREPARE", "DEALLOCATE", "DO", "USE", "START", "BEGIN",
            "COMMIT", "ROLLBACK", "SAVEPOINT", "ANALYZE", "OPTIMIZE", "REPAIR", "CHECKSUM",
            "COPY", "VACUUM", "ATTACH", "DETACH", "PRAGMA");

    private ReadOnlySqlValidator() {
    }

    /**
     * Validate and normalize a single read-only SQL statement.
     *
     * @return the statement without a trailing semicolon
     * @throws IllegalArgumentException when the SQL is blank, multi-statement or not read-only
     */
    public static String validateAndNormalize(String sql) {
        if (sql == null || sql.isBlank()) {
            throw new IllegalArgumentException("SQL must not be blank");
        }
        String trimmed = sql.trim();
        if (trimmed.endsWith(";")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1).trim();
        }
        if (trimmed.isEmpty()) {
            throw new IllegalArgumentException("SQL must not be empty");
        }
        if (trimmed.indexOf(';') >= 0) {
            throw new IllegalArgumentException("multiple statements / semicolons are not allowed");
        }
        List<String> tokens = tokenize(trimmed);
        if (tokens.isEmpty()) {
            throw new IllegalArgumentException("SQL has no statement");
        }
        String first = tokens.get(0);
        if (!ALLOWED_FIRST_TOKENS.contains(first)) {
            throw new IllegalArgumentException("only read-only SELECT/WITH/SHOW/DESCRIBE/EXPLAIN "
                    + "statements are allowed (got '" + first + "')");
        }
        for (String token : tokens) {
            if (FORBIDDEN_TOKENS.contains(token)) {
                throw new IllegalArgumentException("forbidden keyword '" + token
                        + "' in read-only outcome query");
            }
        }
        return trimmed;
    }

    /** Extract uppercase identifier/keyword tokens, skipping quoted strings and comments. */
    private static List<String> tokenize(String sql) {
        List<String> tokens = new ArrayList<>();
        int n = sql.length();
        int i = 0;
        while (i < n) {
            char c = sql.charAt(i);
            if (c == '\'' || c == '"' || c == '`') {
                char quote = c;
                i++;
                while (i < n) {
                    char ch = sql.charAt(i);
                    if (ch == '\\' && quote != '`' && i + 1 < n) {
                        i += 2;
                        continue;
                    }
                    if (ch == quote) {
                        if (i + 1 < n && sql.charAt(i + 1) == quote) {
                            i += 2;
                            continue;
                        }
                        i++;
                        break;
                    }
                    i++;
                }
                continue;
            }
            if (c == '-' && i + 1 < n && sql.charAt(i + 1) == '-') {
                while (i < n && sql.charAt(i) != '\n') {
                    i++;
                }
                continue;
            }
            if (c == '#') {
                while (i < n && sql.charAt(i) != '\n') {
                    i++;
                }
                continue;
            }
            if (c == '/' && i + 1 < n && sql.charAt(i + 1) == '*') {
                int end = sql.indexOf("*/", i + 2);
                i = end < 0 ? n : end + 2;
                continue;
            }
            if (Character.isLetter(c) || c == '_') {
                int start = i;
                i++;
                while (i < n && (Character.isLetterOrDigit(sql.charAt(i))
                        || sql.charAt(i) == '_' || sql.charAt(i) == '$')) {
                    i++;
                }
                tokens.add(sql.substring(start, i).toUpperCase(Locale.ROOT));
                continue;
            }
            i++;
        }
        return tokens;
    }
}
