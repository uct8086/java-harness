package uct8086.ai.mcp.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import uct8086.ai.common.model.McpServerConfig;
import uct8086.ai.core.config.HarnessProperties;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import uct8086.ai.mcp.persistence.McpServerEntity;
import uct8086.ai.mcp.persistence.McpServerMapper;

class McpConfigManagerTest {

    @TempDir
    Path tempDir;

    private McpServerMapper mapper;
    private McpConfigManager manager;

    @BeforeEach
    void setUp() {
        mapper = mock(McpServerMapper.class);
        ObjectMapper objectMapper = new ObjectMapper();
        HarnessProperties properties = new HarnessProperties();
        properties.setWorkingDirectory(tempDir.toString());
        manager = new McpConfigManager(properties, mapper, objectMapper);
    }

    private static McpServerEntity entity(String id, String name, Long userId,
                                          String argsJson, String url, boolean enabled) {
        McpServerEntity e = new McpServerEntity();
        e.setId(id);
        e.setUserId(userId);
        e.setName(name);
        e.setType("streamable-http");
        e.setCommand(null);
        e.setArgsJson(argsJson);
        e.setUrl(url);
        e.setEnabled(enabled);
        e.setCreatedAt(LocalDateTime.now().minusDays(1));
        e.setUpdatedAt(LocalDateTime.now().minusDays(1));
        return e;
    }

    private Path writeLegacyFile(long userId, String json) throws IOException {
        Path dir = tempDir.resolve(".uct8086").resolve("mcp-servers");
        Files.createDirectories(dir);
        Path file = dir.resolve(userId + ".json");
        Files.writeString(file, json);
        return file;
    }

    private static final String LEGACY_TWO_CONFIGS = """
            [
              {
                "id": "5f1ffb27",
                "name": "Quant db mcp",
                "type": "streamable-http",
                "command": null,
                "args": ["--flag"],
                "url": "http://localhost:9083/mcp",
                "enabled": true
              },
              {
                "id": "legacy02",
                "name": "Old SSE",
                "type": "sse",
                "command": "node",
                "args": [],
                "url": "http://localhost:8082/sse",
                "enabled": false
              }
            ]
            """;

    // ---- CRUD ----

    @Test
    void saveInsertsNewConfigAndSerializesArgs() {
        when(mapper.findByUserIdAndId(7L, "srv1")).thenReturn(null);
        McpServerConfig config = new McpServerConfig("srv1", "Quant db mcp", "streamable-http", null,
                List.of("--port", "9083"), "http://localhost:9083/mcp", true);

        McpServerConfig saved = manager.save(7L, config);

        assertThat(saved).isEqualTo(config);
        ArgumentCaptor<McpServerEntity> captor = ArgumentCaptor.forClass(McpServerEntity.class);
        verify(mapper).insert(captor.capture());
        verify(mapper, never()).updateById(any(McpServerEntity.class));
        McpServerEntity inserted = captor.getValue();
        assertThat(inserted.getId()).isEqualTo("srv1");
        assertThat(inserted.getUserId()).isEqualTo(7L);
        assertThat(inserted.getName()).isEqualTo("Quant db mcp");
        assertThat(inserted.getType()).isEqualTo("streamable-http");
        assertThat(inserted.getCommand()).isNull();
        assertThat(inserted.getArgsJson()).isEqualTo("[\"--port\",\"9083\"]");
        assertThat(inserted.getUrl()).isEqualTo("http://localhost:9083/mcp");
        assertThat(inserted.getEnabled()).isTrue();
        assertThat(inserted.getCreatedAt()).isNotNull();
        assertThat(inserted.getUpdatedAt()).isEqualTo(inserted.getCreatedAt());
    }

