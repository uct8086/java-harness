package uct8086.ai.eval.runner;

import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import uct8086.ai.eval.model.EvalCase;
import uct8086.ai.eval.model.OutcomeEvidence;

import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/**
 * Primary-datasource implementation of {@link OutcomeDbClient}: validates the SQL as a
 * single read-only statement, runs it on a read-only, auto-commit=false connection with
 * {@code maxRows} + query timeout, rolls back, and returns scalar (first row/first column
 * converted to String) and rowCount.
 */
@Component
public class JdbcOutcomeDbClient implements OutcomeDbClient {

    private final JdbcTemplate jdbcTemplate;

    public JdbcOutcomeDbClient(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Override
    public OutcomeEvidence.DbCheckEvidence execute(EvalCase.DbQueryAssertion assertion,
                                                   int maxRows, int timeoutSeconds) {
        String name = assertion == null ? null : assertion.name();
        String sql = assertion == null ? null : assertion.sql();
        String mode = assertion == null ? EvalCase.DbQueryAssertion.MODE_SCALAR : assertion.mode();
        String expected = assertion == null || assertion.expected() == null
                ? null : String.valueOf(assertion.expected());
        String normalized;
        try {
            normalized = ReadOnlySqlValidator.validateAndNormalize(sql);
        } catch (IllegalArgumentException e) {
            return new OutcomeEvidence.DbCheckEvidence(name, sql, mode, expected,
                    null, null, "invalid SQL: " + e.getMessage());
        }
        try {
            QueryResult result = jdbcTemplate.execute((ConnectionCallback<QueryResult>) conn -> {
                boolean previousReadOnly = conn.isReadOnly();
                boolean previousAutoCommit = conn.getAutoCommit();
                try {
                    try {
                        conn.setReadOnly(true);
                    } catch (Exception ignored) {
                        // Some drivers/connections do not support toggling read-only; the
                        // SQL validator still prevents writes.
                    }
                    conn.setAutoCommit(false);
                    try (Statement statement = conn.createStatement()) {
                        statement.setMaxRows(Math.max(1, maxRows));
                        statement.setQueryTimeout(Math.max(1, timeoutSeconds));
                        try (ResultSet rs = statement.executeQuery(normalized)) {
                            ResultSetMetaData meta = rs.getMetaData();
                            int columns = meta == null ? 0 : meta.getColumnCount();
                            List<Object[]> rows = new ArrayList<>();
                            while (rows.size() < Math.max(1, maxRows) && rs.next()) {
                                Object[] row = new Object[Math.max(1, columns)];
                                for (int i = 0; i < row.length; i++) {
                                    row[i] = rs.getObject(i + 1);
                                }
                                rows.add(row);
                            }
                            return new QueryResult(rows);
                        }
                    }
                } finally {
                    try {
                        conn.rollback();
                    } catch (Exception ignored) {
                        // best-effort rollback of a read-only query
                    }
                    try {
                        conn.setAutoCommit(previousAutoCommit);
                    } catch (Exception ignored) {
                        // ignore
                    }
                    try {
                        conn.setReadOnly(previousReadOnly);
                    } catch (Exception ignored) {
                        // ignore
                    }
                }
            });
            List<Object[]> rows = result == null ? List.of() : result.rows();
            String scalar = null;
            long rowCount = rows.size();
            if (!rows.isEmpty()) {
                Object[] first = rows.get(0);
                scalar = first.length == 0 || first[0] == null ? null : String.valueOf(first[0]);
            }
            return new OutcomeEvidence.DbCheckEvidence(name, sql, mode, expected,
                    scalar, rowCount, null);
        } catch (Exception e) {
            return new OutcomeEvidence.DbCheckEvidence(name, sql, mode, expected,
                    null, null, "query failed: " + rootMessage(e));
        }
    }

    private record QueryResult(List<Object[]> rows) {
    }

    private static String rootMessage(Throwable t) {
        Throwable cur = t;
        while (cur.getCause() != null && cur.getCause() != cur) {
            cur = cur.getCause();
        }
        return cur.getMessage() == null ? cur.getClass().getSimpleName() : cur.getMessage();
    }
}
