package uct8086.ai.rag.knowledge;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.test.util.ReflectionTestUtils;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.observability.TraceRecorder;

import java.sql.ResultSet;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import uct8086.ai.rag.model.KnowledgeIngestCommand;
import uct8086.ai.rag.model.KnowledgeIngestResult;
import uct8086.ai.rag.model.KnowledgeValidationException;
import uct8086.ai.rag.model.LegacyMigrationResult;
import uct8086.ai.rag.persistence.KnowledgeDocumentEntity;
import uct8086.ai.rag.persistence.KnowledgeRepository;

/**
 * Verifies the legacy {@code public.vector_store} knowledge migration: filtering SQL,
 * metadata parsing/title fallback, dedupe, dryRun, error handling and legacy-row cleanup.
 */
class LegacyKnowledgeMigratorTest {

    private JdbcTemplate jdbcTemplate;
    private VectorStore pgVectorStore;
    private KnowledgeIngestService ingestService;
    private KnowledgeRepository repository;
    private HarnessProperties properties;
    private TraceRecorder traceRecorder;
    private LegacyKnowledgeMigrator migrator;

    @BeforeEach
    void setUp() {
        jdbcTemplate = mock(JdbcTemplate.class);
        pgVectorStore = mock(VectorStore.class);
        ingestService = mock(KnowledgeIngestService.class);
        repository = mock(KnowledgeRepository.class);
        properties = new HarnessProperties();
        traceRecorder = mock(TraceRecorder.class);
        migrator = new LegacyKnowledgeMigrator(jdbcTemplate, pgVectorStore, ingestService,
                repository, properties, new ObjectMapper());
        ReflectionTestUtils.setField(migrator, "traceRecorder", traceRecorder);
    }