    @Test
    void saveUpdatesExistingPreservingCreatedAtAndRefreshingUpdatedAt() {
        LocalDateTime createdAt = LocalDateTime.now().minusDays(2);
        McpServerEntity existing = new McpServerEntity();
        existing.setId("srv1");
        existing.setUserId(7L);
        existing.setName("Old name");
        existing.setType("streamable-http");
        existing.setArgsJson("[]");
        existing.setUrl("http://old/mcp");
        existing.setEnabled(true);
        existing.setCreatedAt(createdAt);
        existing.setUpdatedAt(createdAt);
        when(mapper.findByUserIdAndId(7L, "srv1")).thenReturn(existing);

        McpServerConfig config = new McpServerConfig("srv1", "Renamed", "", "cmd",
                List.of("a"), "http://new/mcp", false);

        McpServerConfig saved = manager.save(7L, config);

        assertThat(saved.name()).isEqualTo("Renamed");
        assertThat(saved.type()).isEqualTo("streamable-http");
        ArgumentCaptor<McpServerEntity> captor = ArgumentCaptor.forClass(McpServerEntity.class);
        verify(mapper).updateById(captor.capture());
        verify(mapper, never()).insert(any(McpServerEntity.class));
        McpServerEntity updated = captor.getValue();
        assertThat(updated.getId()).isEqualTo("srv1");
        assertThat(updated.getUserId()).isEqualTo(7L);
        assertThat(updated.getName()).isEqualTo("Renamed");
        assertThat(updated.getCommand()).isEqualTo("cmd");
        assertThat(updated.getArgsJson()).isEqualTo("[\"a\"]");
        assertThat(updated.getUrl()).isEqualTo("http://new/mcp");
        assertThat(updated.getEnabled()).isFalse();
        assertThat(updated.getCreatedAt()).isEqualTo(createdAt);
        assertThat(updated.getUpdatedAt()).isAfter(createdAt);
    }

    @Test
    void saveGeneratesEightCharIdWhenMissingAndDefaultsTypeAndArgs() {
        when(mapper.findByUserIdAndId(eq(7L), anyString())).thenReturn(null);
        McpServerConfig config = new McpServerConfig(null, "No id", null, null, null,
                "http://localhost:9/mcp", true);

        McpServerConfig saved = manager.save(7L, config);

        assertThat(saved.id()).isNotNull().hasSize(8);
        assertThat(saved.type()).isEqualTo("streamable-http");
        assertThat(saved.args()).isEmpty();
        ArgumentCaptor<McpServerEntity> captor = ArgumentCaptor.forClass(McpServerEntity.class);
        verify(mapper).insert(captor.capture());
        McpServerEntity inserted = captor.getValue();
        assertThat(inserted.getId()).isEqualTo(saved.id());
        assertThat(inserted.getType()).isEqualTo("streamable-http");
        assertThat(inserted.getArgsJson()).isEqualTo("[]");
    }

    @Test
    void savePropagatesDbWriteFailureInsteadOfSilentlySucceeding() {
        when(mapper.findByUserIdAndId(7L, "srv1")).thenReturn(null);
        when(mapper.insert(any(McpServerEntity.class))).thenThrow(
                new RuntimeException("Table 'harness_mcp_server' doesn't exist"));

        McpServerConfig config = new McpServerConfig("srv1", "Quant db mcp", "streamable-http",
                null, List.of(), "http://localhost:9083/mcp", true);

        assertThatThrownBy(() -> manager.save(7L, config))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Failed to save MCP server config")
                .hasCauseInstanceOf(RuntimeException.class);
    }

    @Test
    void listAllSortsByNameAndFallsBackForNullOrInvalidArgs() {
        McpServerEntity zebra = entity("3", "zebra", 7L, "[\"x\"]", "http://z/mcp", true);
        McpServerEntity alpha = entity("1", "alpha", 7L, null, "http://a/mcp", true);
        McpServerEntity beta = entity("2", "beta", 7L, "not-json", "http://b/mcp", false);
        when(mapper.findByUserIdOrderByNameAsc(7L)).thenReturn(List.of(zebra, beta, alpha));

        List<McpServerConfig> configs = manager.listAll(7L);

        assertThat(configs).extracting(McpServerConfig::name)
                .containsExactly("alpha", "beta", "zebra");
        assertThat(configs.get(0).args()).isEmpty();
        assertThat(configs.get(1).args()).isEmpty();
        assertThat(configs.get(1).enabled()).isFalse();
        assertThat(configs.get(2).args()).containsExactly("x");
        verify(mapper).findByUserIdOrderByNameAsc(7L);
        verify(mapper, never()).findByUserIdOrderByNameAsc(8L);
    }

