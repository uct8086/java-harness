package uct8086.ai.mcp.service;

import org.junit.jupiter.api.Test;
import uct8086.ai.common.model.McpServerConfig;
import uct8086.ai.core.config.HarnessProperties;

import java.io.IOException;
import java.net.ConnectException;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import uct8086.ai.mcp.config.McpConfigManager;

class McpConnectionManagerTest {

    @Test
    void describeErrorKeepsTopMessageAndAppendsRootCause() {
        RuntimeException error = new RuntimeException(
                "Client failed to initialize by explicit API call",
                new ConnectException("Connection refused"));

        String described = McpConnectionManager.describeError(error);

        assertThat(described)
                .contains("Client failed to initialize by explicit API call")
                .contains("ConnectException: Connection refused");
    }

    @Test
    void describeErrorWalksDeepCauseChain() {
        RuntimeException top = new RuntimeException(
                "Client failed to initialize by explicit API call",
                new IOException("HTTP connect failed", new ConnectException("Connection refused")));

        String described = McpConnectionManager.describeError(top);

        assertThat(described)
                .contains("Client failed to initialize by explicit API call")
                .contains("IOException: HTTP connect failed")
                .contains("ConnectException: Connection refused");
    }

    @Test
    void describeErrorHandlesNullErrorAndNullMessage() {
        assertThat(McpConnectionManager.describeError(null)).isEqualTo("unknown error");
        assertThat(McpConnectionManager.describeError(new RuntimeException()))
                .isEqualTo("RuntimeException");
    }

    @Test
    void describeErrorRedactsAuthorizationTokensAndSensitiveQueryParams() {
        RuntimeException error = new RuntimeException(
                "Client failed to initialize by explicit API call",
                new IllegalStateException("401 from http://localhost:9083/mcp?token=secret-query-token"
                        + " with Authorization: Bearer top-secret-token"));

        String described = McpConnectionManager.describeError(error);

        assertThat(described)
                .contains("Client failed to initialize by explicit API call")
                .contains("http://localhost:9083/mcp");
        assertThat(described)
                .doesNotContain("secret-query-token")
                .doesNotContain("top-secret-token");
    }

    @Test
    void sanitizeErrorTextRedactsCredentialsAndKeyValueSecrets() {
        String sanitized = McpConnectionManager.sanitizeErrorText(
                "call http://user:pass@localhost:9083/mcp?api_key=k1 failed password=p2 token=t3");

        assertThat(sanitized)
                .contains("localhost:9083/mcp")
                .doesNotContain("user:pass")
                .doesNotContain("k1")
                .doesNotContain("p2")
                .doesNotContain("t3");
    }

    @Test
    void refreshRecordsReadableConnectionErrorAndKeepsActiveCount() {
        McpConfigManager configManager = mock(McpConfigManager.class);
        HarnessProperties properties = new HarnessProperties();
        McpServerConfig bad = new McpServerConfig("srv1", "bad-server", "streamable-http",
                null, List.of(), "http://bad host/mcp", true);
        when(configManager.listAll(1L)).thenReturn(List.of(bad));

        McpConnectionManager connectionManager = new McpConnectionManager(configManager, properties);
        try {
            connectionManager.refresh(1L);

            assertThat(connectionManager.getActiveCount(1L)).isZero();
            Map<String, String> errors = connectionManager.getConnectionErrors(1L);
            assertThat(errors).containsKey("srv1");
            assertThat(errors.get("srv1")).contains("Illegal character in authority");
        } finally {
            connectionManager.destroy();
        }
    }
}
