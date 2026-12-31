package uct8086.ai.api;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import uct8086.ai.auth.service.CurrentUser;
import uct8086.ai.common.enums.PermissionMode;
import uct8086.ai.common.model.AgentMessage;
import uct8086.ai.common.model.ToolDescriptor;
import uct8086.ai.core.cost.CostTracker;
import uct8086.ai.core.engine.AgentEngine;
import uct8086.ai.core.engine.AgentLoopResult;
import uct8086.ai.core.approval.ToolApprovalService;
import uct8086.ai.core.permission.PermissionChecker;
import uct8086.ai.core.session.SessionManager;
import uct8086.ai.core.tool.ToolRegistry;
import uct8086.ai.skills.model.Skill;
import uct8086.ai.skills.model.SkillMetadataPatch;
import uct8086.ai.skills.model.SkillNotFoundException;
import uct8086.ai.skills.service.SkillNormalizer;
import uct8086.ai.skills.service.SkillRegistry;
import uct8086.ai.mcp.service.McpClientService;
import uct8086.ai.mcp.config.McpConfigManager;
import uct8086.ai.mcp.service.McpConnectionManager;
import uct8086.ai.common.model.McpServerConfig;
import uct8086.ai.memory.model.MemoryEntry;
import uct8086.ai.memory.model.MemoryHistoryEntry;
import uct8086.ai.memory.service.MemoryMaintenanceService;
import uct8086.ai.memory.service.MemoryService;
import uct8086.ai.memory.persistence.MemoryStore;
import uct8086.ai.memory.service.MemoryConsolidationService;
import uct8086.ai.memory.model.MemoryValidationException;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.core.context.ContextCompressionService;
import uct8086.ai.core.context.SessionSummary;
import uct8086.ai.core.context.SessionSummaryService;
import uct8086.ai.common.exception.SessionNotFoundException;
import uct8086.ai.rag.model.KnowledgeDocumentDetail;
import uct8086.ai.rag.persistence.KnowledgeDocumentEntity;
import uct8086.ai.rag.model.KnowledgeHit;
import uct8086.ai.rag.model.KnowledgeIngestCommand;
import uct8086.ai.rag.model.KnowledgeIngestResult;
import uct8086.ai.rag.knowledge.KnowledgeIngestService;
import uct8086.ai.rag.model.KnowledgeNotFoundException;
import uct8086.ai.rag.model.KnowledgeSearchOptions;
import uct8086.ai.rag.model.KnowledgeSearchResult;
import uct8086.ai.rag.knowledge.KnowledgeService;
import uct8086.ai.rag.model.KnowledgeValidationException;
import uct8086.ai.rag.model.KnowledgeWikiDetail;
import uct8086.ai.rag.wiki.KnowledgeWikiService;
import uct8086.ai.rag.knowledge.LegacyKnowledgeMigrator;
import uct8086.ai.rag.model.LegacyMigrationResult;
import uct8086.ai.rag.model.WikiBuildRequest;
import uct8086.ai.rag.model.WikiBuildResult;
import uct8086.ai.rag.wiki.WikiBuildService;
import uct8086.ai.observability.TraceEventEntity;
import uct8086.ai.observability.TraceRecorder;
import uct8086.ai.observability.TraceContextHolder;
import uct8086.ai.tasks.BackgroundTask;
import uct8086.ai.tasks.TaskManager;
import uct8086.ai.vector.VectorBackfillService;
import uct8086.ai.vector.VectorRebuildResult;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/**
 * REST API controller for the UCT8086-AI harness.
 * Exposes the agent engine and all subsystems via HTTP endpoints.
 */
@RestController
@RequestMapping("/api")
public class HarnessController {

    private static final Logger log = LoggerFactory.getLogger(HarnessController.class);

    private final AgentEngine agentEngine;
    private final ToolRegistry toolRegistry;
    private final SessionManager sessionManager;
    private final CostTracker costTracker;
    private final PermissionChecker permissionChecker;
    private final SkillRegistry skillRegistry;
    private final MemoryStore memoryStore;
    private final MemoryService memoryService;
    private final MemoryConsolidationService memoryConsolidationService;
    private final MemoryMaintenanceService memoryMaintenanceService;
    private final TaskManager taskManager;
    private final McpClientService mcpClientService;
    private final McpConfigManager mcpConfigManager;
    private final McpConnectionManager mcpConnectionManager;

    /** Knowledge ingest/search services (optional — degrade gracefully if unavailable). */
    @Autowired(required = false)
    private KnowledgeIngestService knowledgeIngestService;

    @Autowired(required = false)
    private KnowledgeService knowledgeService;

    @Autowired(required = false)
    private HarnessProperties properties;

    @Autowired(required = false)
    private TraceRecorder traceRecorder;

    @Autowired(required = false)
    private KnowledgeWikiService wikiService;

    @Autowired(required = false)
    private WikiBuildService wikiBuildService;

    @Autowired(required = false)
    private LegacyKnowledgeMigrator legacyKnowledgeMigrator;

    @Autowired(required = false)
    private VectorBackfillService vectorBackfillService;

    @Autowired(required = false)
    private ToolApprovalService toolApprovalService;

    @Autowired(required = false)
    private SessionSummaryService sessionSummaryService;

    @Autowired(required = false)
    private ContextCompressionService contextCompressionService;

    @Autowired(required = false)
    private ObjectMapper objectMapper;

    public HarnessController(AgentEngine agentEngine,
                             ToolRegistry toolRegistry,
                             SessionManager sessionManager,
                             CostTracker costTracker,
                             PermissionChecker permissionChecker,
                             SkillRegistry skillRegistry,
                             MemoryStore memoryStore,
                             MemoryService memoryService,
                             MemoryConsolidationService memoryConsolidationService,
                             MemoryMaintenanceService memoryMaintenanceService,
                             TaskManager taskManager,
                             McpClientService mcpClientService,
                             McpConfigManager mcpConfigManager,
                             McpConnectionManager mcpConnectionManager) {
        this.agentEngine = agentEngine;
        this.toolRegistry = toolRegistry;
        this.sessionManager = sessionManager;
        this.costTracker = costTracker;
        this.permissionChecker = permissionChecker;
        this.skillRegistry = skillRegistry;
        this.memoryStore = memoryStore;
        this.memoryService = memoryService;
        this.memoryConsolidationService = memoryConsolidationService;
        this.memoryMaintenanceService = memoryMaintenanceService;
        this.taskManager = taskManager;
        this.mcpClientService = mcpClientService;
        this.mcpConfigManager = mcpConfigManager;
        this.mcpConnectionManager = mcpConnectionManager;
    }