    @Test
    void getAndDeleteAreScopedByUserId() {
        McpServerEntity seeded = entity("srv1", "Quant db mcp", 7L, "[]",
                "http://localhost:9083/mcp", true);
        when(mapper.findByUserIdAndId(7L, "srv1")).thenReturn(seeded);
        when(mapper.findByUserIdAndId(8L, "srv1")).thenReturn(null);
        when(mapper.deleteByUserIdAndId(7L, "srv1")).thenReturn(1);
        when(mapper.deleteByUserIdAndId(8L, "srv1")).thenReturn(0);

        assertThat(manager.get(7L, "srv1")).isPresent()
                .get().extracting(McpServerConfig::name).isEqualTo("Quant db mcp");
        assertThat(manager.get(8L, "srv1")).isEmpty();
        assertThat(manager.get(7L, "missing")).isEmpty();

        assertThat(manager.delete(7L, "srv1")).isTrue();
        assertThat(manager.delete(8L, "srv1")).isFalse();
        assertThat(manager.delete(7L, "missing")).isFalse();
        verify(mapper).findByUserIdAndId(8L, "srv1");
        verify(mapper).deleteByUserIdAndId(8L, "srv1");
    }

    // ---- Legacy JSON import ----

    @Test
    void legacyImportImportsWhenUserHasNoDbConfigs() throws IOException {
        Path legacyFile = writeLegacyFile(3L, LEGACY_TWO_CONFIGS);
        when(mapper.findByUserIdOrderByNameAsc(3L)).thenReturn(List.of());
        when(mapper.findByUserIdAndId(eq(3L), anyString())).thenReturn(null);

        manager.migrateLegacyConfigs();

        ArgumentCaptor<McpServerEntity> captor = ArgumentCaptor.forClass(McpServerEntity.class);
        verify(mapper, times(2)).insert(captor.capture());
        List<McpServerEntity> inserted = captor.getAllValues();
        assertThat(inserted).extracting(McpServerEntity::getId)
                .containsExactly("5f1ffb27", "legacy02");
        assertThat(inserted).allMatch(e -> e.getUserId().equals(3L));

        McpServerEntity quant = inserted.stream()
                .filter(e -> e.getId().equals("5f1ffb27")).findFirst().orElseThrow();
        assertThat(quant.getName()).isEqualTo("Quant db mcp");
        assertThat(quant.getType()).isEqualTo("streamable-http");
        assertThat(quant.getCommand()).isNull();
        assertThat(quant.getArgsJson()).isEqualTo("[\"--flag\"]");
        assertThat(quant.getUrl()).isEqualTo("http://localhost:9083/mcp");
        assertThat(quant.getEnabled()).isTrue();
        assertThat(quant.getCreatedAt()).isNotNull();
        assertThat(quant.getUpdatedAt()).isNotNull();

        McpServerEntity sse = inserted.stream()
                .filter(e -> e.getId().equals("legacy02")).findFirst().orElseThrow();
        assertThat(sse.getType()).isEqualTo("sse");
        assertThat(sse.getCommand()).isEqualTo("node");
        assertThat(sse.getArgsJson()).isEqualTo("[]");
        assertThat(sse.getEnabled()).isFalse();

        // Legacy files are read-only: kept untouched for data safety.
        assertThat(Files.exists(legacyFile)).isTrue();
        assertThat(Files.readString(legacyFile)).isEqualTo(LEGACY_TWO_CONFIGS);
    }

