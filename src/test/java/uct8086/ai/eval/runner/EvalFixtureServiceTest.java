package uct8086.ai.eval.runner;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import uct8086.ai.common.model.McpServerConfig;
import uct8086.ai.eval.model.EvalFixture;
import uct8086.ai.mcp.config.McpConfigManager;
import uct8086.ai.mcp.service.McpConnectionManager;
import uct8086.ai.memory.model.MemoryEntry;
import uct8086.ai.memory.service.MemoryService;
import uct8086.ai.rag.model.KnowledgeIngestCommand;
import uct8086.ai.rag.model.KnowledgeIngestResult;
import uct8086.ai.rag.knowledge.KnowledgeIngestService;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class EvalFixtureServiceTest {

    private MemoryService memoryService;
    private KnowledgeIngestService knowledgeService;
    private McpConfigManager mcpConfigManager;
    private McpConnectionManager mcpConnectionManager;
    private EvalFixtureService service;

    @BeforeEach
    void setUp() {
        memoryService = mock(MemoryService.class);
        knowledgeService = mock(KnowledgeIngestService.class);
        mcpConfigManager = mock(McpConfigManager.class);
        mcpConnectionManager = mock(McpConnectionManager.class);
        service = new EvalFixtureService(memoryService, knowledgeService,
                mcpConfigManager, mcpConnectionManager);
    }

    private static MemoryEntry savedMemory(String id, String content) {
        return new MemoryEntry(id, "fact", content, Instant.now(), Instant.now());
    }

    private static EvalFixture fullFixture() {
        return new EvalFixture(
                List.of(new EvalFixture.MemoryFixture("fact",
                        "截止2027年1月18号之前，我都还是星巴克中国任职", "fact", 3)),
                List.of(new EvalFixture.KnowledgeFixture("星巴克假期制度",
                        "星巴克中国年假 12.5 天", "hr", "private")),
                List.of(new EvalFixture.McpServerFixture("eval-stub", "streamable-http",
                        "http://host.docker.internal:9083/mcp", null, List.of(), true)),
                Map.of("input/task.txt", "hello", "nested/out/report.md", "report"));
    }

    @Test
    void seedsAndCleansMemoriesKnowledgeMcpAndWorkspaceFiles(@TempDir Path workspace) throws Exception {
        when(memoryService.listActive(99L)).thenReturn(List.of());
        when(memoryService.save(eq(99L), any(MemoryEntry.class), anyString(), isNull(), anyString()))
                .thenReturn(savedMemory("mem-1", "content"));
        when(knowledgeService.ingest(eq(99L), any(KnowledgeIngestCommand.class)))
                .thenReturn(new KnowledgeIngestResult(true, "doc-1", 2, "星巴克假期制度",
                        false, "active", null, "hr", "private"));
        when(mcpConfigManager.save(eq(99L), any(McpServerConfig.class)))
                .thenAnswer(inv -> inv.getArgument(1));

        EvalFixtureService.SeedOutcome seed = service.seed(99L, fullFixture(), workspace);

        assertThat(seed.ok()).isTrue();
        assertThat(seed.error()).isNull();
        assertThat(seed.memoryIds()).containsExactly("mem-1");
        assertThat(seed.knowledgeIds()).containsExactly("doc-1");
        assertThat(seed.mcpServerIds()).hasSize(1);
        assertThat(seed.mcpServerIds().get(0)).startsWith("eval-");
        assertThat(seed.workspaceFiles()).containsExactlyInAnyOrder(
                "input/task.txt", "nested/out/report.md");
        assertThat(Files.readString(workspace.resolve("input/task.txt"), StandardCharsets.UTF_8))
                .isEqualTo("hello");
        assertThat(Files.readString(workspace.resolve("nested/out/report.md"), StandardCharsets.UTF_8))
                .isEqualTo("report");

        ArgumentCaptor<MemoryEntry> memoryCaptor = ArgumentCaptor.forClass(MemoryEntry.class);
        verify(memoryService).save(eq(99L), memoryCaptor.capture(),
                eq(MemoryService.ACTOR_EVAL), isNull(), eq(EvalFixtureService.FIXTURE_REASON));
        assertThat(memoryCaptor.getValue().category()).isEqualTo("fact");
        assertThat(memoryCaptor.getValue().kind()).isEqualTo("fact");
        assertThat(memoryCaptor.getValue().importance()).isEqualTo(3);

        ArgumentCaptor<KnowledgeIngestCommand> cmdCaptor =
                ArgumentCaptor.forClass(KnowledgeIngestCommand.class);
        verify(knowledgeService).ingest(eq(99L), cmdCaptor.capture());
        assertThat(cmdCaptor.getValue().title()).isEqualTo("星巴克假期制度");
        assertThat(cmdCaptor.getValue().collection()).isEqualTo("hr");
        assertThat(cmdCaptor.getValue().visibility()).isEqualTo("private");

        verify(mcpConnectionManager, times(1)).refresh(99L);

        when(memoryService.deletePermanently(eq(99L), eq("mem-1"), anyString(), anyString()))
                .thenReturn(true);
        when(knowledgeService.deleteDocument(99L, "doc-1")).thenReturn(true);
        when(mcpConfigManager.delete(eq(99L), anyString())).thenReturn(true);
        EvalFixtureService.CleanupOutcome cleanup = service.cleanup(99L, seed);
        assertThat(cleanup.ok()).isTrue();
        assertThat(cleanup.errors()).isEmpty();
        verify(memoryService).deletePermanently(eq(99L), eq("mem-1"),
                eq(MemoryService.ACTOR_EVAL), anyString());
        verify(knowledgeService).deleteDocument(99L, "doc-1");
        verify(mcpConfigManager).delete(eq(99L), eq(seed.mcpServerIds().get(0)));
        verify(mcpConnectionManager, times(2)).refresh(99L);
    }

    @Test
    void doesNotCleanUpBaselineDeduplicatedMemoryOrKnowledge() {
        MemoryEntry baseline = savedMemory("baseline-mem", "same content");
        when(memoryService.listActive(99L)).thenReturn(List.of(baseline));
        when(memoryService.save(eq(99L), any(MemoryEntry.class), anyString(), isNull(), anyString()))
                .thenReturn(baseline);
        when(knowledgeService.ingest(eq(99L), any(KnowledgeIngestCommand.class)))
                .thenReturn(new KnowledgeIngestResult(true, "baseline-doc", 1, "t",
                        true, "active", null, null, "private"));

        EvalFixture fixture = new EvalFixture(
                List.of(new EvalFixture.MemoryFixture("fact", "same content", null, null)),
                List.of(new EvalFixture.KnowledgeFixture("t", "same knowledge", null, null)),
                List.of(), Map.of());
        EvalFixtureService.SeedOutcome seed = service.seed(99L, fixture, null);

        assertThat(seed.ok()).isTrue();
        assertThat(seed.memoryIds()).isEmpty();
        assertThat(seed.knowledgeIds()).isEmpty();
        assertThat(seed.hasCreatedResources()).isFalse();

        EvalFixtureService.CleanupOutcome cleanup = service.cleanup(99L, seed);
        assertThat(cleanup.ok()).isTrue();
        verify(memoryService, never()).deletePermanently(any(), anyString(), anyString(), anyString());
        verify(knowledgeService, never()).deleteDocument(any(), anyString());
    }

    @Test
    void seedFailureKeepsPartialIdsAndCleanupStillRuns() {
        when(memoryService.listActive(99L)).thenReturn(List.of());
        when(memoryService.save(eq(99L), any(MemoryEntry.class), anyString(), isNull(), anyString()))
                .thenReturn(savedMemory("mem-ok", "ok"))
                .thenThrow(new RuntimeException("boom"));
        EvalFixture fixture = new EvalFixture(
                List.of(new EvalFixture.MemoryFixture("fact", "ok", null, null),
                        new EvalFixture.MemoryFixture("fact", "bad", null, null)),
                List.of(), List.of(), Map.of());

        EvalFixtureService.SeedOutcome seed = service.seed(99L, fixture, null);

        assertThat(seed.ok()).isFalse();
        assertThat(seed.error()).contains("memory[1] seed failed").contains("boom");
        assertThat(seed.memoryIds()).containsExactly("mem-ok");
        assertThat(seed.errors()).anyMatch(e -> e.contains("memory[1]"));

        when(memoryService.deletePermanently(eq(99L), eq("mem-ok"), anyString(), anyString()))
                .thenThrow(new RuntimeException("cleanup boom"));
        when(mcpConfigManager.delete(eq(99L), anyString())).thenReturn(true);
        EvalFixtureService.CleanupOutcome cleanup = service.cleanup(99L, seed);
        assertThat(cleanup.ok()).isFalse();
        assertThat(cleanup.errors()).anyMatch(e -> e.contains("memory cleanup failed for mem-ok"));
    }

    @Test
    void cleanupIsBestEffortAcrossResourceTypes() {
        when(memoryService.deletePermanently(eq(99L), eq("m1"), anyString(), anyString()))
                .thenThrow(new RuntimeException("mem down"));
        when(knowledgeService.deleteDocument(99L, "d1")).thenReturn(true);
        when(mcpConfigManager.delete(99L, "mcp1"))
                .thenThrow(new RuntimeException("mcp down"));

        EvalFixtureService.SeedOutcome seed = new EvalFixtureService.SeedOutcome(
                true, null, List.of("m1"), List.of("d1"), List.of("mcp1"), List.of(), List.of());
        EvalFixtureService.CleanupOutcome cleanup = service.cleanup(99L, seed);

        assertThat(cleanup.ok()).isFalse();
        assertThat(cleanup.errors()).hasSize(2);
        verify(knowledgeService).deleteDocument(99L, "d1");
        verify(mcpConnectionManager).refresh(99L);
    }

    @Test
    void repeatedEpochsSeedFreshIdsAndCleanupEach() {
        when(memoryService.listActive(99L)).thenReturn(List.of());
        when(memoryService.save(eq(99L), any(MemoryEntry.class), anyString(), isNull(), anyString()))
                .thenReturn(savedMemory("epoch-1", "c"), savedMemory("epoch-2", "c"));
        when(memoryService.deletePermanently(eq(99L), anyString(), anyString(), anyString()))
                .thenReturn(true);
        EvalFixture fixture = new EvalFixture(
                List.of(new EvalFixture.MemoryFixture("fact", "c", null, null)),
                List.of(), List.of(), Map.of());

        EvalFixtureService.SeedOutcome e1 = service.seed(99L, fixture, null);
        service.cleanup(99L, e1);
        EvalFixtureService.SeedOutcome e2 = service.seed(99L, fixture, null);
        service.cleanup(99L, e2);

        assertThat(e1.memoryIds()).containsExactly("epoch-1");
        assertThat(e2.memoryIds()).containsExactly("epoch-2");
        verify(memoryService).deletePermanently(eq(99L), eq("epoch-1"), anyString(), anyString());
        verify(memoryService).deletePermanently(eq(99L), eq("epoch-2"), anyString(), anyString());
    }

    @Test
    void unsafeWorkspacePathFailsSeedWithoutWritingOutside(@TempDir Path workspace) {
        EvalFixture fixture = new EvalFixture(List.of(), List.of(), List.of(),
                Map.of("../escape.txt", "evil", "/abs/file.txt", "evil"));

        EvalFixtureService.SeedOutcome seed = service.seed(99L, fixture, workspace);

        assertThat(seed.ok()).isFalse();
        assertThat(seed.workspaceFiles()).isEmpty();
        assertThat(seed.errors()).anyMatch(e -> e.contains("unsafe relative path")
                || e.contains("escapes workspace") || e.contains("relative path"));
        assertThat(Files.exists(workspace.getParent().resolve("escape.txt"))).isFalse();
    }
}