    // ========== Agent Engine ==========

    /**
     * Send a prompt to the agent.
     */
    @PostMapping("/chat")
    public AgentLoopResult chat(@RequestBody ChatRequest request) {
        Long userId = CurrentUser.requireId();
        log.info("Chat request received - user: {}, prompt: '{}', sessionId: {}",
                userId,
                request.prompt() != null && request.prompt().length() > 100
                        ? request.prompt().substring(0, 100) + "..."
                        : request.prompt(),
                request.sessionId());
        return agentEngine.execute(userId, request.prompt(), request.sessionId());
    }

    /**
     * Send a prompt with additional context (skills, memory).
     */
    @PostMapping("/chat-with-context")
    public AgentLoopResult chatWithContext(@RequestBody ChatWithContextRequest request) {
        Long userId = CurrentUser.requireId();
        return agentEngine.execute(userId, request.prompt(), request.sessionId(), request.additionalContext());
    }

    /**
     * Streaming chat via SSE. Returns events as the agent loop progresses:
     * {@code response} (final text), {@code done} (usage stats), or {@code error}.
     */
    @PostMapping(value = "/chat/stream", produces = org.springframework.http.MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter chatStream(@RequestBody ChatRequest request) {
        Long userId = CurrentUser.id();
        if (userId == null) {
            // Auth is permitAll for this endpoint (to avoid async dispatch issues),
            // but we still require a valid cookie. Return an immediately-completed
            // emitter that signals "unauthorized".
            SseEmitter unauthorized = new SseEmitter();
            try {
                unauthorized.send(SseEmitter.event().name("error").data("未登录"));
                unauthorized.complete();
            } catch (Exception ignored) {
                unauthorized.completeWithError(new RuntimeException("unauthorized"));
            }
            return unauthorized;
        }
        // Timeout: 30 minutes. Multi-agent orchestration can run long:
        // parallel sub-agents (each a full agent loop) + result-collection turns
        // can exceed 8 minutes in practice.
        SseEmitter emitter = new SseEmitter(30 * 60 * 1000L);
        agentEngine.executeStream(userId, request.prompt(), request.sessionId(), emitter);
        return emitter;
    }

    /**
     * Stop an in-flight chat run of one session (streaming or best-effort synchronous).
     * Idempotent: returns {@code stopped=false} when there is no active run owned by the
     * current user. The endpoint itself is authenticated by the default security rule
     * ({@code anyRequest().authenticated()}); {@code /api/chat/stream} is an exact match
     * and does not cover this sub-path.
     */
    @PostMapping("/chat/stream/stop")
    public ResponseEntity<Map<String, Object>> stopChatStream(
            @RequestBody(required = false) StopStreamRequest request) {
        Long userId = CurrentUser.requireId();
        String sessionId = request == null ? null : request.sessionId();
        if (sessionId == null || sessionId.isBlank()) {
            return ResponseEntity.badRequest().body(Map.of(
                    "error", "bad_request",
                    "message", "sessionId 不能为空"));
        }
        String trimmed = sessionId.trim();
        boolean stopped = agentEngine.cancelStream(userId, trimmed);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("stopped", stopped);
        body.put("sessionId", trimmed);
        return ResponseEntity.ok(body);
    }

    /**
     * Resolve a pending DEFAULT-mode tool approval ({@code {"decision":"approve"|"deny"}}).
     * Requires login; only the approval's owner may decide (other users get 403). The
     * decision is one-shot: unknown/expired ids → 404, already-finalized ids → 409, and
     * an invalid decision → 400. Approving wakes the blocked streaming tool call
     * immediately; denying/timeout/cancel returns a ToolResult error without executing.
     */
    @PostMapping("/chat/approvals/{approvalId}")
    public ResponseEntity<Map<String, Object>> resolveToolApproval(
            @PathVariable String approvalId,
            @RequestBody(required = false) ApprovalDecisionRequest request) {
        Long userId = CurrentUser.requireId();
        if (approvalId == null || approvalId.isBlank()) {
            return ResponseEntity.badRequest().body(approvalError("bad_request", "approvalId 不能为空"));
        }
        if (toolApprovalService == null) {
            return ResponseEntity.status(503)
                    .body(approvalError("service_unavailable", "审批服务不可用"));
        }
        String decision = request == null ? null : request.decision();
        ToolApprovalService.DecideResult result =
                toolApprovalService.decide(approvalId.trim(), userId, decision);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("approvalId", result.approvalId() != null ? result.approvalId() : approvalId.trim());
        switch (result.outcome()) {
            case RESOLVED -> {
                body.put("decision", result.status() == uct8086.ai.common.approval.ApprovalStatus.APPROVED
                        ? "approve" : "deny");
                body.put("status", result.status() != null ? result.status().name() : null);
                return ResponseEntity.ok(body);
            }
            case INVALID -> {
                return ResponseEntity.badRequest()
                        .body(approvalError("bad_request", "decision 必须为 approve 或 deny"));
            }
            case NOT_FOUND -> {
                return ResponseEntity.status(404)
                        .body(approvalError("not_found", "审批请求不存在或已过期"));
            }
            case FORBIDDEN -> {
                return ResponseEntity.status(403)
                        .body(approvalError("forbidden", "无权处理该审批请求"));
            }
            case ALREADY_FINALIZED -> {
                body.put("error", "conflict");
                body.put("message", "审批请求已结束");
                body.put("status", result.status() != null ? result.status().name() : null);
                return ResponseEntity.status(409).body(body);
            }
            default -> {
                return ResponseEntity.badRequest()
                        .body(approvalError("bad_request", "无法处理审批请求"));
            }
        }
    }

    private static Map<String, Object> approvalError(String error, String message) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", error);
        body.put("message", message);
        return body;
    }

