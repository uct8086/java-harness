package uct8086.ai.eval.runner;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import uct8086.ai.common.model.McpServerConfig;
import uct8086.ai.eval.dsl.SuiteYamlLoader;
import uct8086.ai.eval.model.EvalFixture;
import uct8086.ai.mcp.config.McpConfigManager;
import uct8086.ai.mcp.service.McpConnectionManager;
import uct8086.ai.memory.model.MemoryEntry;
import uct8086.ai.memory.service.MemoryService;
import uct8086.ai.memory.model.MemorySourceType;
import uct8086.ai.rag.model.KnowledgeIngestCommand;
import uct8086.ai.rag.model.KnowledgeIngestResult;
import uct8086.ai.rag.knowledge.KnowledgeIngestService;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Seeds and cleans up per-trial evaluation fixtures for the dedicated eval user
 * ({@code mofete} by default).
 *
 * <p>Isolation contract:
 * <ul>
 *   <li>Only IDs created by this trial are tracked and cleaned up; pre-existing baseline
 *       data of the eval user (e.g. an identical active memory/knowledge document) is
 *       never deleted.</li>
 *   <li>Memories are hard-deleted on cleanup ({@link MemoryService#deletePermanently})
 *       so repeated epochs/runs can re-seed the same content without duplicates or
 *       forgotten-row conflicts.</li>
 *   <li>Knowledge documents are soft-deleted via {@link KnowledgeIngestService#deleteDocument}
 *       (chunks/vectors removed).</li>
 *   <li>MCP configs are saved under the eval user with generated {@code eval-...} ids and
 *       removed on cleanup, followed by a connection refresh.</li>
 *   <li>Workspace files are written inside the per-trial sandbox with strict relative-path
 *       validation (no absolute path, no {@code ..}).</li>
 * </ul>
 */
@Service
public class EvalFixtureService {

    private static final Logger log = LoggerFactory.getLogger(EvalFixtureService.class);
    public static final String FIXTURE_REASON = "eval fixture";
    private static final String MCP_ID_PREFIX = "eval-";

    private final MemoryService memoryService;
    private final KnowledgeIngestService knowledgeIngestService;
    private final McpConfigManager mcpConfigManager;
    private final McpConnectionManager mcpConnectionManager;

    @Autowired
    public EvalFixtureService(MemoryService memoryService,
                              KnowledgeIngestService knowledgeIngestService,
                              McpConfigManager mcpConfigManager,
                              McpConnectionManager mcpConnectionManager) {
        this.memoryService = memoryService;
        this.knowledgeIngestService = knowledgeIngestService;
        this.mcpConfigManager = mcpConfigManager;
        this.mcpConnectionManager = mcpConnectionManager;
    }

    /** Result of a fixture seed attempt (partial seed IDs are kept even on failure for cleanup). */
    public record SeedOutcome(
            boolean ok,
            String error,
            List<String> memoryIds,
            List<String> knowledgeIds,
            List<String> mcpServerIds,
            List<String> workspaceFiles,
            List<String> errors
    ) {
        public SeedOutcome {
            memoryIds = memoryIds == null ? List.of() : List.copyOf(memoryIds);
            knowledgeIds = knowledgeIds == null ? List.of() : List.copyOf(knowledgeIds);
            mcpServerIds = mcpServerIds == null ? List.of() : List.copyOf(mcpServerIds);
            workspaceFiles = workspaceFiles == null ? List.of() : List.copyOf(workspaceFiles);
            errors = errors == null ? List.of() : List.copyOf(errors);
        }

        public static SeedOutcome empty() {
            return new SeedOutcome(true, null, List.of(), List.of(), List.of(), List.of(), List.of());
        }

        public boolean hasCreatedResources() {
            return !memoryIds.isEmpty() || !knowledgeIds.isEmpty() || !mcpServerIds.isEmpty();
        }
    }

    /** Result of fixture cleanup (best-effort, all errors collected). */
    public record CleanupOutcome(boolean ok, List<String> errors) {
        public CleanupOutcome {
            errors = errors == null ? List.of() : List.copyOf(errors);
        }
    }

    /**
     * Seed all declared fixture resources. Never throws for individual fixture failures:
     * records them in the returned outcome so the runner can mark the trial ERROR
     * ({@code fixture_seed_failed: ...}) and still clean up already-created resources.
     */
    public SeedOutcome seed(Long userId, EvalFixture fixture, Path workspace) {
        if (fixture == null || fixture.isEmpty()) {
            return SeedOutcome.empty();
        }
        List<String> errors = new ArrayList<>();
        Set<String> memoryIds = new LinkedHashSet<>();
        Set<String> knowledgeIds = new LinkedHashSet<>();
        Set<String> mcpIds = new LinkedHashSet<>();
        Set<String> workspaceFiles = new LinkedHashSet<>();

        if (userId == null) {
            errors.add("eval user id is null; cannot seed fixture");
            return new SeedOutcome(false, String.join("; ", errors),
                    List.of(), List.of(), List.of(), List.of(), List.copyOf(errors));
        }

        Set<String> preExistingMemoryIds = preExistingMemoryIds(userId);
        for (int i = 0; i < fixture.memories().size(); i++) {
            EvalFixture.MemoryFixture m = fixture.memories().get(i);
            try {
                if (m == null || m.content() == null || m.content().isBlank()) {
                    throw new IllegalArgumentException("content is required");
                }
                String category = m.category() == null || m.category().isBlank()
                        ? "fact" : m.category().trim();
                MemoryEntry entry = new MemoryEntry(
                        category,
                        m.content(),
                        m.kind(),
                        MemorySourceType.USER_STATED.value(),
                        m.importance(),
                        "eval-fixture",
                        false);
                MemoryEntry saved = memoryService.save(userId, entry,
                        MemoryService.ACTOR_EVAL, null, FIXTURE_REASON);
                if (saved == null || saved.id() == null || saved.id().isBlank()) {
                    throw new IllegalStateException("memory save returned no id");
                }
                if (preExistingMemoryIds.contains(saved.id())) {
                    // Deduplicated into the eval user's baseline memory: do NOT delete it later.
                    log.info("[EVAL-FIXTURE] memory[{}] deduplicated into baseline memory {}; "
                            + "skipping cleanup for it", i, saved.id());
                } else {
                    memoryIds.add(saved.id());
                }
            } catch (Exception e) {
                errors.add("memory[" + i + "] seed failed: " + message(e));
            }
        }

        for (int i = 0; i < fixture.knowledge().size(); i++) {
            EvalFixture.KnowledgeFixture k = fixture.knowledge().get(i);
            try {
                if (k == null || k.content() == null || k.content().isBlank()) {
                    throw new IllegalArgumentException("content is required");
                }
                KnowledgeIngestCommand command = new KnowledgeIngestCommand(
                        k.content(), k.title(), k.collection(), k.visibility(),
                        Map.of(), "eval", "eval-fixture", "text/plain");
                KnowledgeIngestResult result = knowledgeIngestService.ingest(userId, command);
                if (result == null || !result.success()) {
                    throw new IllegalStateException(result == null ? "ingest returned null"
                            : (result.error() == null ? "ingest failed" : result.error()));
                }
                if (result.documentId() == null || result.documentId().isBlank()) {
                    throw new IllegalStateException("ingest returned no documentId");
                }
                if (result.deduplicated()) {
                    // Existing active document with identical content belongs to the baseline.
                    log.info("[EVAL-FIXTURE] knowledge[{}] deduplicated into baseline document {}; "
                            + "skipping cleanup for it", i, result.documentId());
                } else {
                    knowledgeIds.add(result.documentId());
                }
            } catch (Exception e) {
                errors.add("knowledge[" + i + "] seed failed: " + message(e));
            }
        }

        for (int i = 0; i < fixture.mcpServers().size(); i++) {
            EvalFixture.McpServerFixture s = fixture.mcpServers().get(i);
            try {
                if (s == null || s.name() == null || s.name().isBlank()) {
                    throw new IllegalArgumentException("name is required");
                }
                String id = MCP_ID_PREFIX + UUID.randomUUID().toString().replace("-", "");
                McpServerConfig config = new McpServerConfig(
                        id, s.name().trim(), s.type(), s.command(), s.args(), s.url(),
                        s.enabled() == null || s.enabled());
                McpServerConfig saved = mcpConfigManager.save(userId, config);
                String savedId = saved != null && saved.id() != null && !saved.id().isBlank()
                        ? saved.id() : id;
                mcpIds.add(savedId);
            } catch (Exception e) {
                errors.add("mcp_servers[" + i + "] seed failed: " + message(e));
            }
        }
        if (!mcpIds.isEmpty()) {
            try {
                mcpConnectionManager.refresh(userId);
            } catch (Exception e) {
                errors.add("mcp connection refresh failed: " + message(e));
            }
        }

        if (fixture.workspaceFiles() != null && !fixture.workspaceFiles().isEmpty()) {
            if (workspace == null) {
                errors.add("workspace_files seed failed: trial workspace sandbox is unavailable");
            } else {
                Path root = workspace.toAbsolutePath().normalize();
                for (Map.Entry<String, String> entry : fixture.workspaceFiles().entrySet()) {
                    String rel = entry.getKey();
                    try {
                        if (!SuiteYamlLoader.isSafeRelativePath(rel)) {
                            throw new IllegalArgumentException(
                                    "unsafe relative path (absolute or '..' not allowed): " + rel);
                        }
                        Path target = root.resolve(rel.replace('\\', '/')).normalize();
                        if (!target.startsWith(root) || target.equals(root)) {
                            throw new IllegalArgumentException("path escapes workspace: " + rel);
                        }
                        Path parent = target.getParent();
                        if (parent != null) {
                            Files.createDirectories(parent);
                        }
                        String content = entry.getValue() == null ? "" : entry.getValue();
                        Files.writeString(target, content, StandardCharsets.UTF_8);
                        workspaceFiles.add(rel.replace('\\', '/'));
                    } catch (Exception e) {
                        errors.add("workspace_files['" + rel + "'] seed failed: " + message(e));
                    }
                }
            }
        }

        boolean ok = errors.isEmpty();
        String error = ok ? null : String.join("; ", errors);
        return new SeedOutcome(ok, error,
                List.copyOf(memoryIds), List.copyOf(knowledgeIds), List.copyOf(mcpIds),
                List.copyOf(workspaceFiles), List.copyOf(errors));
    }

    /**
     * Best-effort cleanup of everything recorded in {@code seeded}. Never throws; all
     * per-resource errors are collected so one failing cleanup does not skip the others.
     */
    public CleanupOutcome cleanup(Long userId, SeedOutcome seeded) {
        if (seeded == null || !seeded.hasCreatedResources()) {
            return new CleanupOutcome(true, List.of());
        }
        List<String> errors = new ArrayList<>();
        if (userId == null) {
            errors.add("cleanup skipped: eval user id is null");
            return new CleanupOutcome(false, List.copyOf(errors));
        }
        for (String id : seeded.memoryIds()) {
            try {
                boolean deleted = memoryService.deletePermanently(
                        userId, id, MemoryService.ACTOR_EVAL, FIXTURE_REASON + " cleanup");
                if (!deleted) {
                    log.warn("[EVAL-FIXTURE] memory fixture {} not deleted (missing/not owned)", id);
                }
            } catch (Exception e) {
                errors.add("memory cleanup failed for " + id + ": " + message(e));
            }
        }
        for (String id : seeded.knowledgeIds()) {
            try {
                boolean deleted = knowledgeIngestService.deleteDocument(userId, id);
                if (!deleted) {
                    log.warn("[EVAL-FIXTURE] knowledge fixture {} not deleted (missing/not owned)", id);
                }
            } catch (Exception e) {
                errors.add("knowledge cleanup failed for " + id + ": " + message(e));
            }
        }
        for (String id : seeded.mcpServerIds()) {
            try {
                mcpConfigManager.delete(userId, id);
            } catch (Exception e) {
                errors.add("mcp cleanup failed for " + id + ": " + message(e));
            }
        }
        if (!seeded.mcpServerIds().isEmpty()) {
            try {
                mcpConnectionManager.refresh(userId);
            } catch (Exception e) {
                errors.add("mcp connection refresh after cleanup failed: " + message(e));
            }
        }
        return new CleanupOutcome(errors.isEmpty(), List.copyOf(errors));
    }

    private Set<String> preExistingMemoryIds(Long userId) {
        Set<String> ids = new LinkedHashSet<>();
        try {
            List<MemoryEntry> active = memoryService.listActive(userId);
            if (active != null) {
                for (MemoryEntry entry : active) {
                    if (entry != null && entry.id() != null) {
                        ids.add(entry.id());
                    }
                }
            }
        } catch (Exception e) {
            log.warn("[EVAL-FIXTURE] failed to list active memories for baseline detection: {}",
                    e.getMessage());
        }
        return ids;
    }

    private static String message(Exception e) {
        String msg = e.getMessage();
        return msg == null || msg.isBlank() ? e.getClass().getSimpleName() : msg;
    }
}
