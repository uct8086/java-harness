package uct8086.ai.eval.runner;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import uct8086.ai.eval.model.EvalCase.DbQueryAssertion;
import uct8086.ai.eval.model.OutcomeEvidence;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class JdbcOutcomeDbClientTest {

    @Test
    void executesReadOnlyQueryWithTimeoutMaxRowsAndRollback() throws Exception {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        Connection conn = mock(Connection.class);
        Statement statement = mock(Statement.class);
        ResultSet rs = mock(ResultSet.class);
        ResultSetMetaData meta = mock(ResultSetMetaData.class);
        when(conn.isReadOnly()).thenReturn(false);
        when(conn.getAutoCommit()).thenReturn(true);
        when(conn.createStatement()).thenReturn(statement);
        when(statement.executeQuery(anyString())).thenReturn(rs);
        when(rs.getMetaData()).thenReturn(meta);
        when(meta.getColumnCount()).thenReturn(1);
        when(rs.next()).thenReturn(true, false);
        when(rs.getObject(1)).thenReturn(3L);
        when(jdbc.execute(any(ConnectionCallback.class))).thenAnswer(inv -> {
            ConnectionCallback<?> cb = inv.getArgument(0);
            return cb.doInConnection(conn);
        });

        JdbcOutcomeDbClient client = new JdbcOutcomeDbClient(jdbc);
        DbQueryAssertion q = new DbQueryAssertion("count",
                "SELECT COUNT(*) FROM harness_session", 3, "scalar");
        OutcomeEvidence.DbCheckEvidence result = client.execute(q, 50, 7);

        assertThat(result.error()).isNull();
        assertThat(result.scalar()).isEqualTo("3");
        assertThat(result.rowCount()).isEqualTo(1L);
        assertThat(result.expected()).isEqualTo("3");
        verify(statement).setMaxRows(50);
        verify(statement).setQueryTimeout(7);
        verify(conn).setReadOnly(true);
        verify(conn).setAutoCommit(false);
        verify(conn).rollback();
        verify(conn).setReadOnly(false);
    }

    @Test
    void invalidSqlIsRejectedWithoutTouchingJdbcTemplate() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        JdbcOutcomeDbClient client = new JdbcOutcomeDbClient(jdbc);
        DbQueryAssertion q = new DbQueryAssertion("bad", "DELETE FROM harness_session", 0, "scalar");

        OutcomeEvidence.DbCheckEvidence result = client.execute(q, 10, 5);

        assertThat(result.error()).contains("invalid SQL").contains("DELETE");
        verify(jdbc, never()).execute(any(ConnectionCallback.class));
        verify(jdbc, never()).execute(anyString());
    }

    @Test
    void queryExceptionIsReturnedAsCheckError() throws Exception {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        Connection conn = mock(Connection.class);
        when(conn.isReadOnly()).thenReturn(true);
        when(conn.getAutoCommit()).thenReturn(true);
        when(conn.createStatement()).thenThrow(new SQLException("syntax error near 'bad'"));
        when(jdbc.execute(any(ConnectionCallback.class))).thenAnswer(inv -> {
            ConnectionCallback<?> cb = inv.getArgument(0);
            return cb.doInConnection(conn);
        });
        JdbcOutcomeDbClient client = new JdbcOutcomeDbClient(jdbc);
        DbQueryAssertion q = new DbQueryAssertion("bad", "SELECT bad FROM nowhere", 1, "scalar");

        OutcomeEvidence.DbCheckEvidence result = client.execute(q, 10, 5);

        assertThat(result.error()).contains("query failed").contains("syntax error");
        assertThat(result.scalar()).isNull();
    }
}