    @Test
    void legacyImportSkipsWhenDbAlreadyHasConfigs() throws IOException {
        writeLegacyFile(3L, LEGACY_TWO_CONFIGS);
        when(mapper.findByUserIdOrderByNameAsc(3L)).thenReturn(List.of(
                entity("existing", "Existing", 3L, "[]", "http://existing/mcp", true)));

        manager.migrateLegacyConfigs();

        verify(mapper, never()).insert(any(McpServerEntity.class));
        verify(mapper, never()).updateById(any(McpServerEntity.class));
    }

    @Test
    void legacyImportIsIdempotentAcrossRepeatedCalls() throws IOException {
        writeLegacyFile(3L, LEGACY_TWO_CONFIGS);
        when(mapper.findByUserIdOrderByNameAsc(3L)).thenReturn(List.of());
        when(mapper.findByUserIdAndId(eq(3L), anyString())).thenReturn(null);

        manager.migrateLegacyConfigs();
        manager.migrateLegacyConfigs();

        verify(mapper, times(2)).insert(any(McpServerEntity.class));
        verify(mapper, times(1)).findByUserIdOrderByNameAsc(3L);
    }

    @Test
    void legacyImportHandlesMissingDirectoryWithoutFailing() {
        assertThatCode(() -> manager.migrateLegacyConfigs()).doesNotThrowAnyException();
        verifyNoInteractions(mapper);
    }

    @Test
    void legacyImportIgnoresInvalidAndNonNumericFiles() throws IOException {
        writeLegacyFile(3L, "{ not valid json");
        writeLegacyFile(4L, "{\"not\":\"a list\"}");
        Path dir = tempDir.resolve(".uct8086").resolve("mcp-servers");
        Files.writeString(dir.resolve("not-a-user.json"), LEGACY_TWO_CONFIGS);

        assertThatCode(() -> manager.migrateLegacyConfigs()).doesNotThrowAnyException();

        verifyNoInteractions(mapper);
    }

    @Test
    void legacyImportDbFailureDoesNotFailStartupAndRetriesOnceOnFirstRead() throws IOException {
        writeLegacyFile(3L, LEGACY_TWO_CONFIGS);
        when(mapper.findByUserIdOrderByNameAsc(3L))
                .thenThrow(new RuntimeException("Table 'harness_mcp_server' doesn't exist"))
                .thenReturn(List.of())
                .thenReturn(List.of());
        when(mapper.findByUserIdAndId(eq(3L), anyString())).thenReturn(null);

        assertThatCode(() -> manager.migrateLegacyConfigs()).doesNotThrowAnyException();
        verify(mapper, never()).insert(any(McpServerEntity.class));

        // First listAll retries the pending legacy import once, then runs its own query.
        assertThat(manager.listAll(3L)).isEmpty();
        verify(mapper, times(2)).insert(any(McpServerEntity.class));

        // Subsequent reads do not import again.
        assertThat(manager.listAll(3L)).isEmpty();
        verify(mapper, times(2)).insert(any(McpServerEntity.class));
    }

    @Test
    void lazyLegacyMigrationRetryOnlyHappensOnceEvenWhenItFailsAgain() throws IOException {
        writeLegacyFile(3L, LEGACY_TWO_CONFIGS);
        when(mapper.findByUserIdOrderByNameAsc(3L))
                .thenThrow(new RuntimeException("no table"))   // startup attempt
                .thenThrow(new RuntimeException("no table"))   // lazy retry attempt
                .thenReturn(List.of());                        // normal listAll query

        assertThatCode(() -> manager.migrateLegacyConfigs()).doesNotThrowAnyException();
        assertThat(manager.listAll(3L)).isEmpty();
        assertThat(manager.listAll(3L)).isEmpty();

        verify(mapper, times(4)).findByUserIdOrderByNameAsc(3L);
        verify(mapper, never()).insert(any(McpServerEntity.class));
    }
}