    // ========== Sessions ==========

    @GetMapping("/sessions")
    public List<uct8086.ai.common.model.SessionInfo> listSessions(
            @RequestParam(defaultValue = "0") long offset,
            @RequestParam(defaultValue = "20") int limit) {
        return sessionManager.listSessions(CurrentUser.requireId(), offset, limit);
    }

    @PostMapping("/sessions")
    public SessionManager.ConversationSession createSession(@RequestParam(required = false) String name) {
        return sessionManager.createSession(CurrentUser.requireId(), name);
    }

    @DeleteMapping("/sessions/{id}")
    public Map<String, Boolean> deleteSession(@PathVariable String id) {
        return Map.of("deleted", sessionManager.deleteSession(CurrentUser.requireId(), id));
    }

    /**
     * Get the persisted message history of a session (user / assistant / tool).
     */
    @GetMapping("/sessions/{id}/messages")
    public List<AgentMessage> getSessionMessages(@PathVariable String id) {
        return sessionManager.getMessages(CurrentUser.requireId(), id);
    }

    /**
     * Get the latest persisted context-compression summary of a session. Unknown or
     * not-owned sessions return 404 (same non-leaking style as knowledge/trace APIs).
     * A known session without any summary returns {@code exists=false} with 200.
     */
    @GetMapping("/sessions/{id}/summary")
    public SessionSummaryResponse getSessionSummary(@PathVariable String id) {
        Long userId = CurrentUser.requireId();
        SessionManager.ConversationSession session = requireOwnedSession(userId, id);
        SessionSummary latest = sessionSummaryService != null
                ? sessionSummaryService.findLatestSafe(userId, id).orElse(null) : null;
        boolean compressing = contextCompressionService != null
                && contextCompressionService.isCompressing(userId, id);
        boolean rebuildable = contextCompressionService != null
                && contextCompressionService.isEnabled()
                && session.messageCount() > 0;
        return toSummaryResponse(id, latest, compressing, rebuildable);
    }

    /**
     * List all summary versions of a session (newest first) for replay/audit.
     */
    @GetMapping("/sessions/{id}/summaries")
    public List<SessionSummaryResponse> listSessionSummaries(@PathVariable String id) {
        Long userId = CurrentUser.requireId();
        requireOwnedSession(userId, id);
        if (sessionSummaryService == null) {
            return List.of();
        }
        boolean compressing = contextCompressionService != null
                && contextCompressionService.isCompressing(userId, id);
        return sessionSummaryService.listVersionsSafe(userId, id, 100).stream()
                .map(s -> toSummaryResponse(id, s, compressing, true))
                .toList();
    }

    /**
     * Force-rebuild a summary from raw messages (creates a new version, never overwrites
     * the old version on failure). Optional body {@code {"keepRecent":N}} keeps the most
     * recent N raw messages uncompressed.
     */
    @PostMapping("/sessions/{id}/summary/rebuild")
    public SessionSummaryResponse rebuildSessionSummary(
            @PathVariable String id,
            @RequestBody(required = false) SummaryRebuildRequest request) {
        Long userId = CurrentUser.requireId();
        requireOwnedSession(userId, id);
        if (contextCompressionService == null) {
            throw new uct8086.ai.common.exception.ContextCompressionException("上下文压缩服务不可用");
        }
        Integer keepRecent = request == null ? null : request.keepRecent();
        SessionSummary rebuilt = contextCompressionService.rebuild(userId, id, keepRecent);
        return toSummaryResponse(id, rebuilt, false, true);
    }

    private SessionManager.ConversationSession requireOwnedSession(Long userId, String id) {
        if (id == null || id.isBlank()) {
            throw new SessionNotFoundException("会话不存在: " + id);
        }
        java.util.Optional<SessionManager.ConversationSession> session =
                sessionManager.getSession(userId, id);
        if (session == null || session.isEmpty()) {
            throw new SessionNotFoundException("会话不存在或无权访问: " + id);
        }
        return session.get();
    }

    private SessionSummaryResponse toSummaryResponse(String sessionId, SessionSummary summary,
                                                     boolean compressing, boolean rebuildable) {
        if (summary == null) {
            return new SessionSummaryResponse(sessionId, false, null, null, null, Map.of(),
                    List.of(), 0, 0, null, null, 0L, null, compressing, rebuildable);
        }
        Map<String, Object> structure = parseStructure(summary.summaryJson());
        List<String> pinned = parsePinnedFacts(summary.pinnedFactsJson());
        if (pinned.isEmpty() && structure.get("pinnedFacts") instanceof List<?> raw) {
            pinned = raw.stream().filter(x -> x != null).map(String::valueOf).toList();
        }
        return new SessionSummaryResponse(
                sessionId,
                true,
                summary.version(),
                summary.upToMessageId(),
                summary.summaryText(),
                structure,
                pinned,
                summary.tokenCount(),
                summary.sourceMessageCount(),
                summary.model(),
                summary.promptVersion(),
                summary.durationMs(),
                summary.createdAt() == null ? null : summary.createdAt().toString(),
                compressing,
                rebuildable);
    }

    private Map<String, Object> parseStructure(String summaryJson) {
        if (summaryJson == null || summaryJson.isBlank()) {
            return Map.of();
        }
        try {
            ObjectMapper mapper = objectMapper != null ? objectMapper
                    : new ObjectMapper();
            Map<String, Object> parsed = mapper.readValue(summaryJson,
                    new TypeReference<Map<String, Object>>() {});
            return parsed == null ? Map.of() : parsed;
        } catch (Exception e) {
            log.warn("Failed to parse summary_json for API response: {}", e.getMessage());
            return Map.of();
        }
    }