    private static LegacyKnowledgeMigrator.LegacyRow row(String id, String content, String metadata) {
        return new LegacyKnowledgeMigrator.LegacyRow(id, content, metadata);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private void stubRows(LegacyKnowledgeMigrator.LegacyRow... rows) {
        doReturn(Arrays.asList(rows)).when(jdbcTemplate)
                .query(anyString(), any(Object[].class), any(RowMapper.class));
    }

    private static KnowledgeIngestResult ingestOk() {
        return new KnowledgeIngestResult(true, "doc-1", 2, "Doc", false, "active",
                null, "docs", "shared");
    }

    private static String hashOf(String content) {
        return KnowledgeIngestService.sha256(KnowledgeIngestService.normalizeContent(content));
    }

    @Test
    void selectSqlExcludesMemoryAndKnowledgeAndIsParameterized() throws Exception {
        stubRows();

        migrator.migrate(null, false);

        assertThat(LegacyKnowledgeMigrator.LEGACY_SELECT_SQL)
                .contains("FROM public.vector_store")
                .contains("COALESCE(metadata->>'type','') NOT IN ('memory','knowledge')")
                .contains("ORDER BY id LIMIT ?");
        assertThat(LegacyKnowledgeMigrator.LEGACY_SELECT_SQL).doesNotContain("'memory','knowledge','");
        ArgumentCaptor<Object[]> argsCaptor = ArgumentCaptor.forClass(Object[].class);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<RowMapper<LegacyKnowledgeMigrator.LegacyRow>> mapperCaptor =
                ArgumentCaptor.forClass(RowMapper.class);
        verify(jdbcTemplate).query(eq(LegacyKnowledgeMigrator.LEGACY_SELECT_SQL),
                argsCaptor.capture(), mapperCaptor.capture());
        assertThat(argsCaptor.getValue()).containsExactly(100);

        ResultSet rs = mock(ResultSet.class);
        when(rs.getString("id")).thenReturn("id-1");
        when(rs.getString("content")).thenReturn("content");
        when(rs.getString("metadata")).thenReturn("{}");
        LegacyKnowledgeMigrator.LegacyRow mapped = mapperCaptor.getValue().mapRow(rs, 0);
        assertThat(mapped).isEqualTo(row("id-1", "content", "{}"));
    }

    @Test
    void migratesRowWithMetadataAndDeletesLegacyRow() {
        String content = "hello legacy knowledge";
        stubRows(row("id-1", content,
                "{\"title\":\"Legacy Doc\",\"collection\":\"docs\",\"source\":\"wiki\","
                        + "\"author\":\"alice\",\"type\":\"knowledge_old\",\"userId\":99}"));
        when(repository.findActiveByContentHash(hashOf(content))).thenReturn(null);
        when(ingestService.ingestLegacy(any(KnowledgeIngestCommand.class))).thenReturn(ingestOk());

        LegacyMigrationResult result = migrator.migrate(null, false);

        assertThat(result.ok()).isTrue();
        assertThat(result.dryRun()).isFalse();
        assertThat(result.scanned()).isEqualTo(1);
        assertThat(result.migrated()).isEqualTo(1);
        assertThat(result.duplicate()).isZero();
        assertThat(result.skippedEmpty()).isZero();
        assertThat(result.failed()).isZero();
        assertThat(result.deletedLegacy()).isEqualTo(1);
        assertThat(result.errors()).isEmpty();

        ArgumentCaptor<KnowledgeIngestCommand> commandCaptor =
                ArgumentCaptor.forClass(KnowledgeIngestCommand.class);
        verify(ingestService).ingestLegacy(commandCaptor.capture());
        KnowledgeIngestCommand command = commandCaptor.getValue();
        assertThat(command.content()).isEqualTo(content);
        assertThat(command.title()).isEqualTo("Legacy Doc");
        assertThat(command.collection()).isEqualTo("docs");
        assertThat(command.visibility()).isEqualTo("shared");
        assertThat(command.sourceType()).isEqualTo("legacy");
        assertThat(command.sourceRef()).isEqualTo("wiki");
        assertThat(command.metadata()).containsEntry("author", "alice");

        verify(pgVectorStore).delete(List.of("id-1"));
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> attrsCaptor = ArgumentCaptor.forClass(Map.class);
        verify(traceRecorder).record(eq(LegacyKnowledgeMigrator.STAGE), eq("migrate"),
                eq("ok"), anyLong(), attrsCaptor.capture());
        assertThat(attrsCaptor.getValue())
                .containsEntry("scanned", 1)
                .containsEntry("migrated", 1)
                .containsEntry("duplicate", 0)
                .containsEntry("skippedEmpty", 0)
                .containsEntry("failed", 0)
                .containsEntry("deletedLegacy", 1)
                .containsEntry("dryRun", false)
                .containsEntry("status", "ok")
                .containsKey("durationMs");
    }

    @Test
    void metadataParsingAndTitleFallbackHandlesInvalidJsonAndMissingKeys() {
        String content = "some legacy body";
        stubRows(
                row("12345678-aaaa-bbbb-cccc-dddd", content, "not-json"),
                row("abcdefgh9999", "other body",
                        "{\"title\":\"  \",\"name\":\"Name Title\",\"kb\":\"kb-collection\","
                                + "\"url\":\"https://example.com/x\",\"filename\":\"file.md\"}"));
        when(repository.findActiveByContentHash(anyString())).thenReturn(null);
        when(ingestService.ingestLegacy(any(KnowledgeIngestCommand.class))).thenReturn(ingestOk());

        LegacyMigrationResult result = migrator.migrate(null, false);

        assertThat(result.migrated()).isEqualTo(2);
        ArgumentCaptor<KnowledgeIngestCommand> captor =
                ArgumentCaptor.forClass(KnowledgeIngestCommand.class);
        verify(ingestService, org.mockito.Mockito.times(2)).ingestLegacy(captor.capture());
        List<KnowledgeIngestCommand> commands = captor.getAllValues();
        assertThat(commands.get(0).title()).isEqualTo("历史知识文档 12345678");
        assertThat(commands.get(0).collection()).isNull();
        assertThat(commands.get(0).sourceRef()).isNull();
        assertThat(commands.get(1).title()).isEqualTo("Name Title");
        assertThat(commands.get(1).collection()).isEqualTo("kb-collection");
        assertThat(commands.get(1).sourceRef()).isEqualTo("https://example.com/x");
    }

    @Test
    void dryRunReportsWouldMigrateWithoutWritingOrDeleting() {
        String content = "dry run content";
        stubRows(row("id-1", content, "{\"title\":\"T\"}"));
        when(repository.findActiveByContentHash(hashOf(content))).thenReturn(null);

        LegacyMigrationResult result = migrator.migrate(10, true);

        assertThat(result.ok()).isTrue();
        assertThat(result.dryRun()).isTrue();
        assertThat(result.scanned()).isEqualTo(1);
        assertThat(result.migrated()).isEqualTo(1);
        assertThat(result.deletedLegacy()).isZero();
        verifyNoInteractions(ingestService);
        verifyNoInteractions(pgVectorStore);
    }

    @Test
    void emptyContentIsSkippedAndOldRowIsDeletedButDeleteFailureTolerated() {
        stubRows(row("empty-1", "   \n  ", "{}"), row("empty-2", null, "{}"));
        doThrow(new RuntimeException("pg down")).when(pgVectorStore).delete(List.of("empty-2"));

        LegacyMigrationResult result = migrator.migrate(null, false);

        assertThat(result.ok()).isTrue();
        assertThat(result.scanned()).isEqualTo(2);
        assertThat(result.skippedEmpty()).isEqualTo(2);
        assertThat(result.migrated()).isZero();
        assertThat(result.deletedLegacy()).isEqualTo(1);
        assertThat(result.errors()).hasSize(1);
        assertThat(result.errors().get(0).legacyId()).isEqualTo("empty-2");
        assertThat(result.errors().get(0).error()).contains("删除旧行失败");
        verify(pgVectorStore).delete(List.of("empty-1"));
        verifyNoInteractions(ingestService);
    }

    @Test
    void duplicateContentIsSkippedWithoutIngestAndOldRowDeleted() {
        String content = "existing content";
        KnowledgeDocumentEntity existing = new KnowledgeDocumentEntity();
        existing.setId("doc-existing");
        stubRows(row("legacy-1", content, "{}"));
        when(repository.findActiveByContentHash(hashOf(content))).thenReturn(existing);

        LegacyMigrationResult result = migrator.migrate(null, false);

        assertThat(result.ok()).isTrue();
        assertThat(result.duplicate()).isEqualTo(1);
        assertThat(result.migrated()).isZero();
        assertThat(result.deletedLegacy()).isEqualTo(1);
        verifyNoInteractions(ingestService);
        verify(pgVectorStore).delete(List.of("legacy-1"));
    }

    @Test
    void ingestFailureKeepsLegacyRowAndRecordsError() {
        String content = "will fail";
        stubRows(row("legacy-fail", content, "{}"));
        when(repository.findActiveByContentHash(hashOf(content))).thenReturn(null);
        when(ingestService.ingestLegacy(any(KnowledgeIngestCommand.class)))
                .thenReturn(KnowledgeIngestResult.failure("vector down"));

        LegacyMigrationResult result = migrator.migrate(null, false);

        assertThat(result.ok()).isTrue();
        assertThat(result.failed()).isEqualTo(1);
        assertThat(result.migrated()).isZero();
        assertThat(result.deletedLegacy()).isZero();
        assertThat(result.errors()).hasSize(1);
        assertThat(result.errors().get(0).legacyId()).isEqualTo("legacy-fail");
        assertThat(result.errors().get(0).error()).isEqualTo("vector down");
        verifyNoInteractions(pgVectorStore);
    }

    @Test
    void ingestExceptionKeepsLegacyRowAndDoesNotRollBackOtherRows() {
        String okContent = "good content";
        String badContent = "bad content";
        stubRows(row("legacy-good", okContent, "{}"), row("legacy-bad", badContent, "{}"));
        when(repository.findActiveByContentHash(anyString())).thenReturn(null);
        when(ingestService.ingestLegacy(any(KnowledgeIngestCommand.class)))
                .thenAnswer(invocation -> {
                    KnowledgeIngestCommand command = invocation.getArgument(0);
                    if (command.content().contains("bad")) {
                        throw new RuntimeException("db exploded");
                    }
                    return ingestOk();
                });

        LegacyMigrationResult result = migrator.migrate(null, false);

        assertThat(result.migrated()).isEqualTo(1);
        assertThat(result.failed()).isEqualTo(1);
        assertThat(result.deletedLegacy()).isEqualTo(1);
        assertThat(result.errors()).hasSize(1);
        assertThat(result.errors().get(0).legacyId()).isEqualTo("legacy-bad");
        assertThat(result.errors().get(0).error()).contains("db exploded");
        verify(pgVectorStore).delete(List.of("legacy-good"));
        verify(pgVectorStore, never()).delete(List.of("legacy-bad"));
    }

    @Test
    void deleteFailureAfterIngestKeepsMigrationAndRecordsError() {
        String content = "delete fails";
        stubRows(row("legacy-del", content, "{}"));
        when(repository.findActiveByContentHash(hashOf(content))).thenReturn(null);
        when(ingestService.ingestLegacy(any(KnowledgeIngestCommand.class))).thenReturn(ingestOk());
        doThrow(new RuntimeException("pg delete failed")).when(pgVectorStore).delete(List.of("legacy-del"));

        LegacyMigrationResult result = migrator.migrate(null, false);

        assertThat(result.ok()).isTrue();
        assertThat(result.migrated()).isEqualTo(1);
        assertThat(result.deletedLegacy()).isZero();
        assertThat(result.errors()).hasSize(1);
        assertThat(result.errors().get(0).error()).contains("删除旧行失败");
    }

    @Test
    void errorsListIsCappedAtTwenty() {
        LegacyKnowledgeMigrator.LegacyRow[] rows = new LegacyKnowledgeMigrator.LegacyRow[25];
        for (int i = 0; i < rows.length; i++) {
            rows[i] = row("legacy-" + i, "content-" + i, "{}");
        }
        stubRows(rows);
        when(repository.findActiveByContentHash(anyString())).thenReturn(null);
        when(ingestService.ingestLegacy(any(KnowledgeIngestCommand.class)))
                .thenThrow(new RuntimeException("always fails"));

        LegacyMigrationResult result = migrator.migrate(null, false);

        assertThat(result.failed()).isEqualTo(25);
        assertThat(result.errors()).hasSize(LegacyKnowledgeMigrator.MAX_ERRORS);
    }

    @Test
    void limitDefaultsToConfiguredBatchAndIsClampedTo500() {
        stubRows();
        properties.getRag().setLegacyMigrationBatchSize(30);

        migrator.migrate(null, false);
        ArgumentCaptor<Object[]> argsCaptor = ArgumentCaptor.forClass(Object[].class);
        verify(jdbcTemplate, org.mockito.Mockito.times(1)).query(
                eq(LegacyKnowledgeMigrator.LEGACY_SELECT_SQL), argsCaptor.capture(), any(RowMapper.class));
        assertThat(argsCaptor.getValue()).containsExactly(30);

        migrator.migrate(1000, false);
        verify(jdbcTemplate, org.mockito.Mockito.times(2)).query(
                eq(LegacyKnowledgeMigrator.LEGACY_SELECT_SQL), argsCaptor.capture(), any(RowMapper.class));
        assertThat(argsCaptor.getValue()).containsExactly(500);

        assertThatThrownBy(() -> migrator.migrate(0, false))
                .isInstanceOf(KnowledgeValidationException.class);
        assertThatThrownBy(() -> migrator.migrate(-5, false))
                .isInstanceOf(KnowledgeValidationException.class);
        verify(jdbcTemplate, org.mockito.Mockito.times(2)).query(
                eq(LegacyKnowledgeMigrator.LEGACY_SELECT_SQL), any(Object[].class), any(RowMapper.class));
    }

    @Test
    void unavailableJdbcTemplateOrQueryFailureReturnsOkFalse() {
        LegacyKnowledgeMigrator noJdbc = new LegacyKnowledgeMigrator(
                null, pgVectorStore, ingestService, repository, properties, new ObjectMapper());
        LegacyMigrationResult unavailable = noJdbc.migrate(null, false);
        assertThat(unavailable.ok()).isFalse();
        assertThat(unavailable.error()).isNotBlank();
        assertThat(unavailable.toResponseMap())
                .containsEntry("ok", false)
                .containsKey("error")
                .doesNotContainKey("scanned");

        doThrow(new RuntimeException("connection refused")).when(jdbcTemplate)
                .query(anyString(), any(Object[].class), any(RowMapper.class));
        LegacyMigrationResult queryFailed = migrator.migrate(null, false);
        assertThat(queryFailed.ok()).isFalse();
        assertThat(queryFailed.error()).contains("查询旧向量表失败").contains("connection refused");
        assertThat(queryFailed.toResponseMap()).containsEntry("ok", false);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> attrsCaptor = ArgumentCaptor.forClass(Map.class);
        verify(traceRecorder).record(eq(LegacyKnowledgeMigrator.STAGE), eq("migrate"),
                eq("error"), anyLong(), attrsCaptor.capture());
        assertThat(attrsCaptor.getValue())
                .containsEntry("status", "error")
                .containsKey("error");
    }

    @Test
    void missingVectorStoreStillMigratesButRecordsDeleteError() {
        LegacyKnowledgeMigrator noVector = new LegacyKnowledgeMigrator(
                jdbcTemplate, null, ingestService, repository, properties, new ObjectMapper());
        String content = "no vector store";
        stubRows(row("legacy-1", content, "{}"));
        when(repository.findActiveByContentHash(hashOf(content))).thenReturn(null);
        when(ingestService.ingestLegacy(any(KnowledgeIngestCommand.class))).thenReturn(ingestOk());

        LegacyMigrationResult result = noVector.migrate(null, false);

        assertThat(result.ok()).isTrue();
        assertThat(result.migrated()).isEqualTo(1);
        assertThat(result.deletedLegacy()).isZero();
        assertThat(result.errors()).hasSize(1);
        assertThat(result.errors().get(0).error()).contains("旧向量存储不可用");
    }

    @Test
    void responseMapMatchesHttpContract() {
        stubRows(row("id-1", "content", "{\"title\":\"T\"}"));
        when(repository.findActiveByContentHash(anyString())).thenReturn(null);
        when(ingestService.ingestLegacy(any(KnowledgeIngestCommand.class))).thenReturn(ingestOk());

        Map<String, Object> map = migrator.migrate(null, false).toResponseMap();

        assertThat(map.keySet()).containsExactly("ok", "dryRun", "scanned", "migrated",
                "duplicate", "skippedEmpty", "failed", "deletedLegacy", "errors");
        assertThat(map).containsEntry("ok", true).containsEntry("migrated", 1);
        assertThat(map.get("errors")).isInstanceOf(List.class);
    }
}