    private List<String> parsePinnedFacts(String pinnedFactsJson) {
        if (pinnedFactsJson == null || pinnedFactsJson.isBlank()) {
            return List.of();
        }
        try {
            ObjectMapper mapper = objectMapper != null ? objectMapper
                    : new ObjectMapper();
            List<String> parsed = mapper.readValue(pinnedFactsJson,
                    new TypeReference<List<String>>() {});
            return parsed == null ? List.of()
                    : parsed.stream().filter(s -> s != null && !s.isBlank()).toList();
        } catch (Exception e) {
            return List.of();
        }
    }

    // ========== Tools ==========

    @GetMapping("/tools")
    public List<ToolDescriptor> listTools() {
        return toolRegistry.listTools();
    }

    // ========== Permission ==========

    @GetMapping("/permission/mode")
    public Map<String, PermissionMode> getPermissionMode() {
        return Map.of("mode", permissionChecker.getMode());
    }

    @PutMapping("/permission/mode")
    public Map<String, PermissionMode> setPermissionMode(@RequestParam PermissionMode mode) {
        permissionChecker.setMode(mode);
        return Map.of("mode", permissionChecker.getMode());
    }

    // ========== Cost Tracking ==========

    @GetMapping("/cost/total")
    public uct8086.ai.common.model.TokenUsage getTotalCost() {
        return costTracker.getTotalUsage(CurrentUser.requireId());
    }

    @GetMapping("/cost/session/{sessionId}")
    public uct8086.ai.common.model.TokenUsage getSessionCost(@PathVariable String sessionId) {
        return costTracker.getSessionUsage(CurrentUser.requireId(), sessionId);
    }

    // ========== Skills ==========

    @GetMapping("/skills")
    public List<Skill> listSkills() {
        return skillRegistry.listSkills(CurrentUser.requireId());
    }

    @PostMapping("/skills")
    public Skill addSkill(@RequestBody AddSkillRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("请求体不能为空");
        }
        Skill skill = new Skill(request.name(), request.description(), request.content(), null,
                Map.of(), request.whenToUse(), request.whenNotToUse(),
                request.category(), request.subcategory());
        Skill normalized = SkillNormalizer.normalize(skill);
        skillRegistry.register(CurrentUser.requireId(), normalized);
        return normalized;
    }

    @GetMapping("/skills/{name}")
    public Skill getSkill(@PathVariable String name) {
        return skillRegistry.getSkill(CurrentUser.requireId(), name).orElse(null);
    }

    /**
     * Partially update a user-owned skill's metadata/category fields.
     * Only the fields present (non-null) in the body are changed; content is preserved.
     */
    @PatchMapping("/skills/{name}")
    public Skill patchSkill(@PathVariable String name,
                            @RequestBody(required = false) UpdateSkillRequest request) {
        return updateSkillMetadata(name, request);
    }

    /** PUT alias with identical partial-update semantics to {@link #patchSkill}. */
    @PutMapping("/skills/{name}")
    public Skill putSkill(@PathVariable String name,
                          @RequestBody(required = false) UpdateSkillRequest request) {
        return updateSkillMetadata(name, request);
    }

    private Skill updateSkillMetadata(String name, UpdateSkillRequest request) {
        Long userId = CurrentUser.requireId();
        if (request == null) {
            throw new IllegalArgumentException("请求体不能为空");
        }
        String trimmedName = name == null ? "" : name.trim();
        if (trimmedName.isEmpty()) {
            throw new IllegalArgumentException("技能 name 不能为空");
        }
        if (trimmedName.length() > SkillNormalizer.MAX_NAME_CHARS) {
            throw new IllegalArgumentException("技能 name 长度不能超过 "
                    + SkillNormalizer.MAX_NAME_CHARS + " 字符");
        }
        SkillMetadataPatch patch = new SkillMetadataPatch(
                request.description(),
                request.whenToUse(),
                request.whenNotToUse(),
                request.category(),
                request.subcategory());
        return skillRegistry.updateMetadata(userId, trimmedName, patch)
                .orElseThrow(() -> new SkillNotFoundException("技能不存在: " + trimmedName));
    }

    // ========== Memory ==========

    @GetMapping("/memory")
    public List<MemoryEntry> listMemory() {
        return memoryStore.getAll(CurrentUser.requireId());
    }

    @PostMapping("/memory")
    public MemoryEntry addMemory(@RequestBody AddMemoryRequest request) {
        return memoryService.save(CurrentUser.requireId(),
                new MemoryEntry(request.category(), request.content()),
                MemoryService.ACTOR_USER, null, "api save");
    }

    @GetMapping("/memory/search")
    public List<MemoryEntry> searchMemory(@RequestParam String keyword) {
        return memoryService.searchKeyword(CurrentUser.requireId(), keyword);
    }

    @PutMapping("/memory/{id}")
    public MemoryEntry updateMemory(@PathVariable String id, @RequestBody AddMemoryRequest request) {
        Long userId = CurrentUser.requireId();
        MemoryEntry existing = memoryStore.get(userId, id)
                .orElseThrow(() -> new IllegalArgumentException("Memory not found: " + id));
        MemoryEntry updated = existing.withContent(request.category(), request.content());
        return memoryService.update(userId, updated, MemoryService.ACTOR_USER, null, "api update");
    }

    @DeleteMapping("/memory/{id}")
    public Map<String, Boolean> deleteMemory(@PathVariable String id) {
        return Map.of("deleted", memoryService.forget(
                CurrentUser.requireId(), id, MemoryService.ACTOR_USER, "api delete"));
    }

    /** Append-only change history for a memory (newest first). */
    @GetMapping("/memory/{id}/history")
    public List<MemoryHistoryEntry> getMemoryHistory(@PathVariable String id) {
        return memoryService.getHistory(CurrentUser.requireId(), id);
    }

    /** Restore a forgotten/superseded memory back to active. */
    @PostMapping("/memory/{id}/restore")
    public MemoryEntry restoreMemory(@PathVariable String id) {
        MemoryEntry restored = memoryService.restore(
                CurrentUser.requireId(), id, MemoryService.ACTOR_USER, null, "api restore");
        if (restored == null) {
            throw new MemoryValidationException("Memory not found: " + id);
        }
        return restored;
    }

    /** Manually trigger memory consolidation for the current user. */
    @PostMapping("/memory/consolidate")
    public Map<String, Integer> consolidateMemory() {
        return Map.of("saved", memoryConsolidationService.consolidateNow(CurrentUser.requireId()));
    }

    /**
     * Manually reorganize the current user's memories: exact-hash dedupe, semantic merge and
     * profile summary synthesis/merge. Returns per-phase stats, merge pairs and optional
     * convergence hints; {@code dryRun=true} reports candidate merges/LLM decisions/profile
     * preview without writing anything; {@code maxMerges} (or {@code limit}) overrides the
     * semantic merge limit per call.
     */
    @PostMapping("/memory/reorganize")
    public Map<String, Object> reorganizeMemory(
            @RequestParam(required = false) Boolean dryRun,
            @RequestParam(required = false) Integer maxMerges,
            @RequestParam(required = false) Integer limit) {
        Integer effectiveMax = maxMerges != null ? maxMerges : limit;
        MemoryMaintenanceService.MaintenanceStats stats =
                memoryMaintenanceService.maintainUserDetailed(
                        CurrentUser.requireId(), Boolean.TRUE.equals(dryRun), effectiveMax);
        return stats == null ? Map.of() : stats.toMap();
    }

    /**
     * Backfill/rebuild the current user's memory vectors from the MySQL truth source.
     * Idempotent (unchanged rows are skipped unless {@code force=true}); {@code dryRun=true}
     * only scans candidates without writing.
     */
    @PostMapping("/memory/vectors/rebuild")
    public Map<String, Object> rebuildMemoryVectors(
            @RequestBody(required = false) VectorRebuildRequest request) {
        Long userId = CurrentUser.requireId();
        TraceContextHolder.updateUser(userId);
        boolean dryRun = request != null && Boolean.TRUE.equals(request.dryRun());
        boolean force = request != null && Boolean.TRUE.equals(request.force());
        if (vectorBackfillService == null) {
            return VectorRebuildResult.failureMap("vector rebuild service unavailable");
        }
        try {
            VectorRebuildResult result = vectorBackfillService.rebuildMemory(userId, dryRun, force);
            return result.toMap();
        } catch (Exception e) {
            log.warn("Memory vector rebuild failed userId={}: {}", userId, e.getMessage());
            return VectorRebuildResult.failureMap(
                    e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
        }
    }

    // ========== Tasks ==========

    @GetMapping("/tasks")
    public List<BackgroundTask> listTasks() {
        return taskManager.listTasks(CurrentUser.requireId());
    }

    @GetMapping("/tasks/{id}")
    public BackgroundTask getTask(@PathVariable String id) {
        return taskManager.getTask(CurrentUser.requireId(), id).orElse(null);
    }

    @DeleteMapping("/tasks/{id}")
    public Map<String, Boolean> cancelTask(@PathVariable String id) {
        return Map.of("cancelled", taskManager.cancelTask(CurrentUser.requireId(), id));
    }

    // ========== Knowledge (RAG v2: MySQL truth source + isolated vector table) ==========

    @PostMapping("/knowledge/ingest")
    public Map<String, Object> ingestKnowledge(@RequestBody IngestRequest request) {
        Long userId = CurrentUser.requireId();
        TraceContextHolder.updateUser(userId);
        if (request == null || request.content() == null || request.content().isBlank()) {
            throw new KnowledgeValidationException("知识内容不能为空");
        }
        if (knowledgeIngestService == null) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("success", false);
            body.put("error", "Knowledge service not configured");
            return body;
        }
        try {
            KnowledgeIngestResult result = knowledgeIngestService.ingest(userId,
                    new KnowledgeIngestCommand(
                            request.content(),
                            request.title(),
                            request.collection(),
                            request.visibility(),
                            request.metadata(),
                            "text",
                            null,
                            null));
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("success", result.success());
            body.put("documentId", result.documentId());
            body.put("chunks", result.chunks());
            body.put("title", result.title());
            body.put("deduplicated", result.deduplicated());
            body.put("status", result.status());
            body.put("collection", result.collection());
            body.put("visibility", result.visibility());
            if (!result.success()) {
                body.put("error", result.error());
            }
            log.info("Ingested knowledge document userId={} documentId={} success={} chunks={}",
                    userId, result.documentId(), result.success(), result.chunks());
            return body;
        } catch (KnowledgeValidationException | KnowledgeNotFoundException e) {
            throw e;
        } catch (Exception e) {
            log.error("Failed to ingest knowledge document", e);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("success", false);
            body.put("error", e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
            return body;
        }
    }

    @GetMapping("/knowledge/search")
    public List<SearchResult> searchKnowledge(@RequestParam String q,
                                              @RequestParam(defaultValue = "5") int topK,
                                              @RequestParam(required = false) String collection,
                                              @RequestParam(required = false) String documentId) {
        Long userId = CurrentUser.requireId();
        TraceContextHolder.updateUser(userId);
        if (q == null || q.isBlank()) {
            throw new KnowledgeValidationException("查询参数 q 不能为空");
        }
        if (topK < 1) {
            throw new KnowledgeValidationException("topK 必须大于 0");
        }
        int configuredMax = properties != null && properties.getRag().getMaxTopK() > 0
                ? properties.getRag().getMaxTopK() : 20;
        int effectiveTopK = Math.min(topK, configuredMax);
        if (knowledgeService == null) {
            return List.of();
        }
        KnowledgeSearchResult result;
        try {
            result = knowledgeService.search(userId, q, new KnowledgeSearchOptions(
                    effectiveTopK, collection, documentId, null, null, null));
        } catch (KnowledgeValidationException e) {
            throw e;
        } catch (Exception e) {
            log.warn("Knowledge search failed userId={} query='{}': {}", userId, q, e.getMessage());
            return List.of();
        }
        if (result == null || result.hits() == null || result.hits().isEmpty()) {
            return List.of();
        }
        List<SearchResult> out = new ArrayList<>(result.hits().size());
        int citationId = 0;
        for (KnowledgeHit hit : result.hits()) {
            citationId++;
            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put("type", "knowledge");
            metadata.put("documentId", hit.documentId());
            metadata.put("chunkId", hit.chunkId());
            metadata.put("title", hit.title());
            if (hit.sectionPath() != null) {
                metadata.put("sectionPath", hit.sectionPath());
            }
            if (hit.collection() != null) {
                metadata.put("collection", hit.collection());
            }
            metadata.put("score", hit.score());
            metadata.put("citationId", citationId);
            out.add(new SearchResult(hit.content(), metadata, hit.documentId(), hit.chunkId(),
                    hit.title(), hit.sectionPath(), hit.score(), citationId));
        }
        return out;
    }

    @GetMapping("/knowledge/documents")
    public List<KnowledgeDocumentEntity> listKnowledgeDocuments(
            @RequestParam(defaultValue = "0") int offset,
            @RequestParam(defaultValue = "20") int limit,
            @RequestParam(required = false) String collection) {
        Long userId = CurrentUser.requireId();
        TraceContextHolder.updateUser(userId);
        if (knowledgeService == null) {
            return List.of();
        }
        int safeOffset = Math.max(0, offset);
        int safeLimit = limit <= 0 ? 20 : Math.min(limit, 100);
        return knowledgeService.listDocuments(userId, collection, safeOffset, safeLimit);
    }

    @GetMapping("/knowledge/documents/{id}")
    public KnowledgeDocumentDetail getKnowledgeDocument(@PathVariable String id) {
        Long userId = CurrentUser.requireId();
        TraceContextHolder.updateUser(userId);
        if (knowledgeService == null) {
            throw new KnowledgeNotFoundException("知识文档不存在: " + id);
        }
        KnowledgeDocumentDetail detail = knowledgeService.getDocument(userId, id);
        if (detail == null) {
            throw new KnowledgeNotFoundException("知识文档不存在或无权访问: " + id);
        }
        return detail;
    }

    @DeleteMapping("/knowledge/documents/{id}")
    public Map<String, Object> deleteKnowledgeDocument(@PathVariable String id) {
        Long userId = CurrentUser.requireId();
        TraceContextHolder.updateUser(userId);
        if (knowledgeService == null) {
            throw new KnowledgeNotFoundException("知识文档不存在: " + id);
        }
        boolean deleted = knowledgeService.deleteDocument(userId, id);
        if (!deleted) {
            throw new KnowledgeNotFoundException("知识文档不存在或无权操作: " + id);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("deleted", true);
        body.put("documentId", id);
        return body;
    }

    @PostMapping("/knowledge/documents/{id}/reindex")
    public Map<String, Object> reindexKnowledgeDocument(@PathVariable String id) {
        Long userId = CurrentUser.requireId();
        TraceContextHolder.updateUser(userId);
        if (knowledgeService == null) {
            throw new KnowledgeNotFoundException("知识文档不存在: " + id);
        }
        KnowledgeIngestResult result = knowledgeService.reindexDocument(userId, id);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", result.success());
        body.put("documentId", result.documentId());
        body.put("chunks", result.chunks());
        body.put("title", result.title());
        body.put("status", result.status());
        if (!result.success()) {
            body.put("error", result.error());
        }
        return body;
    }

    /**
     * Backfill/rebuild the current user's knowledge chunk vectors from the MySQL truth
     * source (owned documents plus legacy owner-less shared documents), optionally scoped
     * to one collection. Idempotent; {@code dryRun=true} only scans candidates.
     */
    @PostMapping("/knowledge/vectors/rebuild")
    public Map<String, Object> rebuildKnowledgeVectors(
            @RequestBody(required = false) VectorRebuildRequest request) {
        Long userId = CurrentUser.requireId();
        TraceContextHolder.updateUser(userId);
        boolean dryRun = request != null && Boolean.TRUE.equals(request.dryRun());
        boolean force = request != null && Boolean.TRUE.equals(request.force());
        String collection = request != null ? request.collection() : null;
        if (vectorBackfillService == null) {
            return VectorRebuildResult.failureMap("vector rebuild service unavailable");
        }
        try {
            VectorRebuildResult result =
                    vectorBackfillService.rebuildKnowledge(userId, collection, dryRun, force);
            return result.toMap();
        } catch (Exception e) {
            log.warn("Knowledge vector rebuild failed userId={}: {}", userId, e.getMessage());
            return VectorRebuildResult.failureMap(
                    e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
        }
    }

    /**
     * Migrate historical knowledge vectors from the legacy {@code public.vector_store}
     * table into the MySQL truth source + isolated knowledge vector table. Synchronous;
     * always returns HTTP 200 JSON (failure responses carry {@code ok=false + error}).
     */
    @PostMapping("/knowledge/migrate-legacy")
    public Map<String, Object> migrateLegacyKnowledge(
            @RequestBody(required = false) LegacyMigrationRequest request) {
        Long userId = CurrentUser.requireId();
        TraceContextHolder.updateUser(userId);
        Integer limit = request != null ? request.limit() : null;
        if (limit != null && limit < 1) {
            throw new KnowledgeValidationException("limit 必须大于 0");
        }
        boolean dryRun = request != null && Boolean.TRUE.equals(request.dryRun());
        if (legacyKnowledgeMigrator == null) {
            return LegacyMigrationResult.failure("迁移服务不可用").toResponseMap();
        }
        try {
            LegacyMigrationResult result = legacyKnowledgeMigrator.migrate(limit, dryRun);
            if (result == null) {
                return LegacyMigrationResult.failure("迁移服务返回空结果").toResponseMap();
            }
            return result.toResponseMap();
        } catch (KnowledgeValidationException e) {
            throw e;
        } catch (Exception e) {
            log.warn("Legacy knowledge migration failed userId={}: {}", userId, e.getMessage());
            return LegacyMigrationResult.failure(e.getMessage() != null
                    ? e.getMessage() : e.getClass().getSimpleName()).toResponseMap();
        }
    }

    /**
     * Response item for {@code GET /api/knowledge/search}. Keeps the legacy
     * {@code content}/{@code metadata} fields and appends the new source/citation fields.
     */
    public record SearchResult(String content, Map<String, Object> metadata,
                               String documentId, String chunkId, String title,
                               String sectionPath, double score, int citationId) {}

    /**
     * Ingest payload. Keeps the legacy {@code content}/{@code metadata} shape; the
     * optional title/collection/visibility fields are additive.
     */
    public record IngestRequest(String content, Map<String, Object> metadata,
                                String title, String collection, String visibility) {}

    /**
     * Optional payload for {@code POST /api/knowledge/migrate-legacy}. Both fields are
     * optional: {@code limit} defaults to {@code rag.legacy-migration-batch-size}
     * (clamped to 1..500), {@code dryRun} defaults to {@code false}.
     */
    public record LegacyMigrationRequest(Integer limit, Boolean dryRun) {}

    /** Optional payload for {@code POST /api/knowledge/vectors/rebuild} / memory rebuild. */
    public record VectorRebuildRequest(String collection, Boolean dryRun, Boolean force) {}

    // ========== Knowledge Wiki (LLM Wiki, phase B) ==========

    @GetMapping("/knowledge/wiki")
    public List<KnowledgeWikiDetail> listWiki(@RequestParam(required = false) String status,
                                              @RequestParam(required = false) String collection,
                                              @RequestParam(required = false) String topic) {
        Long userId = CurrentUser.requireId();
        TraceContextHolder.updateUser(userId);
        if (wikiService == null) {
            return List.of();
        }
        return wikiService.list(userId, status, collection, topic);
    }

    @GetMapping("/knowledge/wiki/{id}")
    public KnowledgeWikiDetail getWiki(@PathVariable String id) {
        Long userId = CurrentUser.requireId();
        TraceContextHolder.updateUser(userId);
        if (wikiService == null) {
            throw new KnowledgeNotFoundException("Wiki 页不存在: " + id);
        }
        KnowledgeWikiDetail detail = wikiService.get(userId, id);
        if (detail == null) {
            throw new KnowledgeNotFoundException("Wiki 页不存在或无权访问: " + id);
        }
        return detail;
    }

    @DeleteMapping("/knowledge/wiki/{id}")
    public Map<String, Object> deleteWiki(@PathVariable String id) {
        Long userId = CurrentUser.requireId();
        TraceContextHolder.updateUser(userId);
        if (wikiService == null) {
            throw new KnowledgeNotFoundException("Wiki 页不存在: " + id);
        }
        boolean archived = wikiService.archive(userId, id);
        if (!archived) {
            throw new KnowledgeNotFoundException("Wiki 页不存在或无权操作: " + id);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("deleted", true);
        body.put("archived", true);
        body.put("wikiId", id);
        return body;
    }

    @PostMapping("/knowledge/wiki/build")
    public KnowledgeWikiDetail buildWiki(@RequestBody WikiBuildRequest request) {
        Long userId = CurrentUser.requireId();
        TraceContextHolder.updateUser(userId);
        if (wikiBuildService == null) {
            throw new KnowledgeValidationException("Wiki 构建服务未配置");
        }
        WikiBuildResult result = wikiBuildService.build(userId, request, "api");
        if (result == null || !result.success()) {
            throw new KnowledgeValidationException(result != null && result.error() != null
                    ? result.error() : "Wiki 构建失败");
        }
        return result.wiki();
    }

    @PostMapping("/knowledge/wiki/{id}/rebuild")
    public KnowledgeWikiDetail rebuildWiki(@PathVariable String id,
                                           @RequestBody(required = false) WikiBuildRequest request) {
        Long userId = CurrentUser.requireId();
        TraceContextHolder.updateUser(userId);
        if (wikiBuildService == null) {
            throw new KnowledgeNotFoundException("Wiki 页不存在: " + id);
        }
        WikiBuildResult result = wikiBuildService.rebuild(userId, id, request);
        if (result == null || !result.success()) {
            throw new KnowledgeValidationException(result != null && result.error() != null
                    ? result.error() : "Wiki 重建失败");
        }
        return result.wiki();
    }

    // ========== Traces (observability / evaluation) ==========

    /**
     * Return all trace events of one request trace (ordered by insertion time).
     * Requires login and verifies that the trace belongs to the current user.
     */
    @GetMapping("/traces/{traceId}")
    public List<TraceEventEntity> getTrace(@PathVariable String traceId) {
        Long userId = CurrentUser.requireId();
        TraceContextHolder.updateUser(userId);
        if (traceRecorder == null || traceId == null || traceId.isBlank()) {
            throw new KnowledgeNotFoundException("Trace not found: " + traceId);
        }
        List<TraceEventEntity> events = traceRecorder.findByTraceId(traceId.trim());
        if (events == null || events.isEmpty()) {
            throw new KnowledgeNotFoundException("Trace not found: " + traceId);
        }
        boolean hasOtherUser = events.stream()
                .anyMatch(e -> e != null && e.getUserId() != null && !userId.equals(e.getUserId()));
        boolean hasOwn = events.stream()
                .anyMatch(e -> e != null && userId.equals(e.getUserId()));
        if (hasOtherUser && !hasOwn) {
            throw new KnowledgeNotFoundException("Trace not found or access denied: " + traceId);
        }
        return events;
    }

    /**
     * Optional debugging endpoint: recent trace events of one session (newest first),
     * filtered to the current user's events.
     */
    @GetMapping("/traces")
    public List<TraceEventEntity> listTraceEvents(@RequestParam String sessionId,
                                                  @RequestParam(defaultValue = "100") int limit) {
        Long userId = CurrentUser.requireId();
        TraceContextHolder.updateUser(userId);
        if (sessionId == null || sessionId.isBlank()) {
            throw new KnowledgeValidationException("sessionId 不能为空");
        }
        if (traceRecorder == null) {
            return List.of();
        }
        int safeLimit = limit <= 0 ? 100 : Math.min(limit, 500);
        List<TraceEventEntity> events = traceRecorder.findBySessionId(sessionId.trim(), safeLimit);
        if (events == null) {
            return List.of();
        }
        return events.stream()
                .filter(e -> e != null && (e.getUserId() == null || userId.equals(e.getUserId())))
                .toList();
    }

    // ========== MCP (Model Context Protocol) ==========

    /**
     * List all MCP servers with their config and runtime status.
     */
    @GetMapping("/mcp/servers")
    public List<Map<String, Object>> listMcpServers() {
        return mcpClientService.listServers(CurrentUser.requireId());
    }

    /**
     * List MCP tools currently active (from Spring AI ToolCallbacks).
     */
    @GetMapping("/mcp/tools")
    public List<Map<String, String>> listMcpTools() {
        return mcpClientService.listTools(CurrentUser.requireId());
    }

    /**
     * Add a new MCP server configuration.
     */
    @PostMapping("/mcp/servers")
    public McpServerConfig addMcpServer(@RequestBody AddMcpServerRequest request) {
        Long userId = CurrentUser.requireId();
        String id = UUID.randomUUID().toString().substring(0, 8);
        McpServerConfig config = new McpServerConfig(
                id,
                request.name(),
                request.type() != null ? request.type() : "streamable-http",
                request.command(),
                request.args() != null ? request.args() : List.of(),
                request.url(),
                true
        );
        McpServerConfig saved = mcpConfigManager.save(userId, config);
        // Auto-connect so the new server's tools are available immediately.
        mcpConnectionManager.refresh(userId);
        return saved;
    }

    /**
     * Update an MCP server configuration.
     */
    @PutMapping("/mcp/servers/{id}")
    public McpServerConfig updateMcpServer(@PathVariable String id,
                                            @RequestBody AddMcpServerRequest request) {
        Long userId = CurrentUser.requireId();
        return mcpConfigManager.get(userId, id)
                .map(existing -> {
                    McpServerConfig updated = new McpServerConfig(
                            id,
                            request.name() != null ? request.name() : existing.name(),
                            request.type() != null ? request.type() : existing.type(),
                            request.command() != null ? request.command() : existing.command(),
                            request.args() != null ? request.args() : existing.args(),
                            request.url() != null ? request.url() : existing.url(),
                            existing.enabled()
                    );
                    McpServerConfig saved = mcpConfigManager.save(userId, updated);
                    mcpConnectionManager.refresh(userId);
                    return saved;
                })
                .orElseThrow(() -> new IllegalArgumentException("MCP server not found: " + id));
    }

    /**
     * Toggle a server enabled/disabled.
     */
    @PutMapping("/mcp/servers/{id}/toggle")
    public McpServerConfig toggleMcpServer(@PathVariable String id) {
        Long userId = CurrentUser.requireId();
        return mcpConfigManager.get(userId, id)
                .map(c -> {
                    McpServerConfig saved = mcpConfigManager.save(userId, c.withEnabled(!c.enabled()));
                    mcpConnectionManager.refresh(userId);
                    return saved;
                })
                .orElseThrow(() -> new IllegalArgumentException("MCP server not found: " + id));
    }

    /**
     * Delete an MCP server configuration.
     */
    @DeleteMapping("/mcp/servers/{id}")
    public Map<String, Boolean> deleteMcpServer(@PathVariable String id) {
        Long userId = CurrentUser.requireId();
        boolean deleted = mcpConfigManager.delete(userId, id);
        if (deleted) {
            mcpConnectionManager.refresh(userId);
        }
        return Map.of("deleted", deleted);
    }

    /**
     * Reconnect to all enabled MCP servers for the current user.
     * Call after adding/removing/updating configs to apply changes.
     */
    @PostMapping("/mcp/refresh")
    public Map<String, Object> refreshMcpConnections() {
        Long userId = CurrentUser.requireId();
        mcpConnectionManager.refresh(userId);
        return Map.of("active", mcpConnectionManager.getActiveCount(userId),
                "errors", mcpConnectionManager.getConnectionErrors(userId));
    }

    // ========== Request DTOs ==========

    public record ChatRequest(String prompt, String sessionId) {}

    public record ChatWithContextRequest(String prompt, String sessionId, String additionalContext) {}

    /** API view of the latest (or one) session context-compression summary. */
    public record SessionSummaryResponse(
            String sessionId,
            boolean exists,
            Integer version,
            Long upToMessageId,
            String text,
            Map<String, Object> structure,
            List<String> pinnedFacts,
            Integer tokenCount,
            Integer sourceMessageCount,
            String model,
            String promptVersion,
            long durationMs,
            String createdAt,
            boolean compressing,
            boolean rebuildable) {}

    /** Optional rebuild parameters; {@code keepRecent} overrides the configured recent K. */
    public record SummaryRebuildRequest(Integer keepRecent) {}

    public record StopStreamRequest(String sessionId) {}

    public record ApprovalDecisionRequest(String decision) {}

    public record AddMemoryRequest(String category, String content) {}

    /**
     * Skill creation payload. {@code name}/{@code description}/{@code content} keep the
     * legacy contract; the new structured fields are optional.
     */
    public record AddSkillRequest(String name, String description, String content,
                                  String whenToUse, String whenNotToUse,
                                  String category, String subcategory) {}

    /**
     * Skill metadata patch payload for {@code PATCH /api/skills/{name}}. Every field is
     * optional: {@code null} leaves the existing value unchanged; an explicit empty string
     * is normalized by the backend (category/subcategory → 未分类, whenNotToUse → null,
     * whenToUse → current description).
     */
    public record UpdateSkillRequest(String description, String whenToUse,
                                     String whenNotToUse, String category,
                                     String subcategory) {}

    public record AddMcpServerRequest(String name, String type, String command,
                                       List<String> args, String url) {}
}
