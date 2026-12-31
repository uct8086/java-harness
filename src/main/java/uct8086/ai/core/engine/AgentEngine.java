package uct8086.ai.core.engine;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.ToolCallingAdvisor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.ApplicationContext;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import uct8086.ai.common.enums.PermissionMode;
import uct8086.ai.common.approval.ApprovalRequest;
import uct8086.ai.common.approval.ApprovalResult;
import uct8086.ai.common.approval.ApprovalStatus;
import uct8086.ai.common.approval.ToolApprovalHandler;
import uct8086.ai.common.model.AgentMessage;
import uct8086.ai.common.model.ConversationState.PendingClarify;
import uct8086.ai.common.model.TokenUsage;
import uct8086.ai.common.model.ToolExecutionContext;
import uct8086.ai.core.approval.PendingApproval;
import uct8086.ai.core.approval.ToolApprovalService;
import uct8086.ai.coordinator.model.AgentScope;
import uct8086.ai.coordinator.model.OrchestrationMode;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.core.config.ModelOptionResolver;
import uct8086.ai.core.context.ContextCompressionService;
import uct8086.ai.core.context.ContextSummaryRenderer;
import uct8086.ai.core.context.SessionSummary;
import uct8086.ai.core.conversation.QueryRewriteResult;
import uct8086.ai.core.conversation.QueryRewriteService;
import uct8086.ai.core.cost.CostTracker;
import uct8086.ai.core.permission.PermissionChecker;
import uct8086.ai.core.prompt.PromptAssembler;
import uct8086.ai.core.session.SessionManager;
import uct8086.ai.core.tool.ToolExecutionService;
import uct8086.ai.core.tool.ToolInvocationJournalService;
import uct8086.ai.core.tool.ToolRegistry;
import uct8086.ai.mcp.service.McpConnectionManager;
import uct8086.ai.metrics.ChatMetrics;
import uct8086.ai.metrics.HarnessObservabilityMetrics;
import uct8086.ai.skills.model.Skill;
import uct8086.ai.skills.service.SkillPromptBuilder;
import uct8086.ai.skills.service.SkillRegistry;
import uct8086.ai.skills.model.SkillRoutingResult;
import uct8086.ai.skills.retrieval.SkillRouter;
import uct8086.ai.memory.context.MemoryContext;
import uct8086.ai.memory.context.MemoryContextBuilder;
import uct8086.ai.memory.model.MemoryEntry;
import uct8086.ai.memory.service.MemoryVectorService;
import uct8086.ai.observability.TraceContext;
import uct8086.ai.observability.TraceContextHolder;
import uct8086.ai.observability.TraceRecorder;
import uct8086.ai.rag.context.RagCitation;
import uct8086.ai.rag.context.RagContext;
import uct8086.ai.rag.context.RagContextBuilder;
import uct8086.ai.rag.context.RagEnrichment;

@Component
public class AgentEngine {

    private static final Logger log = LoggerFactory.getLogger(AgentEngine.class);

    /** Last-resort model name for trace attributes when no model is configured anywhere. */
    static final String FALLBACK_MODEL_NAME = "unknown";

    private final ChatModel chatModel;
    private final ToolRegistry toolRegistry;
    private final ToolExecutionService toolExecutionService;
    private final PromptAssembler promptAssembler;
    private final SessionManager sessionManager;
    private final CostTracker costTracker;
    private final PermissionChecker permissionChecker;
    private final HarnessProperties properties;
    private final ApplicationContext applicationContext;
    private final McpConnectionManager mcpConnectionManager;
    private final ChatMetrics chatMetrics;
    private final SkillRegistry skillRegistry;
    private final MemoryVectorService memoryVectorService;
    private final QueryRewriteService queryRewriteService;

    @Autowired(required = false)
    private MemoryContextBuilder memoryContextBuilder;

    @Autowired(required = false)
    private SkillRouter skillRouter;

    @Autowired(required = false)
    private SkillPromptBuilder skillPromptBuilder;

    @Autowired(required = false)
    private RagContextBuilder ragContextBuilder;

    @Autowired(required = false)
    private TraceRecorder traceRecorder;

    @Autowired(required = false)
    private Environment environment;

    /** Interactive tool-approval registry (DEFAULT mode write/execute confirmation). */
    @Autowired(required = false)
    private ToolApprovalService approvalService;

    /** Best-effort tool invocation journal / side-effect idempotency service. */
    @Autowired(required = false)
    private ToolInvocationJournalService toolInvocationJournalService;

    /** Production observability metrics (agent limits, model retries, ...). */
    @Autowired(required = false)
    private HarnessObservabilityMetrics observabilityMetrics;

    /** Session context compression / rolling summary service (optional for lightweight tests). */
    @Autowired(required = false)
    private ContextCompressionService contextCompressionService;

    public AgentEngine(@Qualifier("openAiChatModel") ChatModel chatModel,
                       ToolRegistry toolRegistry,
                       ToolExecutionService toolExecutionService,
                       PromptAssembler promptAssembler,
                       SessionManager sessionManager,
                       CostTracker costTracker,
                       PermissionChecker permissionChecker,
                       HarnessProperties properties,
                       ApplicationContext applicationContext,
                       McpConnectionManager mcpConnectionManager,
                       ChatMetrics chatMetrics,
                       SkillRegistry skillRegistry,
                       MemoryVectorService memoryVectorService,
                       QueryRewriteService queryRewriteService) {
        this.chatModel = chatModel;
        this.toolRegistry = toolRegistry;
        this.toolExecutionService = toolExecutionService;
        this.promptAssembler = promptAssembler;
        this.sessionManager = sessionManager;
        this.costTracker = costTracker;
        this.permissionChecker = permissionChecker;
        this.properties = properties;
        this.applicationContext = applicationContext;
        this.mcpConnectionManager = mcpConnectionManager;
        this.chatMetrics = chatMetrics;
        this.skillRegistry = skillRegistry;
        this.memoryVectorService = memoryVectorService;
        this.queryRewriteService = queryRewriteService;
    }

    /**
     * Resolve the query sent downstream (RAG, model, tools): for main-agent turns the
     * query is rewritten against the persisted conversation state (step 1-2), while
     * sub-agent task prompts are passed through unchanged.
     */
    private QueryRewriteResult resolveQuery(Long userId, String sessionId, String rawQuery, AgentScope scope) {
        if (scope != AgentScope.MAIN) {
            return new QueryRewriteResult(rawQuery, null, false);
        }
        return queryRewriteService.rewriteAndPersist(userId, sessionId, rawQuery);
    }

    /**
     * Short-circuit a main-agent turn that needs clarification before the model is
     * invoked: persist the raw user turn and the clarification question as an
     * assistant message, and return a successful loop result with zero usage. No
     * ChatModel, RAG, memory search or tool callbacks are touched.
     */
    private AgentLoopResult clarificationResult(Long userId, String sessionId, String userPrompt,
                                                QueryRewriteResult rewriteResult) {
        PendingClarify pending = rewriteResult.state().pendingClarify();
        String question = pending.question();
        String reason = pending.reason();
        sessionManager.addMessage(userId, sessionId, AgentMessage.user(userPrompt));
        sessionManager.addMessage(userId, sessionId, AgentMessage.assistant(question));
        log.info("[CLARIFY-SHORT-CIRCUIT] session={} reason={} question='{}' (sync)",
                sessionId, reason, question);
        return AgentLoopResult.clarification(question, reason, List.of());
    }

    /**
     * Streaming counterpart of {@link #clarificationResult}: persist the user turn and
     * the clarification as an assistant message, then push a {@code session} event, a
     * {@code clarification} event (JSON object with question/reason/options) and a
     * {@code done} event with zero usage. The model is never called and no {@code error}
     * event is emitted.
     */
    private void completeClarificationStream(ActiveRun run, QueryRewriteResult rewriteResult) {
        if (!run.claimFinalized()) {
            return;
        }
        TraceContext prevCtx = TraceContextHolder.get();
        TraceContextHolder.start(run.traceContext);
        try {
            PendingClarify pending = rewriteResult.state().pendingClarify();
            String question = pending.question();
            String reason = pending.reason();
            SessionManager.ConversationSession session = run.session;
            String sid = session != null ? session.id() : run.sessionId;
            sessionManager.addMessage(run.userId, sid, AgentMessage.user(run.userPrompt));
            sessionManager.addMessage(run.userId, sid, AgentMessage.assistant(question));
            log.info("[CLARIFY-SHORT-CIRCUIT] session={} reason={} question='{}' (stream)",
                    sid, reason, question);
            boolean ok = run.sendEventRaw("session", Map.of("sessionId", sid));
            Map<String, Object> clarification = new LinkedHashMap<>();
            clarification.put("question", question);
            clarification.put("reason", reason);
            clarification.put("options", List.of());
            ok = ok && run.sendEventRaw("clarification", clarification);
            Map<String, Object> done = new LinkedHashMap<>();
            done.put("sessionId", sid);
            done.put("inputTokens", 0L);
            done.put("outputTokens", 0L);
            done.put("totalTokens", 0L);
            done.put("cost", 0.0);
            done.put("citations", List.of());
            ok = ok && run.sendEventRaw("done", done);
            if (ok) {
                run.completeEmitterQuietly();
            } else {
                run.completeWithErrorQuietly(new IllegalStateException(
                        "clarification stream delivery failed"));
            }
            Map<String, Object> extra = new LinkedHashMap<>();
            extra.put("clarification", true);
            if (rewriteResult.state() != null && rewriteResult.state().pendingClarify() != null) {
                extra.put("clarifyReason", reason);
            }
            if (run.traceCompleted.compareAndSet(false, true)) {
                recordRequestComplete(run.traceContext, run.userId, run.userPrompt,
                        rewriteResult.resolvedQuery(), AgentScope.MAIN, sid, 0, 0, 0, 0, 0.0,
                        "", ok ? "ok" : "error",
                        ok ? null : "clarification delivery failed", run.requestStart, extra);
            }
        } catch (Exception e) {
            log.error("Stream clarification delivery failed for session {}",
                    run.session != null ? run.session.id() : run.sessionId, e);
            try {
                if (run.traceCompleted.compareAndSet(false, true)) {
                    recordRequestComplete(run.traceContext, run.userId, run.userPrompt,
                            rewriteResult.resolvedQuery(), AgentScope.MAIN,
                            run.session != null ? run.session.id() : run.sessionId, 0, 0, 0, 0, 0.0,
                            "", "error", e.getMessage(), run.requestStart, null);
                }
            } finally {
                run.completeWithErrorQuietly(e);
            }
        } finally {
            removeActiveRun(run);
            restoreTraceContext(prevCtx);
        }
    }

    /**
     * Build the base system prompt, then inject a budget-bounded skill directory
     * (progressive disclosure: names/triggers/exclusions/tree only, never full
     * contents) via {@link SkillRouter}, plus relevant memories.
     *
     * <p>Skills route on the resolved query; memory retrieval uses the retrieval query
     * (subject-enriched when the understander fell back), falling back to the resolved
     * query when the retrieval query is blank.
     */
    private String buildSystemPrompt(Long userId, String resolvedQuery, String retrievalQuery,
                                     String additionalContext, Set<String> excludedTools) {
        String base = (additionalContext != null)
                ? promptAssembler.buildSystemPrompt(additionalContext, excludedTools)
                : (properties.getSystemPrompt() != null
                        ? properties.getSystemPrompt()
                        : promptAssembler.buildSystemPrompt(null, excludedTools));

        StringBuilder sb = new StringBuilder(base);
        appendSkills(sb, userId, resolvedQuery != null ? resolvedQuery : retrievalQuery);
        String memoryQuery = retrievalQuery != null && !retrievalQuery.isBlank()
                ? retrievalQuery : resolvedQuery;
        appendMemories(sb, userId, memoryQuery);

        log.info("[PROMPT-BUILD] userId={} 注入后systemPrompt长度={}", userId, sb.length());
        return sb.toString();
    }

    /**
     * Inject only the skill directory (never full contents). Production wiring uses
     * {@link SkillRouter} (tree / retrieve / rerank, using the resolved query); when the
     * router bean is unavailable (lightweight tests/callers), fall back to a static
     * directory built with the same budget settings.
     */
    private void appendSkills(StringBuilder sb, Long userId, String userPrompt) {
        long skillStart = System.currentTimeMillis();
        if (!properties.getSkills().isEnabled()) {
            log.info("[SKILL-INJECT] userId={} skills disabled, skipped", userId);
            recordSkillRoute("skipped", "skills_disabled", "disabled", 0, List.of(), 0, null, skillStart);
            return;
        }
        SkillRoutingResult routing = null;
        String skillError = null;
        int fallbackCount = 0;
        if (skillRouter != null) {
            try {
                routing = skillRouter.route(userId, userPrompt);
            } catch (Exception e) {
                skillError = e.getMessage();
                log.warn("[SKILL-INJECT] userId={} skill routing failed, skipped: {}", userId, e.getMessage());
            }
        }
        String promptText = routing == null ? null : routing.promptText();
        if ((promptText == null || promptText.isBlank()) && skillRouter == null) {
            try {
                Map<String, Skill> byName = new LinkedHashMap<>();
                List<Skill> system = skillRegistry.listSystemSkills();
                if (system != null) {
                    system.forEach(s -> byName.put(s.name(), s));
                }
                List<Skill> user = skillRegistry.listSkills(userId);
                if (user != null) {
                    user.forEach(s -> byName.put(s.name(), s));
                }
                SkillPromptBuilder builder = skillPromptBuilder != null
                        ? skillPromptBuilder : new SkillPromptBuilder(properties);
                promptText = builder.buildCatalogPrompt(new ArrayList<>(byName.values()));
                fallbackCount = byName.size();
            } catch (Exception e) {
                skillError = e.getMessage();
                log.warn("[SKILL-INJECT] userId={} fallback skill directory failed, skipped: {}",
                        userId, e.getMessage());
            }
        }
        if (promptText == null || promptText.isBlank()) {
            String mode = routing == null ? "none" : routing.mode();
            log.info("[SKILL-INJECT] userId={} 无技能目录注入 (mode={})",
                    userId, mode);
            recordSkillRoute("skipped", "no_skills", mode,
                    routing == null ? fallbackCount : routing.totalSkills(),
                    routing == null ? List.of() : routing.selectedSkills().stream().map(Skill::name).toList(),
                    0, skillError, skillStart);
            return;
        }
        sb.append("\n\n").append(promptText);
        String mode = routing == null ? "fallback" : routing.mode();
        int total = routing == null ? fallbackCount : routing.totalSkills();
        List<String> selected = routing == null ? List.of()
                : routing.selectedSkills().stream().map(Skill::name).toList();
        log.info("[SKILL-INJECT] userId={} mode={} total={} selected={} chars={}",
                userId, mode, total, selected.size(), promptText.length());
        recordSkillRoute(skillError != null ? "degraded" : "ok", null, mode, total, selected,
                promptText.length(), skillError, skillStart);
    }

    /**
     * Inject only the memories relevant to the current prompt (relevance search over
     * the vector index) rather than all of the user's memories, keeping the prompt small.
     */
    private void appendMemories(StringBuilder sb, Long userId, String userPrompt) {
        long memoryStart = System.currentTimeMillis();
        if (userPrompt == null || userPrompt.isBlank()) {
            log.info("[MEMORY-INJECT] userPrompt 为空，跳过记忆检索");
            recordMemoryRetrieve("skipped", "blank_prompt", 0, List.of(), 0, 0, null, memoryStart);
            return;
        }
        if (memoryContextBuilder == null) {
            log.info("[MEMORY-INJECT] MemoryContextBuilder 不可用，跳过记忆注入 (userId={})", userId);
            recordMemoryRetrieve("skipped", "builder_unavailable", 0, List.of(), 0, 0, null, memoryStart);
            return;
        }
        try {
            MemoryContext context = memoryContextBuilder.build(userId, userPrompt);
            if (context == null || context.text() == null || context.text().isBlank()) {
                log.info("[MEMORY-INJECT] userId={} 无相关记忆命中，未注入", userId);
                recordMemoryRetrieve("skipped", "no_hits",
                        context == null ? 0 : context.totalCandidates(), List.of(), 0, 0, null, memoryStart);
                return;
            }
            sb.append("\n\n").append(context.text());
            recordMemoryRetrieve("ok", null, context.totalCandidates(), context.injectedIds(),
                    context.text().length(), context.estimatedTokens(), null, memoryStart);
            log.info("[MEMORY-INJECT] userId={} 注入 {} 条相关记忆 (候选 {} 条, {} chars, 估算 {} tokens): {}",
                    userId, context.injectedIds().size(), context.totalCandidates(),
                    context.text().length(), context.estimatedTokens(), context.injectedIds());
        } catch (Exception e) {
            recordMemoryRetrieve("degraded", "build_error", 0, List.of(), 0, 0, e.getMessage(), memoryStart);
            log.warn("[MEMORY-INJECT] userId={} 记忆上下文构建失败，跳过注入: {}", userId, e.getMessage());
        }
    }

    /** Max number of relevant memories injected per prompt. */
    private static final int MAX_MEMORY_RESULTS = 5;

    /**
     * Load the recent conversation history (excluding the not-yet-saved current turn)
     * and convert it to Spring AI {@link Message}s, capped to the last N messages to
     * keep the prompt bounded.
     */
    private List<Message> buildHistoryMessages(Long userId, String sessionId) {
        List<AgentMessage> history = sessionManager.getMessages(userId, sessionId);
        if (history == null || history.isEmpty()) {
            log.info("[HISTORY-INJECT] userId={} session={} 历史消息 0 条（首轮对话）", userId, sessionId);
            return List.of();
        }
        int max = properties.getMaxHistoryMessages();
        // Take only the most recent N messages (the current user turn is appended
        // separately via .user(userPrompt)).
        List<AgentMessage> recent = history.size() > max
                ? history.subList(history.size() - max, history.size())
                : history;
        List<Message> result = recent.stream()
                .filter(m -> m.content() != null && !m.content().isBlank())
                .map(this::toSpringMessage)
                .toList();
        log.info("[HISTORY-INJECT] userId={} session={} 历史消息共 {} 条, 截取最近 {} 条, 实际注入 {} 条",
                userId, sessionId, history.size(), recent.size(), result.size());
        return result;
    }

    /**
     * Prepare history for one turn. When context compression is enabled and a summary
     * is available (created earlier or produced by this turn's compression), returns
     * summary + raw messages after the checkpoint (never archiving the most recent K);
     * otherwise returns the legacy recent {@code max-history-messages} window.
     */
    private PreparedHistory prepareHistory(Long userId, String sessionId, String resolvedQuery,
                                           String baseSystemPrompt) {
        if (contextCompressionService == null
                || properties.getContextCompression() == null
                || !properties.getContextCompression().isEnabled()) {
            return new PreparedHistory(buildHistoryMessages(userId, sessionId), null, false,
                    "disabled");
        }
        try {
            ContextCompressionService.PreparedContext prepared = contextCompressionService
                    .prepareContext(userId, sessionId, resolvedQuery, baseSystemPrompt);
            // history may be delivered without a summary when the pre-layer transformed
            // the legacy window; summary is optional (null = no summary block injected).
            if (prepared != null && prepared.history() != null) {
                List<Message> converted = prepared.history().stream()
                        .filter(m -> m != null && m.content() != null && !m.content().isBlank())
                        .map(this::toSpringMessage)
                        .toList();
                boolean usedSummary = prepared.summary() != null;
                log.info("[CONTEXT-COMPRESS] history assembled userId={} session={} "
                                + "usedSummary={} summaryVersion={} upToMessageId={} rawInjected={}",
                        userId, sessionId, usedSummary,
                        usedSummary ? prepared.summary().version() : null,
                        usedSummary ? prepared.summary().upToMessageId() : null,
                        converted.size());
                return new PreparedHistory(converted, prepared.summary(), usedSummary,
                        prepared.outcome());
            }
            String outcome = prepared != null ? prepared.outcome() : "failed";
            return new PreparedHistory(buildHistoryMessages(userId, sessionId), null, false,
                    outcome);
        } catch (Exception e) {
            log.warn("[CONTEXT-COMPRESS] prepare failed userId={} session={}: {}; "
                    + "fallback legacy history", userId, sessionId, e.getMessage());
            return new PreparedHistory(buildHistoryMessages(userId, sessionId), null, false,
                    "failed");
        }
    }

    /** Append the Conversation Summary block to the system prompt (never compresses the base prompt). */
    private String injectConversationSummary(String baseSystemPrompt, SessionSummary summary) {
        if (summary == null) {
            return baseSystemPrompt;
        }
        int maxChars = properties.getContextCompression() != null
                ? properties.getContextCompression().getSummaryMaxChars() : 0;
        try {
            String section = promptAssembler != null
                    ? promptAssembler.buildConversationSummarySection(summary, maxChars)
                    : null;
            if (section == null || section.isBlank()) {
                section = ContextSummaryRenderer.buildConversationSummarySection(summary, maxChars);
            }
            if (section == null || section.isBlank()) {
                return baseSystemPrompt;
            }
            return baseSystemPrompt + "\n\n" + section;
        } catch (Exception e) {
            log.warn("[CONTEXT-COMPRESS] failed to inject summary section version={}: {}",
                    summary.version(), e.getMessage());
            return baseSystemPrompt;
        }
    }

    private static Map<String, Object> withContextExtra(Map<String, Object> base,
                                                        Long summaryVersion,
                                                        boolean usedSummary,
                                                        String outcome) {
        Map<String, Object> out = base == null
                ? new LinkedHashMap<>() : new LinkedHashMap<>(base);
        if (summaryVersion != null) {
            out.put("summaryVersion", summaryVersion);
        }
        out.put("usedSummary", usedSummary);
        if (outcome != null) {
            out.put("contextCompressionOutcome", outcome);
        }
        return out;
    }

    private Map<String, Object> contextTraceExtra(ActiveRun run) {
        if (run == null) {
            return new LinkedHashMap<>();
        }
        return withContextExtra(null, run.summaryVersion, run.usedSummary,
                run.compressionOutcome);
    }

    private Map<String, Object> contextTraceExtra(PreparedHistory prepared) {
        if (prepared == null) {
            return new LinkedHashMap<>();
        }
        return withContextExtra(null,
                prepared.summary() == null ? null : (long) prepared.summary().version(),
                prepared.fromSummary(), prepared.outcome());
    }

    private record PreparedHistory(List<Message> messages, SessionSummary summary,
                                   boolean fromSummary, String outcome) {
    }

    private Message toSpringMessage(AgentMessage m) {
        return switch (m.role()) {
            case ASSISTANT -> new AssistantMessage(m.content());
            case SYSTEM -> new org.springframework.ai.chat.messages.SystemMessage(m.content());
            default -> new UserMessage(m.content());
        };
    }

    /**
     * Enrich the system prompt with knowledge retrieved through {@link RagContextBuilder}
     * (unified retrieval kernel: permissions, hybrid RRF recall, optional rerank, parent
     * expansion, citations, budget and safety notice). Degrades to the original prompt
     * when the builder or knowledge service is unavailable or returns no hits.
     */
    private RagEnrichment enrichWithRag(Long userId, String systemPrompt, String userPrompt) {
        long ragStart = System.currentTimeMillis();
        if (ragContextBuilder == null) {
            log.info("[RAG-SEARCH] RagContextBuilder 不可用，跳过 RAG");
            recordRagSkip("builder_unavailable", userPrompt, "skipped", null, ragStart);
            return RagEnrichment.none(systemPrompt);
        }
        if (userPrompt == null || userPrompt.isBlank()) {
            log.info("[RAG-SEARCH] userPrompt 为空，跳过 RAG (userId={})", userId);
            recordRagSkip("blank_query", userPrompt, "skipped", null, ragStart);
            return RagEnrichment.none(systemPrompt);
        }
        try {
            RagContext context = ragContextBuilder.build(userId, userPrompt);
            if (context == null || context.isEmpty()) {
                log.info("[RAG-ROUTE] userId={} route=none query='{}'", userId, truncate(userPrompt, 50));
                log.info("[RAG-SEARCH] userId={} query='{}' 未命中知识库，未注入", userId, truncate(userPrompt, 50));
                return RagEnrichment.none(systemPrompt);
            }
            log.info("[RAG-ROUTE] userId={} route={} strategy={} citations={}",
                    userId, context.route(), context.strategy(), context.citations().size());
            log.info("[RAG-SEARCH] userId={} query='{}' 注入 {} 条知识 (route={}, strategy={}, {} chars, 估算 {} tokens): {}",
                    userId, truncate(userPrompt, 50), context.citations().size(), context.route(),
                    context.strategy(), context.text().length(), context.estimatedTokens(),
                    context.injectedChunkIds());
            return new RagEnrichment(systemPrompt + "\n\n" + context.text(), context.citations());
        } catch (Exception e) {
            recordRagSkip("builder_error", userPrompt, "error", e.getMessage(), ragStart);
            log.warn("[RAG-SEARCH] RAG enrichment failed, continuing without knowledge context: {}", e.getMessage());
            return RagEnrichment.none(systemPrompt);
        }
    }

    // ========== Trace / observability helpers ==========

    private TraceContext ensureTraceContext(Long userId, String sessionId) {
        TraceContext current = TraceContextHolder.current().orElse(null);
        if (current != null) {
            TraceContext updated = current.withUserAndSession(userId, sessionId);
            TraceContextHolder.start(updated);
            return updated;
        }
        TraceContext created = traceRecorder != null ? traceRecorder.startTrace(null, userId, sessionId) : null;
        if (created == null) {
            created = new TraceContext(UUID.randomUUID().toString(), userId, sessionId,
                    UUID.randomUUID().toString());
        }
        TraceContextHolder.start(created);
        return created;
    }

    private void restoreTraceContext(TraceContext previous) {
        if (previous != null) {
            TraceContextHolder.start(previous);
        } else {
            TraceContextHolder.clear();
        }
    }

    private void traceRecord(String stage, String name, String status, long start,
                             Map<String, Object> attributes) {
        if (traceRecorder == null) {
            return;
        }
        long duration = start <= 0 ? 0 : Math.max(0, System.currentTimeMillis() - start);
        Map<String, Object> attrs = attributes == null
                ? new LinkedHashMap<>() : new LinkedHashMap<>(attributes);
        attrs.putIfAbsent("durationMs", duration);
        traceRecorder.record(stage, name, status, duration, attrs);
    }

    // ========== Interactive tool approval (DEFAULT permission mode) ==========

    /**
     * Synchronous runs have no interactive approval channel: by default every tool
     * that requires approval is denied with an explicit error (fail-closed). Setting
     * {@code uct8086.ai.approval.sync-auto-approve=true} explicitly opts into
     * auto-approval (never the default).
     */
    private ToolApprovalHandler syncApprovalHandler(Long userId, String sessionId) {
        return request -> {
            if (request == null) {
                return ApprovalResult.unavailable("审批请求无效，未执行工具");
            }
            long start = System.currentTimeMillis();
            Map<String, Object> attrs = new LinkedHashMap<>();
            attrs.put("toolName", request.toolName());
            attrs.put("category", request.category());
            attrs.put("sessionId", sessionId);
            if (properties.getApproval().isSyncAutoApprove()) {
                log.warn("[TOOL-APPROVAL] sync auto-approve enabled tool={} user={} session={}",
                        request.toolName(), userId, sessionId);
                attrs.put("autoApproved", true);
                attrs.put("status", ApprovalStatus.APPROVED.name());
                traceRecord("approval", "decision", "approved", start, attrs);
                return ApprovalResult.approved(null);
            }
            log.info("[TOOL-APPROVAL] sync request denied tool={} user={} session={} reason=sync_no_channel",
                    request.toolName(), userId, sessionId);
            attrs.put("reason", "sync_no_channel");
            attrs.put("status", ApprovalStatus.DENIED.name());
            traceRecord("approval", "decision", "denied", start, attrs);
            return ApprovalResult.denied(null,
                    "当前为同步对话接口（无交互审批通道），已默认拒绝需要审批的工具 '"
                            + request.toolName() + "'；请使用流式对话确认或切换权限模式");
        };
    }

    /**
     * Streaming approval handler: register a pending approval, emit the SSE
     * {@code approval_required} event, block (per-run serialized) for the decision via
     * {@link ToolApprovalService#await}, emit {@code approval_resolved}, clean up in
     * {@code finally}. Cancellation of the run wakes the wait immediately.
     */
    private ToolApprovalHandler streamApprovalHandler(ActiveRun run) {
        return request -> {
            if (request == null) {
                return ApprovalResult.unavailable("审批请求无效，未执行工具");
            }
            if (run.isCancelled()) {
                return ApprovalResult.cancelled(null,
                        "审批已取消，未执行工具 '" + request.toolName() + "'");
            }
            ToolApprovalService service = approvalService;
            if (service == null) {
                log.warn("[TOOL-APPROVAL] approval service unavailable, fail-closed tool={}",
                        request.toolName());
                return ApprovalResult.unavailable(
                        "审批服务不可用，已拒绝执行工具 '" + request.toolName() + "'");
            }
            // Serialize approvals within one run: a second side-effecting tool waits for
            // the previous approval to finish before raising its own prompt (if any).
            synchronized (run.approvalLock) {
                if (run.isCancelled()) {
                    return ApprovalResult.cancelled(null,
                            "审批已取消，未执行工具 '" + request.toolName() + "'");
                }
                ApprovalRequest withRun = request.withRunId(run.runId);
                PendingApproval pending = service.create(withRun);
                if (pending == null) {
                    log.warn("[TOOL-APPROVAL] pending limit reached, fail-closed tool={}",
                            request.toolName());
                    return ApprovalResult.denied(null,
                            "审批请求过多（超过上限 " + service.maxPending()
                                    + "），已拒绝执行工具 '" + request.toolName() + "'");
                }
                long start = System.currentTimeMillis();
                String sid = run.session != null ? run.session.id() : run.sessionId;
                try {
                    Map<String, Object> payload = new LinkedHashMap<>();
                    payload.put("approvalId", pending.approvalId());
                    payload.put("sessionId", sid);
                    payload.put("toolName", pending.toolName());
                    payload.put("category", pending.category());
                    payload.put("arguments", pending.arguments());
                    payload.put("timeoutSeconds", pending.timeoutSeconds());
                    payload.put("requestedAt", pending.createdAtMs());
                    payload.put("message", "工具 '" + pending.toolName() + "' 需要你的审批后才会执行");
                    log.info("[TOOL-APPROVAL] requested approvalId={} tool={} category={} user={} session={} timeoutSeconds={}",
                            pending.approvalId(), pending.toolName(), pending.category(),
                            run.userId, sid, pending.timeoutSeconds());
                    traceApproval(pending, "request", ApprovalStatus.PENDING, start, null);
                    if (!run.sendEvent("approval_required", payload)) {
                        ApprovalResult cancelled = service.cancel(pending);
                        traceApproval(pending, "decision", cancelled.status(), start, "send_failed");
                        return cancelled;
                    }
                    ApprovalResult result = service.await(pending, run::isCancelled);
                    log.info("[TOOL-APPROVAL] resolved approvalId={} tool={} status={} user={} session={}",
                            pending.approvalId(), pending.toolName(), result.status(), run.userId, sid);
                    traceApproval(pending, "decision", result.status(), start, null);
                    if (!run.isCancelled() && !run.isFinalized()) {
                        Map<String, Object> resolved = new LinkedHashMap<>();
                        resolved.put("approvalId", pending.approvalId());
                        resolved.put("toolName", pending.toolName());
                        resolved.put("status", result.status().name());
                        run.sendEvent("approval_resolved", resolved);
                    }
                    return result;
                } finally {
                    service.remove(pending.approvalId());
                }
            }
        };
    }

    private void traceApproval(PendingApproval pending, String name, ApprovalStatus status,
                               long start, String reason) {
        if (traceRecorder == null) {
            return;
        }
        Map<String, Object> attrs = new LinkedHashMap<>();
        attrs.put("approvalId", pending.approvalId());
        attrs.put("toolName", pending.toolName());
        attrs.put("category", pending.category());
        attrs.put("sessionId", pending.sessionId());
        attrs.put("timeoutSeconds", pending.timeoutSeconds());
        attrs.put("status", status == null ? null : status.name());
        if (reason != null) {
            attrs.put("reason", reason);
        }
        String traceStatus = status == null ? "pending" : status.name().toLowerCase(java.util.Locale.ROOT);
        traceRecord("approval", name, traceStatus, start, attrs);
    }

    private void recordRequestStart(String rawQuery, String sessionId, AgentScope scope) {
        if (traceRecorder == null) {
            return;
        }
        Map<String, Object> attrs = new LinkedHashMap<>();
        attrs.put("rawQuery", rawQuery);
        attrs.put("scope", scope == null ? null : scope.name());
        attrs.put("sessionId", sessionId);
        traceRecorder.record("request.start", "agent.request", "ok", 0L, attrs);
    }

    private void recordRequestComplete(TraceContext ctx, Long userId, String rawQuery,
                                       String resolvedQuery, AgentScope scope, String sessionId,
                                       int turns, int toolCalls, long inputTokens,
                                       long outputTokens, double cost, String answer,
                                       String status, String error, long requestStart,
                                       Map<String, Object> extra) {
        if (traceRecorder == null) {
            return;
        }
        long duration = requestStart <= 0 ? 0 : Math.max(0, System.currentTimeMillis() - requestStart);
        Map<String, Object> attrs = new LinkedHashMap<>();
        if (extra != null) {
            attrs.putAll(extra);
        }
        attrs.put("rawQuery", rawQuery);
        attrs.put("resolvedQuery", resolvedQuery);
        attrs.put("scope", scope == null ? null : scope.name());
        attrs.put("sessionId", sessionId);
        attrs.put("turns", turns);
        attrs.put("toolCallCount", toolCalls);
        attrs.put("inputTokens", inputTokens);
        attrs.put("outputTokens", outputTokens);
        attrs.put("cost", cost);
        if (answer != null && !answer.isEmpty()) {
            attrs.put("answerPreview", truncate(answer, 500));
        }
        attrs.put("status", status);
        if (error != null) {
            attrs.put("error", error);
        }
        attrs.put("durationMs", duration);
        traceRecorder.completeTrace(ctx, status, duration, attrs);
    }

    private void recordQueryRewrite(String rawQuery, QueryRewriteResult result, long start) {
        if (traceRecorder == null) {
            return;
        }
        Map<String, Object> attrs = new LinkedHashMap<>();
        attrs.put("rawQuery", rawQuery);
        attrs.put("resolvedQuery", result == null ? null : result.resolvedQuery());
        attrs.put("retrievalQuery", result == null ? null : result.retrievalQuery());
        attrs.put("rewritten", result != null && result.rewritten());
        attrs.put("needsClarify", result != null && result.needsClarification());
        attrs.put("source", result == null || result.source() == null ? null : result.source().name());
        attrs.put("model", result == null ? null : result.model());
        attrs.put("confidence", result == null ? 0.0 : result.confidence());
        attrs.put("degraded", result != null && result.degraded());
        attrs.put("errorReason", result == null ? null : result.errorReason());
        Map<String, Object> slots = new LinkedHashMap<>();
        if (result != null && result.state() != null) {
            result.state().slots().forEach((key, slot) -> {
                if (key != null && slot != null && slot.value() != null) {
                    slots.put(key, slot.value());
                }
            });
        }
        attrs.put("slots", slots);
        attrs.put("elapsedMs", Math.max(0, System.currentTimeMillis() - start));
        traceRecord("query_rewrite", "rewrite", "ok", start, attrs);
    }

    /** Retrieve query for memory/RAG: retrievalQuery when present, else resolvedQuery. */
    private static String effectiveRetrievalQuery(QueryRewriteResult result, String fallback) {
        if (result == null) {
            return fallback;
        }
        String retrieval = result.retrievalQuery();
        if (retrieval != null && !retrieval.isBlank()) {
            return retrieval;
        }
        String resolved = result.resolvedQuery();
        return resolved != null && !resolved.isBlank() ? resolved : fallback;
    }

    private void recordSkillRoute(String status, String reason, String mode, int skillCount,
                                  List<String> selectedSkills, int chars, String error, long start) {
        if (traceRecorder == null) {
            return;
        }
        Map<String, Object> attrs = new LinkedHashMap<>();
        attrs.put("mode", mode);
        attrs.put("skillCount", skillCount);
        attrs.put("selectedSkills", selectedSkills == null ? List.of() : selectedSkills);
        attrs.put("chars", chars);
        if (reason != null) {
            attrs.put("reason", reason);
        }
        if (error != null) {
            attrs.put("error", error);
        }
        traceRecord("skill_route", "skills", status, start, attrs);
    }

    private void recordMemoryRetrieve(String status, String reason, int candidateCount,
                                      List<String> injectedIds, int chars, int estimatedTokens,
                                      String error, long start) {
        if (traceRecorder == null) {
            return;
        }
        Map<String, Object> attrs = new LinkedHashMap<>();
        attrs.put("candidateCount", candidateCount);
        attrs.put("injectedIds", injectedIds == null ? List.of() : injectedIds);
        attrs.put("chars", chars);
        attrs.put("estimatedTokens", estimatedTokens);
        if (reason != null) {
            attrs.put("reason", reason);
        }
        if (error != null) {
            attrs.put("error", error);
        }
        traceRecord("memory_retrieve", "memory", status, start, attrs);
    }

    private void recordRagSkip(String reason, String query, String status, String error, long start) {
        if (traceRecorder == null) {
            return;
        }
        long duration = Math.max(0, System.currentTimeMillis() - start);
        Map<String, Object> routeAttrs = new LinkedHashMap<>();
        routeAttrs.put("route", "none");
        routeAttrs.put("reason", reason);
        routeAttrs.put("wikiFirst",
                properties.getRag().isWikiEnabled() && properties.getRag().isWikiFirstEnabled());
        routeAttrs.put("query", query);
        routeAttrs.put("durationMs", duration);
        traceRecorder.record("rag_route", "router", status, duration, routeAttrs);
        Map<String, Object> retrieveAttrs = new LinkedHashMap<>();
        retrieveAttrs.put("route", "none");
        retrieveAttrs.put("strategy", "none");
        retrieveAttrs.put("reason", reason);
        retrieveAttrs.put("query", query);
        retrieveAttrs.put("durationMs", duration);
        if (error != null) {
            retrieveAttrs.put("error", error);
        }
        traceRecorder.record("rag_retrieve", "retrieve", status, duration, retrieveAttrs);
    }

    private void recordLlmCall(TraceContext ctx, String mode, TokenUsage usage, long durationMs,
                               String status, String error) {
        recordLlmCall(ctx, mode, usage, durationMs, status, error, null);
    }

    private void recordLlmCall(TraceContext ctx, String mode, TokenUsage usage, long durationMs,
                               String status, String error, Map<String, Object> extra) {
        if (traceRecorder == null) {
            return;
        }
        Map<String, Object> attrs = new LinkedHashMap<>();
        if (extra != null) {
            attrs.putAll(extra);
        }
        attrs.put("model", resolveModelName());
        attrs.put("mode", mode);
        attrs.put("inputTokens", usage == null ? 0L : usage.inputTokens());
        attrs.put("outputTokens", usage == null ? 0L : usage.outputTokens());
        attrs.put("cost", usage == null ? 0.0 : usage.cost());
        attrs.put("durationMs", Math.max(0, durationMs));
        attrs.put("status", status);
        if (error != null) {
            attrs.put("error", error);
        }
        traceRecorder.record(ctx, "llm_call", "chat", status, Math.max(0, durationMs), attrs);
    }

    /**
     * Resolve the effective chat model name recorded on {@code llm_call} trace events.
     * Priority: explicit {@code uct8086.ai.model} override, then Spring AI configuration
     * {@code spring.ai.openai.chat.options.model} (which resolves {@code SPRING_AI_MODEL}
     * in application.yml), then the {@code SPRING_AI_MODEL} environment variable, then
     * the ChatModel default options, and finally a non-empty fallback.
     */
    String resolveModelName() {
        if (properties.getModel() != null && !properties.getModel().isBlank()) {
            return properties.getModel().trim();
        }
        String fromEnvironment = environmentProperty("spring.ai.openai.chat.options.model");
        if (fromEnvironment != null && !fromEnvironment.isBlank()) {
            return fromEnvironment.trim();
        }
        try {
            var options = chatModel != null ? chatModel.getOptions() : null;
            if (options != null && options.getModel() != null && !options.getModel().isBlank()) {
                return options.getModel().trim();
            }
        } catch (Exception ignored) {
            // A custom ChatModel may not expose options; fall through to other sources.
        }
        String fromEnvVar = System.getenv("SPRING_AI_MODEL");
        if (fromEnvVar != null && !fromEnvVar.isBlank()) {
            return fromEnvVar.trim();
        }
        return FALLBACK_MODEL_NAME;
    }

    /**
     * Effective chat model for a run: an explicit per-run override is resolved through
     * {@link ModelOptionResolver} and set explicitly on the request options (never the
     * library's implicit {@code gpt-5-mini} default); otherwise the configured model is
     * used unchanged.
     */
    private String effectiveRunModel(AgentRunOptions options) {
        if (options == null || options.model() == null || options.model().isBlank()) {
            return properties.getModel();
        }
        String resolved = ModelOptionResolver.resolveModel(
                options.model(), chatModel, environment, properties.getModel());
        if (resolved == null || resolved.isBlank()) {
            throw new IllegalArgumentException(
                    "per-run agentModel could not be resolved explicitly: " + options.model());
        }
        return resolved;
    }

    private double effectiveRunTemperature(AgentRunOptions options) {
        if (options != null && options.temperature() != null) {
            return options.temperature();
        }
        return properties.getTemperature();
    }

    private static String appendSystemPromptSuffix(String base, String suffix) {
        if (suffix == null || suffix.isBlank()) {
            return base;
        }
        String prefix = base == null ? "" : base;
        return prefix + "\n\n--- System Prompt Suffix ---\n" + suffix.strip() + "\n";
    }

    private String environmentProperty(String key) {
        if (environment != null) {
            try {
                String value = environment.getProperty(key);
                if (value != null && !value.isBlank()) {
                    return value;
                }
            } catch (Exception ignored) {
                // ignore and try the application context environment
            }
        }
        if (applicationContext != null) {
            try {
                Environment contextEnvironment = applicationContext.getEnvironment();
                if (contextEnvironment != null) {
                    String value = contextEnvironment.getProperty(key);
                    if (value != null && !value.isBlank()) {
                        return value;
                    }
                }
            } catch (Exception ignored) {
                // fall through to env var / fallback
            }
        }
        return null;
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }

    public AgentLoopResult execute(Long userId, String userPrompt, String sessionId) {
        return execute(userId, userPrompt, sessionId, null, AgentScope.MAIN);
    }

    public AgentLoopResult execute(Long userId, String userPrompt, String sessionId, String additionalContext) {
        return execute(userId, userPrompt, sessionId, additionalContext, AgentScope.MAIN);
    }

    /**
     * Full entry point with an explicit orchestration scope. Sub-agent runs
     * (spawned via the 'agent' tool, continued via 'send_message', or dequeued
     * from the SUBTASK queue) pass {@link AgentScope#SUBAGENT}, which lets the
     * engine apply the configured {@link OrchestrationMode} topology — e.g.
     * COORDINATOR hides the orchestration primitives from sub-agents.
     */
    public AgentLoopResult execute(Long userId, String userPrompt, String sessionId, String additionalContext, AgentScope scope) {
        return executeInternal(userId, userPrompt, sessionId, additionalContext, scope, null,
                defaultDepth(scope), defaultAgentName(scope), null, AgentRunOptions.NONE);
    }

    /**
     * Sync entry point with an explicit per-run working directory override.
     *
     * <p>The override is used only to build this run's {@link ToolExecutionContext} (all
     * file tools and path permission rules resolve relative paths against it), so each
     * evaluation trial can run inside its own workspace sandbox without affecting chat /
     * streaming runs. When {@code workingDirectoryOverride} is null the configured
     * {@code uct8086.ai.working-directory} is used as before.
     */
    public AgentLoopResult execute(Long userId, String userPrompt, String sessionId,
                                   String additionalContext, AgentScope scope,
                                   Path workingDirectoryOverride) {
        return executeInternal(userId, userPrompt, sessionId, additionalContext, scope,
                workingDirectoryOverride, defaultDepth(scope), defaultAgentName(scope), null,
                AgentRunOptions.NONE);
    }

    /**
     * Sync entry point with explicit orchestration depth/parent name and an optional
     * shared cancellation signal (used by {@code agent}/{@code send_message} so a
     * sub-agent run can be cooperatively stopped from another instance via the shared
     * registry STOPPED marker). The signal is checked at the same checkpoints as the
     * local run cancel flag (prompt/RAG/tool-callback/model-retry boundaries); it is
     * best-effort and throttled by the caller.
     */
    public AgentLoopResult execute(Long userId, String userPrompt, String sessionId,
                                   String additionalContext, AgentScope scope,
                                   Path workingDirectoryOverride, int agentDepth,
                                   String agentName, BooleanSupplier externalCancel) {
        return execute(userId, userPrompt, sessionId, additionalContext, scope,
                workingDirectoryOverride, agentDepth, agentName, externalCancel,
                AgentRunOptions.NONE);
    }

    /**
     * Sync entry point with explicit per-run execution overrides (model, temperature,
     * appended system prompt suffix) used by evaluation single-run overrides and A/B
     * experiment variants. Overrides apply only to this call and never mutate shared
     * configuration, so concurrent runs stay isolated.
     */
    public AgentLoopResult execute(Long userId, String userPrompt, String sessionId,
                                   String additionalContext, AgentScope scope,
                                   Path workingDirectoryOverride, int agentDepth,
                                   String agentName, BooleanSupplier externalCancel,
                                   AgentRunOptions runOptions) {
        return executeInternal(userId, userPrompt, sessionId, additionalContext, scope,
                workingDirectoryOverride, Math.max(0, agentDepth), agentName, externalCancel,
                runOptions);
    }

    private static int defaultDepth(AgentScope scope) {
        return scope == AgentScope.SUBAGENT ? 1 : 0;
    }

    private static String defaultAgentName(AgentScope scope) {
        return scope == AgentScope.SUBAGENT ? null : "main";
    }

    /**
     * Orchestration primitives hidden from a run, per the configured mode:
     * LOCAL hides them from everyone; COORDINATOR hides them from sub-agents
     * (star topology — only the main agent orchestrates); SWARM hides nothing.
     */
    private Set<String> orchestrationExcludedTools(AgentScope scope, int agentDepth) {
        OrchestrationMode mode = properties.getOrchestration().getMode();
        Set<String> excluded = new java.util.HashSet<>();
        if (mode.excludesOrchestrationTools(scope == AgentScope.SUBAGENT)) {
            excluded.addAll(OrchestrationMode.ORCHESTRATION_TOOLS);
        }
        int maxDepth = Math.max(0, properties.getOrchestration().getMaxSubagentDepth());
        if (agentDepth >= maxDepth) {
            // Recursion depth limit: hide the 'agent' spawn tool at the deepest level.
            excluded.add("agent");
        }
        return excluded.isEmpty() ? Set.of() : Set.copyOf(excluded);
    }

    // Bounded thread pool for streaming agent execution (avoids unbounded thread creation).
    private final ExecutorService streamExecutor = new ThreadPoolExecutor(
            2, 8, 60L, TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(50),
            r -> {
                Thread t = new Thread(r, "uct8086-stream-" + System.nanoTime());
                t.setDaemon(true);
                return t;
            },
            (r, executor) -> {
                log.error("Stream task rejected: executor queue full");
                throw new RejectedExecutionException("Stream task rejected: executor queue full");
            });

    /**
     * Active agent runs keyed by the effective session id. Values are either streaming
     * runs or best-effort synchronous runs; a newer run for the same session supersedes
     * (cancels) the older one. User isolation is enforced by comparing
     * {@link ActiveRun#userId} in {@link #cancelStream(Long, String)}.
     */
    private final ConcurrentHashMap<String, ActiveRun> activeRuns = new ConcurrentHashMap<>();

    /**
     * Cancels the active run of one session owned by {@code userId}.
     *
     * @return {@code true} if an active run was found and cancellation was claimed;
     *         {@code false} when there is no active run, it is already finished, or it
     *         belongs to another user (idempotent, never throws).
     */
    public boolean cancelStream(Long userId, String sessionId) {
        if (userId == null || sessionId == null || sessionId.isBlank()) {
            return false;
        }
        ActiveRun run = activeRuns.get(sessionId);
        if (run == null || !userId.equals(run.userId)) {
            return false;
        }
        return run.cancelFromServer("user");
    }

    private void registerRun(ActiveRun run, String key) {
        if (key == null || key.isBlank()) {
            return;
        }
        String oldKey = run.sessionId;
        ActiveRun previous = activeRuns.get(key);
        if (previous != null && previous != run) {
            log.info("[CHAT] superseding active run session={} previousUser={} newUser={}",
                    key, previous.userId, run.userId);
            previous.cancelFromServer("superseded");
        }
        ActiveRun raced = activeRuns.put(key, run);
        if (raced != null && raced != run) {
            raced.cancelFromServer("superseded");
            activeRuns.put(key, run);
        }
        run.sessionId = key;
        if (oldKey != null && !oldKey.equals(key)) {
            activeRuns.remove(oldKey, run);
        }
    }

    private void removeActiveRun(ActiveRun run) {
        if (run == null) {
            return;
        }
        String key = run.sessionId;
        if (key != null) {
            activeRuns.remove(key, run);
        }
    }

    /**
     * Handle for one active agent run (streaming or best-effort synchronous), registered
     * by its effective session id so another HTTP request can cancel it.
     *
     * <p>{@link #finalized} is the single terminal gate: normal completion, error,
     * upstream cancellation and user cancellation all race for
     * {@code CAS(false, true)} so exactly one path persists messages, records cost/trace,
     * notifies the client and removes the registry entry. {@link #cancelled} is set
     * immediately after the cancel path claims {@link #finalized} and is checked by the
     * Reactor {@code doOnNext} and by every heavy-stage checkpoint.
     */
    private final class ActiveRun {
        final String runId = UUID.randomUUID().toString();
        final Long userId;
        final String userPrompt;
        final SseEmitter emitter;
        final boolean sync;
        final AgentScope scope;
        final long requestStart;
        final BooleanSupplier externalCancel;
        final AtomicBoolean cancelled = new AtomicBoolean(false);
        final AtomicBoolean finalized = new AtomicBoolean(false);
        final AtomicBoolean traceCompleted = new AtomicBoolean(false);
        final AtomicReference<Disposable> subscription = new AtomicReference<>();
        final Object textLock = new Object();
        final Object approvalLock = new Object();
        final StringBuilder partialText = new StringBuilder();
        final AtomicLong inputTokens = new AtomicLong();
        final AtomicLong outputTokens = new AtomicLong();
        AgentLoopStats stats = new AgentLoopStats();
        volatile AgentLoopGuard guard;
        volatile TraceContext traceContext;
        volatile String sessionId;
        volatile SessionManager.ConversationSession session;
        volatile String resolvedQuery;
        volatile String systemPrompt;
        volatile List<RagCitation> citations = List.of();
        volatile boolean llmStarted;
        volatile boolean userMessageSaved;
        volatile Thread workerThread;
        volatile long startTime;
        volatile Long summaryVersion;
        volatile boolean usedSummary;
        volatile String compressionOutcome;

        ActiveRun(Long userId, String userPrompt, String sessionId, SseEmitter emitter,
                  boolean sync, AgentScope scope, long requestStart, TraceContext traceContext,
                  BooleanSupplier externalCancel) {
            this.userId = userId;
            this.userPrompt = userPrompt;
            this.sessionId = sessionId;
            this.emitter = emitter;
            this.sync = sync;
            this.scope = scope == null ? AgentScope.MAIN : scope;
            this.requestStart = requestStart;
            this.traceContext = traceContext;
            this.externalCancel = externalCancel;
            this.resolvedQuery = userPrompt;
        }

        boolean isCancelled() {
            if (cancelled.get()) {
                return true;
            }
            if (externalCancel != null) {
                try {
                    if (externalCancel.getAsBoolean()) {
                        cancelled.set(true);
                        return true;
                    }
                } catch (Exception ignored) {
                    // external cancellation is best-effort; never break the run
                }
            }
            return false;
        }

        boolean isFinalized() {
            return finalized.get();
        }

        boolean claimFinalized() {
            return finalized.compareAndSet(false, true);
        }

        long elapsed() {
            long base = startTime > 0 ? startTime : requestStart;
            return Math.max(0, System.currentTimeMillis() - base);
        }

        /**
         * Cancel requested by the stop endpoint, by an emitter timeout/disconnect
         * callback, or by a failed SSE send.
         */
        boolean cancelFromServer(String reason) {
            if (!claimFinalized()) {
                return false;
            }
            cancelled.set(true);
            cancelPendingApprovals();
            if (sync) {
                Thread worker = workerThread;
                if (worker != null && worker != Thread.currentThread()) {
                    worker.interrupt();
                }
                finalizeCancelledSync(reason);
                return true;
            }
            // Stop the upstream Reactor subscription first so no further tokens/tools run.
            Disposable sub = subscription.getAndSet(null);
            if (sub != null) {
                try {
                    sub.dispose();
                } catch (Exception e) {
                    log.debug("Dispose during cancel failed for session {}: {}", sessionId, e.getMessage());
                }
            }
            finalizeCancelledStream(reason);
            sendCancelledAndComplete();
            return true;
        }

        /** Upstream Reactor cancellation that was not initiated by {@link #cancelFromServer}. */
        void cancelFromUpstream(String reason) {
            if (!claimFinalized()) {
                return;
            }
            cancelled.set(true);
            cancelPendingApprovals();
            if (sync) {
                finalizeCancelledSync(reason);
            } else {
                finalizeCancelledStream(reason);
                sendCancelledAndComplete();
            }
        }

        /** Safety net for completion/error callbacks that observe a cancelled run not yet finalized. */
        void ensureCancelledFinalized(String reason) {
            if (!cancelled.get()) {
                return;
            }
            if (!claimFinalized()) {
                return;
            }
            cancelPendingApprovals();
            if (sync) {
                finalizeCancelledSync(reason);
            } else {
                Disposable sub = subscription.getAndSet(null);
                if (sub != null) {
                    try {
                        sub.dispose();
                    } catch (Exception ignored) {
                    }
                }
                finalizeCancelledStream(reason);
                sendCancelledAndComplete();
            }
        }

        /** Wake any tool thread blocked waiting for approval of this run. */
        void cancelPendingApprovals() {
            ToolApprovalService service = approvalService;
            if (service != null) {
                service.cancelByRun(runId);
            }
        }

        void bindEmitterCallbacks() {
            if (emitter == null || sync) {
                return;
            }
            try {
                emitter.onCompletion(() -> {
                    if (!finalized.get()) {
                        cancelFromServer("client_completion");
                    }
                });
                emitter.onTimeout(() -> {
                    if (!finalized.get()) {
                        cancelFromServer("timeout");
                    }
                });
                emitter.onError(throwable -> {
                    if (!finalized.get()) {
                        cancelFromServer("client_error");
                    }
                });
            } catch (Exception e) {
                log.warn("[CHAT-STREAM] failed to bind emitter callbacks session={}: {}",
                        sessionId, e.getMessage());
            }
        }

        /** Send an event while the run is live; a failed send is treated as a disconnect. */
        boolean sendEvent(String name, Object data) {
            if (emitter == null || isCancelled() || isFinalized()) {
                return false;
            }
            try {
                emitter.send(SseEmitter.event().name(name).data(data));
                return true;
            } catch (Exception e) {
                log.info("[CHAT-STREAM] send '{}' failed session={}: {}", name, sessionId, e.getMessage());
                cancelFromServer("send_failed");
                return false;
            }
        }

        boolean sendEventRaw(String name, Object data) {
            if (emitter == null) {
                return false;
            }
            try {
                emitter.send(SseEmitter.event().name(name).data(data));
                return true;
            } catch (Exception e) {
                log.info("[CHAT-STREAM] send '{}' failed session={}: {}", name, sessionId, e.getMessage());
                return false;
            }
        }

        void sendCancelledAndComplete() {
            if (emitter == null || sync) {
                return;
            }
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("sessionId", sessionId);
            payload.put("cancelled", true);
            sendEventRaw("cancelled", payload);
            completeEmitterQuietly();
        }

        void completeEmitterQuietly() {
            if (emitter == null) {
                return;
            }
            try {
                emitter.complete();
            } catch (Exception ignored) {
            }
        }

        void completeWithErrorQuietly(Throwable error) {
            if (emitter == null) {
                return;
            }
            try {
                emitter.completeWithError(error);
            } catch (Exception ignored) {
            }
        }

        void finalizeCancelledStream(String reason) {
            TraceContext prevCtx = TraceContextHolder.get();
            TraceContextHolder.start(traceContext);
            try {
                String partial;
                synchronized (textLock) {
                    partial = partialText.toString();
                }
                SessionManager.ConversationSession s = session;
                String sid = s != null ? s.id() : sessionId;
                long in = inputTokens.get();
                long out = outputTokens.get();
                boolean hadLlm = llmStarted || in > 0 || out > 0 || !partial.isEmpty();
                TokenUsage usage;
                if (in > 0 || out > 0) {
                    if (in == 0) {
                        in = estimateTokens(systemPrompt) + estimateTokens(resolvedQuery);
                    }
                    if (out == 0) {
                        out = estimateTokens(partial);
                    }
                    usage = TokenUsage.of(in, out);
                } else if (hadLlm) {
                    in = estimateTokens(systemPrompt) + estimateTokens(resolvedQuery);
                    out = estimateTokens(partial);
                    usage = TokenUsage.of(in, out);
                } else {
                    usage = new TokenUsage();
                }
                try {
                    if (s != null && partial != null && !partial.isEmpty()) {
                        sessionManager.addMessage(userId, s.id(), AgentMessage.assistant(partial));
                    }
                } catch (Exception e) {
                    log.warn("[CHAT-STREAM] failed to save partial answer session={}: {}", sid, e.getMessage());
                }
                if (s != null && hadLlm) {
                    try {
                        costTracker.record(userId, s.id(), usage);
                    } catch (Exception e) {
                        log.warn("[CHAT-STREAM] failed to record cancelled usage session={}: {}", sid, e.getMessage());
                    }
                }
                long elapsed = elapsed();
                int turns = stats.turns();
                int toolCalls = stats.toolCalls();
                if (traceCompleted.compareAndSet(false, true)) {
                    Map<String, Object> extra = new LinkedHashMap<>();
                    extra.put("cancelled", true);
                    recordLlmCall(traceContext, "stream",
                            hadLlm ? usage : new TokenUsage(), elapsed, "error", "cancelled", extra);
                    extra.putAll(contextTraceExtra(this));
                    recordRequestComplete(traceContext, userId, userPrompt, resolvedQuery,
                            AgentScope.MAIN, sid, turns, toolCalls,
                            hadLlm ? usage.inputTokens() : 0L,
                            hadLlm ? usage.outputTokens() : 0L,
                            hadLlm ? usage.cost() : 0.0,
                            partial, "error", "cancelled", requestStart, extra);
                }
                log.info("[CHAT-STREAM] cancelled session={} user={} partialChars={} reason={}",
                        sid, userId, partial.length(), reason);
            } catch (Exception e) {
                log.warn("[CHAT-STREAM] cancel finalization failed session={}: {}",
                        sessionId, e.getMessage());
            } finally {
                removeActiveRun(this);
                restoreTraceContext(prevCtx);
            }
        }

        void finalizeCancelledSync(String reason) {
            TraceContext prevCtx = TraceContextHolder.get();
            TraceContextHolder.start(traceContext);
            try {
                String sid = session != null ? session.id() : sessionId;
                long elapsed = elapsed();
                if (traceCompleted.compareAndSet(false, true)) {
                    Map<String, Object> extra = new LinkedHashMap<>();
                    extra.put("cancelled", true);
                    extra.putAll(contextTraceExtra(this));
                    recordLlmCall(traceContext, "sync", new TokenUsage(), elapsed, "error", "cancelled", extra);
                    recordRequestComplete(traceContext, userId, userPrompt, resolvedQuery,
                            scope, sid, stats.turns(), stats.toolCalls(), 0, 0, 0.0,
                            "", "error", "cancelled", requestStart, extra);
                }
                log.info("[CHAT] cancelled session={} user={} reason={}", sid, userId, reason);
            } finally {
                removeActiveRun(this);
                restoreTraceContext(prevCtx);
            }
        }
    }

    /**
     * Execute the agent loop asynchronously, pushing SSE events to the given emitter
     * token-by-token (true streaming). The caller (controller) returns immediately;
     * results arrive via the emitter as {@code token}, {@code tool} and {@code done} events.
     */
    public void executeStream(Long userId, String userPrompt, String sessionId,
                              SseEmitter emitter) {
        TraceContext previous = TraceContextHolder.current().orElse(null);
        TraceContext traceContext = ensureTraceContext(userId, sessionId);
        final long requestStart = System.currentTimeMillis();
        // Enforce per-user cost quota BEFORE dispatching (circuit breaker).
        try {
            costTracker.assertQuota(userId);
        } catch (Exception e) {
            recordRequestComplete(traceContext, userId, userPrompt, userPrompt, AgentScope.MAIN,
                    sessionId, 0, 0, 0, 0, 0.0, "", "error", e.getMessage(), requestStart, null);
            try {
                emitter.send(SseEmitter.event().name("error")
                        .data(java.util.Map.of("message",
                                e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName())));
            } catch (Exception ignored) {
            }
            emitter.completeWithError(e);
            restoreTraceContext(previous);
            return;
        }
        ActiveRun run = new ActiveRun(userId, userPrompt, sessionId, emitter,
                false, AgentScope.MAIN, requestStart, traceContext, null);
        run.bindEmitterCallbacks();
        // Register as early as possible under the provided session id; the worker
        // re-keys to the actual session.id() if it differs.
        registerRun(run, sessionId);
        try {
            streamExecutor.submit(() -> {
                TraceContext prev = TraceContextHolder.current().orElse(null);
                TraceContextHolder.start(run.traceContext);
                try {
                    executeInternalStream(run);
                } catch (RuntimeException e) {
                    if (!run.isCancelled() && !run.isFinalized() && run.claimFinalized()) {
                        failStream(run, e);
                    }
                } finally {
                    if (prev != null) {
                        TraceContextHolder.start(prev);
                    } else {
                        TraceContextHolder.clear();
                    }
                }
            });
        } catch (RejectedExecutionException e) {
            log.error("Stream task rejected: executor queue full", e);
            if (run.claimFinalized()) {
                failStream(run, e);
            }
        }
        restoreTraceContext(previous);
    }

    /**
     * Core agent loop using Spring AI 2.0's official {@link ToolCallingAdvisor}
     * with a custom {@link HarnessToolCallingAdvisor} wrapper to capture turn/tool-call metrics.
     * <p>
     * Tool callbacks are injected via {@link OpenAiChatOptions} on the Prompt, which is the
     * standard Spring AI 2.0 mechanism. The {@link ToolCallingAdvisor} reads them from
     * {@code ToolCallingChatOptions} at runtime.
     */
    @SuppressWarnings("unchecked")
    private AgentLoopResult executeInternal(Long userId, String userPrompt, String sessionId,
                                            String additionalContext, AgentScope scope,
                                            Path workingDirectoryOverride, int agentDepth,
                                            String agentName, BooleanSupplier externalCancel,
                                            AgentRunOptions runOptions) {
        AgentRunOptions effectiveOptions = runOptions == null ? AgentRunOptions.NONE : runOptions;
        TraceContext previous = TraceContextHolder.current().orElse(null);
        TraceContext traceContext = ensureTraceContext(userId, sessionId);
        long requestStart = System.currentTimeMillis();
        String traceResolvedQuery = userPrompt;
        SessionManager.ConversationSession traceSession = null;
        boolean completeRecorded = false;
        AgentLoopStats stats = new AgentLoopStats();
        ActiveRun run = null;
        PreparedHistory preparedHistory = null;
        try {
        // Enforce per-user cost quota BEFORE processing (circuit breaker).
        recordRequestStart(userPrompt, sessionId, scope);
        costTracker.assertQuota(userId);

        // Tools hidden from this run: orchestration primitives, per mode topology.
        Set<String> excludedTools = orchestrationExcludedTools(scope, agentDepth);

        SessionManager.ConversationSession session = (sessionId != null)
                ? sessionManager.getSession(userId, sessionId).orElseGet(() -> sessionManager.createSession(userId))
                : sessionManager.createSession(userId);
        traceSession = session;
        TraceContextHolder.updateSession(session.id());
        traceContext = TraceContextHolder.current().orElse(traceContext);
        final String traceSessionId = session.id();

        run = new ActiveRun(userId, userPrompt, session.id(), null, true, scope,
                requestStart, traceContext, externalCancel);
        // Share the same counters between the sync loop/guard and the ActiveRun so
        // limit/cancel trace records report the true turn/tool-call counts.
        run.stats = stats;
        run.session = session;
        run.workerThread = Thread.currentThread();
        registerRun(run, session.id());
        if (run.isCancelled()) {
            completeRecorded = true;
            return cancelledSyncResult(run);
        }

        // Read the current default permission mode (per-request) instead of mutating
        // a global singleton field, which caused concurrent requests to overwrite
        // each other's mode.
        PermissionMode permissionMode = permissionChecker.getMode();
        Path workingDir = workingDirectoryOverride != null
                ? workingDirectoryOverride
                : Path.of(properties.getWorkingDirectory());
        ToolExecutionContext context = new ToolExecutionContext(
                session.id(), workingDir, permissionMode, userId,
                syncApprovalHandler(userId, session.id()), run.runId, null, run::isCancelled,
                agentDepth, agentName);

        long rewriteStart = System.currentTimeMillis();
        QueryRewriteResult rewriteResult = resolveQuery(userId, session.id(), userPrompt, scope);
        if (run.isCancelled()) {
            completeRecorded = true;
            return cancelledSyncResult(run);
        }
        traceResolvedQuery = rewriteResult.resolvedQuery();
        run.resolvedQuery = traceResolvedQuery;
        recordQueryRewrite(userPrompt, rewriteResult, rewriteStart);
        if (scope == AgentScope.MAIN && rewriteResult.needsClarification()) {
            if (!run.claimFinalized()) {
                completeRecorded = true;
                return cancelledSyncResult(run);
            }
            AgentLoopResult clarify = clarificationResult(userId, session.id(), userPrompt, rewriteResult);
            Map<String, Object> extra = new LinkedHashMap<>();
            extra.put("clarification", true);
            if (rewriteResult.state() != null && rewriteResult.state().pendingClarify() != null) {
                extra.put("clarifyReason", rewriteResult.state().pendingClarify().reason());
            }
            if (run.traceCompleted.compareAndSet(false, true)) {
                recordRequestComplete(traceContext, userId, userPrompt, traceResolvedQuery, scope,
                        traceSessionId, 0, 0, 0, 0, 0.0, "", "ok", null, requestStart, extra);
            }
            completeRecorded = true;
            return clarify;
        }
        final String resolvedQuery = rewriteResult.resolvedQuery();
        final String retrievalQuery = effectiveRetrievalQuery(rewriteResult, resolvedQuery);
        // Build the base system prompt first so token-budget compression can include its
        // estimated token size; the current turn is still NOT persisted yet when history
        // is loaded, so the injected history excludes the current user message.
        // The original (raw) user message is preserved in MySQL history for auditing;
        // downstream model/RAG use the resolved query instead.
        String baseSystemPrompt = buildSystemPrompt(userId, resolvedQuery, retrievalQuery,
                additionalContext, excludedTools);
        if (effectiveOptions.systemPromptSuffix() != null) {
            baseSystemPrompt = appendSystemPromptSuffix(baseSystemPrompt,
                    effectiveOptions.systemPromptSuffix());
        }
        if (run.isCancelled()) {
            completeRecorded = true;
            return cancelledSyncResult(run);
        }
        preparedHistory = prepareHistory(userId, session.id(), resolvedQuery, baseSystemPrompt);
        run.summaryVersion = preparedHistory.summary() == null
                ? null : (long) preparedHistory.summary().version();
        run.usedSummary = preparedHistory.fromSummary();
        run.compressionOutcome = preparedHistory.outcome();
        List<Message> historyMessages = preparedHistory.messages();
        sessionManager.addMessage(userId, session.id(), AgentMessage.user(userPrompt));
        run.userMessageSaved = true;
        if (run.isCancelled()) {
            completeRecorded = true;
            return cancelledSyncResult(run);
        }
        final String promptWithSummary = injectConversationSummary(baseSystemPrompt,
                preparedHistory.summary());
        RagEnrichment ragEnrichment = enrichWithRag(userId, promptWithSummary, retrievalQuery);
        if (run.isCancelled()) {
            completeRecorded = true;
            return cancelledSyncResult(run);
        }
        final String systemPrompt = ragEnrichment.prompt();
        final List<RagCitation> citations = ragEnrichment.citations();
        run.systemPrompt = systemPrompt;
        run.citations = citations;

        AgentLoopGuard guard = AgentLoopGuard.forRequest(properties, stats, run::isCancelled,
                AgentLoopGuard.estimateTokens(systemPrompt)
                        + AgentLoopGuard.estimateTokens(resolvedQuery));
        run.guard = guard;
        ToolCallback[] callbacks = buildToolCallbacks(userId, context, excludedTools, stats, guard);
        if (run.isCancelled()) {
            completeRecorded = true;
            return cancelledSyncResult(run);
        }
        int maxTurns = properties.getMaxTurns();
        log.info("Starting agent loop for session {} (scope={}, depth={}, agent={}, tools: {}, "
                        + "maxTurns: {}{})",
                session.id(), scope, agentDepth, agentName, callbacks.length, maxTurns,
                excludedTools.isEmpty() ? "" : ", excluded=" + excludedTools);

        long startTime = System.currentTimeMillis();
        run.startTime = startTime;

        try {
            // Build the metrics-capturing advisor wrapping the official Spring AI ToolCallingAdvisor
            HarnessToolCallingAdvisor harnessAdvisor = new HarnessToolCallingAdvisor(
                    ToolCallingManager.builder().build(),
                    ToolCallingAdvisor.DEFAULT_ORDER,
                    true,
                    stats,
                    guard,
                    ModelRetryPolicy.from(properties),
                    run::isCancelled,
                    observabilityMetrics);

            // Build default ChatOptions with tool definitions (OpenAiChatOptions extends ToolCallingChatOptions)
            // NOTE: defaultOptions() accepts ChatOptions.Builder (raw type), NOT ChatOptions instance
            OpenAiChatOptions.Builder optionsBuilder = OpenAiChatOptions.builder()
                    .toolCallbacks(List.of(callbacks))
                    .model(effectiveRunModel(effectiveOptions))
                    .temperature(effectiveRunTemperature(effectiveOptions))
                    // Ask the (OpenAI-compatible) provider to include token usage in
                    // the final streaming chunk, so we can track real token counts.
                    .streamOptions(OpenAiChatOptions.StreamOptions.builder()
                            .includeUsage(true)
                            .build());

            ChatClient chatClient = ChatClient.builder(chatModel)
                    .defaultSystem(systemPrompt)
                    .defaultOptions(optionsBuilder)
                    .defaultAdvisors(harnessAdvisor)
                    .build();

            if (run.isCancelled()) {
                completeRecorded = true;
                return cancelledSyncResult(run);
            }
            run.llmStarted = true;
            ChatClientResponse clientResponse = chatClient.prompt()
                    .messages(historyMessages)
                    .user(resolvedQuery)
                    .call()
                    .chatClientResponse();
            if (run.isCancelled()) {
                completeRecorded = true;
                return cancelledSyncResult(run);
            }
            if (!run.claimFinalized()) {
                completeRecorded = true;
                return cancelledSyncResult(run);
            }
            if (guard.isLimitReached()) {
                completeRecorded = true;
                return completeSyncLimit(run, userId, session, guard, traceContext, userPrompt,
                        resolvedQuery, scope, startTime, clientResponse, citations);
            }

            // Extract final response text
            ChatResponse chatResponse = clientResponse.chatResponse();
            String response = extractResponseText(chatResponse);

            TokenUsage usage = guard.totalUsage();
            if (usage.totalTokens() == 0) {
                usage = extractUsage(chatResponse);
            }

            // Extract metrics captured by HarnessToolCallingAdvisor
            List<AgentLoopResult.ToolCallRecord> toolCallRecords = extractToolCallRecords(clientResponse);

            int[] turnCounter = (int[]) clientResponse.context()
                    .get(HarnessToolCallingAdvisor.CONTEXT_TURNS);
            int turns = stats.turns() > 0 ? stats.turns()
                    : (turnCounter != null ? turnCounter[0] : 1);
            int toolCallCount = stats.toolCalls();

            long elapsed = System.currentTimeMillis() - startTime;
            log.info("Agent loop finished (scope={}): {} turns, {} tool calls, {}ms, in={} out={}",
                    scope, turns, toolCallCount, elapsed,
                    usage.inputTokens(), usage.outputTokens());

            sessionManager.addMessage(userId, session.id(), AgentMessage.assistant(response));
            costTracker.record(userId, session.id(), usage);
            chatMetrics.recordSuccess(elapsed, usage.inputTokens(), usage.outputTokens(), turns, toolCallCount);
            if (run.traceCompleted.compareAndSet(false, true)) {
                recordLlmCall(traceContext, "sync", usage, elapsed, "ok", null);
                recordRequestComplete(traceContext, userId, userPrompt, resolvedQuery, scope,
                        traceSessionId, turns, toolCallCount, usage.inputTokens(),
                        usage.outputTokens(), usage.cost(), response, "ok", null, requestStart,
                        contextTraceExtra(preparedHistory));
            }
            completeRecorded = true;
            return AgentLoopResult.success(response, turns, toolCallRecords, usage, citations);

        } catch (Exception e) {
            if (run.isCancelled()) {
                log.info("Agent loop cancelled for session {}", session.id());
                completeRecorded = true;
                return cancelledSyncResult(run);
            }
            if (!run.isFinalized() && !run.claimFinalized()) {
                completeRecorded = true;
                return cancelledSyncResult(run);
            }
            long elapsed = System.currentTimeMillis() - startTime;
            log.error("Agent loop failed for session {}", session.id(), e);
            int failedTurns = stats.turns();
            int failedToolCalls = stats.toolCalls();
            chatMetrics.recordFailure(elapsed);
            if (run.traceCompleted.compareAndSet(false, true)) {
                recordLlmCall(traceContext, "sync", new TokenUsage(), elapsed, "error", e.getMessage());
                recordRequestComplete(traceContext, userId, userPrompt, traceResolvedQuery, scope,
                        traceSessionId, failedTurns, failedToolCalls, 0, 0, 0.0, "", "error",
                        e.getMessage(), requestStart, contextTraceExtra(preparedHistory));
            }
            completeRecorded = true;
            return AgentLoopResult.failure(e.getMessage(), failedTurns, List.of(), new TokenUsage(), citations);
        }
        } catch (RuntimeException e) {
            if (!completeRecorded && (run == null || (!run.isFinalized() && !run.isCancelled()))) {
                String effectiveSession = traceSession != null ? traceSession.id() : sessionId;
                recordRequestComplete(traceContext, userId, userPrompt, traceResolvedQuery, scope,
                        effectiveSession, stats.turns(), stats.toolCalls(), 0, 0, 0.0, "", "error", e.getMessage(),
                        requestStart, contextTraceExtra(preparedHistory));
            }
            throw e;
        } finally {
            if (run != null) {
                removeActiveRun(run);
            }
            restoreTraceContext(previous);
        }
    }

    private AgentLoopResult cancelledSyncResult(ActiveRun run) {
        List<RagCitation> citations = run != null ? run.citations : List.of();
        int turns = run != null ? run.stats.turns() : 0;
        return AgentLoopResult.failure("已停止生成", turns, List.of(), new TokenUsage(), citations);
    }

    /**
     * Finalize a synchronous run that was stopped by a hard limit ({@code max-turns},
     * {@code max-tool-calls}, token or cost budget). Preserves generated partial text,
     * accumulates usage/cost once, records trace/metrics with {@code [AGENT-LIMIT]}, and
     * returns a non-success result carrying the partial response instead of throwing.
     */
    private AgentLoopResult completeSyncLimit(ActiveRun run, Long userId,
                                              SessionManager.ConversationSession session,
                                              AgentLoopGuard guard, TraceContext traceContext,
                                              String userPrompt, String resolvedQuery, AgentScope scope,
                                              long startTime, ChatClientResponse clientResponse,
                                              List<RagCitation> citations) {
        String sid = session != null ? session.id() : run.sessionId;
        int turns = run.stats.turns();
        int toolCalls = run.stats.toolCalls();
        List<AgentLoopResult.ToolCallRecord> records = extractToolCallRecords(clientResponse);
        TokenUsage usage = guard.totalUsage();
        String partial = guard.partialText();
        if (partial.isEmpty() && clientResponse != null) {
            partial = extractResponseText(clientResponse.chatResponse());
        }
        String error = guard.limitMessage();
        long elapsed = startTime > 0 ? Math.max(0, System.currentTimeMillis() - startTime) : 0L;
        log.warn("[AGENT-LIMIT] userId={} sessionId={} limit={} type={} mode=sync",
                userId, sid, guard.limitValue(),
                guard.limit() != null ? guard.limit().name() : null);
        recordAgentLimit(guard);
        try {
            if (!partial.isEmpty()) {
                sessionManager.addMessage(userId, sid, AgentMessage.assistant(partial));
            }
        } catch (Exception e) {
            log.warn("[AGENT-LIMIT] failed to save partial answer session={}: {}", sid, e.getMessage());
        }
        try {
            if (usage.totalTokens() > 0) {
                costTracker.record(userId, sid, usage);
            }
        } catch (Exception e) {
            log.warn("[AGENT-LIMIT] failed to record usage session={}: {}", sid, e.getMessage());
        }
        chatMetrics.recordFailure(elapsed);
        Map<String, Object> extra = limitExtra(guard);
        extra.putAll(contextTraceExtra(run));
        if (run.traceCompleted.compareAndSet(false, true)) {
            recordLlmCall(traceContext, "sync", usage, elapsed, "error", error, extra);
            recordRequestComplete(traceContext, userId, userPrompt, resolvedQuery, scope, sid,
                    turns, toolCalls, usage.inputTokens(), usage.outputTokens(), usage.cost(),
                    partial, "error", error, run.requestStart, extra);
        }
        return AgentLoopResult.limit(partial, error, turns, records, usage, citations);
    }

    private static Map<String, Object> limitExtra(AgentLoopGuard guard) {
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("limitReached", true);
        extra.put("limitType", guard.limit() != null ? guard.limit().name() : null);
        extra.put("limit", guard.limitValue());
        return extra;
    }

    private void recordAgentLimit(AgentLoopGuard guard) {
        if (guard == null || guard.limit() == null) {
            return;
        }
        try {
            if (observabilityMetrics != null) {
                observabilityMetrics.recordAgentLimit(guard.limit().name());
            }
        } catch (Exception ignored) {
            // metrics must never affect the agent loop
        }
    }

    @SuppressWarnings("unchecked")
    private static List<AgentLoopResult.ToolCallRecord> extractToolCallRecords(
            ChatClientResponse clientResponse) {
        if (clientResponse == null || clientResponse.context() == null) {
            return Collections.emptyList();
        }
        return (List<AgentLoopResult.ToolCallRecord>) clientResponse.context()
                .getOrDefault(HarnessToolCallingAdvisor.CONTEXT_TOOL_CALL_RECORDS,
                        Collections.emptyList());
    }

    private static String extractResponseText(ChatResponse chatResponse) {
        if (chatResponse != null && chatResponse.getResult() != null
                && chatResponse.getResult().getOutput() != null
                && chatResponse.getResult().getOutput().getText() != null) {
            return chatResponse.getResult().getOutput().getText();
        }
        return "";
    }

    /**
     * Streaming variant of the agent loop: subscribes to Spring AI's {@code stream()}
     * Flux and pushes each text token (and tool-call events) to the SSE emitter in
     * real time, so the frontend renders text as it is generated (typewriter effect).
     *
     * <p>Every heavy stage checks {@link ActiveRun#isCancelled()} so a cancellation
     * requested while the worker is still preparing the prompt/RAG never reaches the
     * model. Once subscribed, cancellation disposes the Reactor subscription so the
     * upstream LLM stream stops; partial text is persisted exactly once by
     * {@link ActiveRun#finalizeCancelledStream(String)}.
     */
    private void executeInternalStream(ActiveRun run) {
        Long userId = run.userId;
        String userPrompt = run.userPrompt;
        if (run.isCancelled()) {
            return;
        }
        TraceContext traceContext = ensureTraceContext(userId, run.sessionId);
        run.traceContext = traceContext;
        try {
            recordRequestStart(userPrompt, run.sessionId, AgentScope.MAIN);
            SessionManager.ConversationSession session = (run.sessionId != null)
                    ? sessionManager.getSession(userId, run.sessionId)
                            .orElseGet(() -> sessionManager.createSession(userId))
                    : sessionManager.createSession(userId);
            run.session = session;
            TraceContextHolder.updateSession(session.id());
            run.traceContext = TraceContextHolder.current().orElse(traceContext);
            if (run.isCancelled()) {
                return;
            }
            // Re-key to the actual session id as early as possible (no-op when unchanged).
            registerRun(run, session.id());
            if (run.isCancelled()) {
                return;
            }

            PermissionMode permissionMode = permissionChecker.getMode();
            Path workingDir = Path.of(properties.getWorkingDirectory());
            ToolExecutionContext context = new ToolExecutionContext(
                    session.id(), workingDir, permissionMode, userId,
                    streamApprovalHandler(run), run.runId, null, run::isCancelled);

            long rewriteStart = System.currentTimeMillis();
            QueryRewriteResult rewriteResult = resolveQuery(userId, session.id(), userPrompt, AgentScope.MAIN);
            if (run.isCancelled()) {
                return;
            }
            recordQueryRewrite(userPrompt, rewriteResult, rewriteStart);
            if (rewriteResult.needsClarification()) {
                completeClarificationStream(run, rewriteResult);
                return;
            }
            final String resolvedQuery = rewriteResult.resolvedQuery();
            final String retrievalQuery = effectiveRetrievalQuery(rewriteResult, resolvedQuery);
            run.resolvedQuery = resolvedQuery;

            // Push the session id early so the frontend can stop during prompt/RAG/LLM setup.
            if (!run.sendEvent("session", Map.of("sessionId", session.id()))) {
                return;
            }
            if (run.isCancelled()) {
                return;
            }

            // Load prior history BEFORE persisting the current turn (history excludes it).
            String baseSystemPrompt = buildSystemPrompt(userId, resolvedQuery, retrievalQuery,
                    null, orchestrationExcludedTools(AgentScope.MAIN, 0));
            if (run.isCancelled()) {
                return;
            }
            PreparedHistory preparedHistory = prepareHistory(userId, session.id(), resolvedQuery,
                    baseSystemPrompt);
            run.summaryVersion = preparedHistory.summary() == null
                    ? null : (long) preparedHistory.summary().version();
            run.usedSummary = preparedHistory.fromSummary();
            run.compressionOutcome = preparedHistory.outcome();
            List<Message> historyMessages = preparedHistory.messages();
            sessionManager.addMessage(userId, session.id(), AgentMessage.user(userPrompt));
            run.userMessageSaved = true;
            if (run.isCancelled()) {
                return;
            }
            final String promptWithSummary = injectConversationSummary(baseSystemPrompt,
                    preparedHistory.summary());
            RagEnrichment ragEnrichment = enrichWithRag(userId, promptWithSummary, retrievalQuery);
            if (run.isCancelled()) {
                return;
            }
            final String systemPrompt = ragEnrichment.prompt();
            final List<RagCitation> citations = ragEnrichment.citations();
            run.systemPrompt = systemPrompt;
            run.citations = citations;

            AgentLoopGuard guard = AgentLoopGuard.forRequest(properties, run.stats, run::isCancelled,
                    AgentLoopGuard.estimateTokens(systemPrompt)
                            + AgentLoopGuard.estimateTokens(resolvedQuery));
            run.guard = guard;
            ToolCallback[] callbacks = buildToolCallbacks(userId, context,
                    orchestrationExcludedTools(AgentScope.MAIN, 0), run.stats, guard);
            if (run.isCancelled()) {
                return;
            }
            long startTime = System.currentTimeMillis();
            run.startTime = startTime;

            HarnessToolCallingAdvisor harnessAdvisor = new HarnessToolCallingAdvisor(
                    ToolCallingManager.builder().build(),
                    ToolCallingAdvisor.DEFAULT_ORDER,
                    true,
                    run.stats,
                    guard,
                    ModelRetryPolicy.from(properties),
                    run::isCancelled,
                    observabilityMetrics);

            OpenAiChatOptions.Builder optionsBuilder = OpenAiChatOptions.builder()
                    .toolCallbacks(List.of(callbacks))
                    .model(properties.getModel())
                    .temperature(properties.getTemperature())
                    // Ask the (OpenAI-compatible) provider to include token usage in
                    // the final streaming chunk, so we can track real token counts.
                    .streamOptions(OpenAiChatOptions.StreamOptions.builder()
                            .includeUsage(true)
                            .build());

            ChatClient chatClient = ChatClient.builder(chatModel)
                    .defaultSystem(systemPrompt)
                    .defaultOptions(optionsBuilder)
                    .defaultAdvisors(harnessAdvisor)
                    .build();
            if (run.isCancelled()) {
                return;
            }

            Flux<ChatClientResponse> flux = chatClient.prompt()
                    .messages(historyMessages)
                    .user(resolvedQuery)
                    .stream()
                    .chatClientResponse();
            if (run.isCancelled()) {
                return;
            }
            run.llmStarted = true;
            Disposable disposable = flux
                    .doOnNext(clientResponse -> handleStreamNext(run, clientResponse))
                    .doOnComplete(() -> completeStream(run))
                    .doOnError(e -> failStream(run, e))
                    .doOnCancel(() -> {
                        log.warn("Agent stream cancel signal for session {}",
                                run.session != null ? run.session.id() : run.sessionId);
                        run.cancelFromUpstream("upstream_cancelled");
                    })
                    .subscribe();
            run.subscription.set(disposable);
            if (run.isCancelled()) {
                // Cancellation raced with subscribe() before the Disposable was stored.
                try {
                    disposable.dispose();
                } catch (Exception ignored) {
                }
            }
        } catch (RuntimeException e) {
            if (run.isCancelled()) {
                run.ensureCancelledFinalized("stream_setup_error");
            } else if (!run.isFinalized() && run.claimFinalized()) {
                failStream(run, e);
            }
        }
    }

    private void handleStreamNext(ActiveRun run, ChatClientResponse clientResponse) {
        if (run.isCancelled() || run.isFinalized()) {
            return;
        }
        ChatResponse chatResponse = clientResponse.chatResponse();
        if (chatResponse == null) {
            return;
        }
        // Track token usage if metadata is present.
        TokenUsage usage = extractUsage(chatResponse);
        if (usage.inputTokens() > 0) {
            run.inputTokens.set(usage.inputTokens());
        }
        if (usage.outputTokens() > 0) {
            run.outputTokens.set(usage.outputTokens());
        }
        Generation generation = chatResponse.getResult();
        if (generation == null) {
            return;
        }
        AssistantMessage output = generation.getOutput();
        if (output == null || run.isCancelled() || run.isFinalized()) {
            return;
        }
        // Tool call round: signal the frontend and don't append to text.
        if (output.hasToolCalls()) {
            output.getToolCalls().forEach(tc -> {
                if (run.isCancelled() || run.isFinalized()) {
                    return;
                }
                run.sendEvent("tool", Map.of("name", tc.name()));
            });
            return;
        }
        // Text delta: append under lock and push as a token event.
        String delta = output.getText();
        if (delta != null && !delta.isEmpty()) {
            synchronized (run.textLock) {
                if (run.isCancelled() || run.isFinalized()) {
                    return;
                }
                run.partialText.append(delta);
            }
            if (run.isCancelled() || run.isFinalized()) {
                return;
            }
            run.sendEvent("token", Map.of("text", delta));
        }
    }

    private void completeStream(ActiveRun run) {
        if (run.isCancelled()) {
            run.ensureCancelledFinalized("complete_after_cancel");
            return;
        }
        if (!run.claimFinalized()) {
            return;
        }
        TraceContext prevCtx = TraceContextHolder.get();
        TraceContextHolder.start(run.traceContext);
        try {
            if (run.guard != null && run.guard.isLimitReached()) {
                finishStreamLimit(run, run.guard);
                return;
            }
            String response;
            synchronized (run.textLock) {
                response = run.partialText.toString();
            }
            SessionManager.ConversationSession session = run.session;
            String sid = session != null ? session.id() : run.sessionId;
            // Fallback: if the streaming provider did not return usage metadata
            // (DeepSeek streaming omits usage without stream_options.include_usage),
            // estimate tokens so cost tracking still works.
            TokenUsage usage;
            if (run.guard != null && run.guard.hasModelCalls()) {
                // Accumulated across every model-call round of this request, counted once.
                usage = run.guard.totalUsage();
            } else {
                long fallbackIn = run.inputTokens.get() > 0 ? run.inputTokens.get()
                        : estimateTokens(run.systemPrompt) + estimateTokens(run.resolvedQuery);
                long fallbackOut = run.outputTokens.get() > 0 ? run.outputTokens.get()
                        : estimateTokens(response);
                usage = TokenUsage.of(fallbackIn, fallbackOut);
            }
            long in = usage.inputTokens();
            long out = usage.outputTokens();
            long streamElapsed = run.elapsed();
            int turns = run.stats.turns() > 0 ? run.stats.turns() : 1;
            int toolCallCount = run.stats.toolCalls();
            sessionManager.addMessage(run.userId, sid, AgentMessage.assistant(response));
            costTracker.record(run.userId, sid, usage);
            chatMetrics.recordSuccess(streamElapsed, in, out, turns, toolCallCount);
            if (run.traceCompleted.compareAndSet(false, true)) {
                recordLlmCall(run.traceContext, "stream", usage, streamElapsed, "ok", null);
                recordRequestComplete(run.traceContext, run.userId, run.userPrompt, run.resolvedQuery,
                        AgentScope.MAIN, sid, turns, toolCallCount,
                        in, out, usage.cost(), response, "ok", null, run.requestStart,
                        contextTraceExtra(run));
            }
            Map<String, Object> donePayload = new LinkedHashMap<>();
            donePayload.put("sessionId", sid);
            donePayload.put("inputTokens", in);
            donePayload.put("outputTokens", out);
            donePayload.put("totalTokens", usage.totalTokens());
            donePayload.put("cost", usage.cost());
            donePayload.put("citations", run.citations == null ? List.of() : run.citations);
            run.emitter.send(SseEmitter.event().name("done").data(donePayload));
            run.completeEmitterQuietly();
        } catch (IllegalStateException alreadyCompleted) {
            // Emitter may have been completed by the error path racing onComplete.
            log.warn("Stream emitter already completed when sending 'done' for session {}",
                    run.session != null ? run.session.id() : run.sessionId);
        } catch (Exception e) {
            log.error("Stream completion failed", e);
            if (run.traceCompleted.compareAndSet(false, true)) {
                recordLlmCall(run.traceContext, "stream", new TokenUsage(),
                        run.elapsed(), "error", e.getMessage());
                recordRequestComplete(run.traceContext, run.userId, run.userPrompt, run.resolvedQuery,
                        AgentScope.MAIN, run.session != null ? run.session.id() : run.sessionId,
                        run.stats.turns() > 0 ? run.stats.turns() : 1, run.stats.toolCalls(),
                        0, 0, 0.0, "", "error", e.getMessage(), run.requestStart,
                        contextTraceExtra(run));
            }
            run.completeWithErrorQuietly(e);
        } finally {
            removeActiveRun(run);
            restoreTraceContext(prevCtx);
        }
    }

    /**
     * Streaming counterpart of {@link #completeSyncLimit}: emits an explicit
     * {@code limit} event followed by a normal {@code done} event (carrying the partial
     * answer, usage/cost and limit metadata), persists partial text and records usage
     * exactly once. The emitter completes normally (never a 500/hang).
     */
    private void finishStreamLimit(ActiveRun run, AgentLoopGuard guard) {
        String sid = run.session != null ? run.session.id() : run.sessionId;
        String partial;
        synchronized (run.textLock) {
            partial = run.partialText.toString();
        }
        TokenUsage usage = guard.totalUsage();
        long elapsed = run.elapsed();
        int turns = run.stats.turns();
        int toolCalls = run.stats.toolCalls();
        String error = guard.limitMessage();
        log.warn("[AGENT-LIMIT] userId={} sessionId={} limit={} type={} mode=stream",
                run.userId, sid, guard.limitValue(),
                guard.limit() != null ? guard.limit().name() : null);
        recordAgentLimit(guard);
        try {
            if (!partial.isEmpty()) {
                sessionManager.addMessage(run.userId, sid, AgentMessage.assistant(partial));
            }
        } catch (Exception e) {
            log.warn("[AGENT-LIMIT] failed to save partial answer session={}: {}", sid, e.getMessage());
        }
        try {
            if (usage.totalTokens() > 0) {
                costTracker.record(run.userId, sid, usage);
            }
        } catch (Exception e) {
            log.warn("[AGENT-LIMIT] failed to record usage session={}: {}", sid, e.getMessage());
        }
        chatMetrics.recordFailure(elapsed);
        Map<String, Object> extra = limitExtra(guard);
        extra.putAll(contextTraceExtra(run));
        if (run.traceCompleted.compareAndSet(false, true)) {
            recordLlmCall(run.traceContext, "stream", usage, elapsed, "error", error, extra);
            recordRequestComplete(run.traceContext, run.userId, run.userPrompt, run.resolvedQuery,
                    AgentScope.MAIN, sid, turns, toolCalls, usage.inputTokens(),
                    usage.outputTokens(), usage.cost(), partial, "error", error,
                    run.requestStart, extra);
        }
        Map<String, Object> limitPayload = new LinkedHashMap<>();
        limitPayload.put("sessionId", sid);
        limitPayload.put("type", guard.limit() != null ? guard.limit().name() : null);
        limitPayload.put("limit", guard.limitValue());
        limitPayload.put("message", error);
        Map<String, Object> donePayload = new LinkedHashMap<>();
        donePayload.put("sessionId", sid);
        donePayload.put("inputTokens", usage.inputTokens());
        donePayload.put("outputTokens", usage.outputTokens());
        donePayload.put("totalTokens", usage.totalTokens());
        donePayload.put("cost", usage.cost());
        donePayload.put("citations", run.citations == null ? List.of() : run.citations);
        donePayload.put("limitReached", true);
        donePayload.put("limitType", guard.limit() != null ? guard.limit().name() : null);
        donePayload.put("limit", guard.limitValue());
        donePayload.put("error", error);
        try {
            if (run.emitter != null) {
                run.emitter.send(SseEmitter.event().name("limit").data(limitPayload));
                run.emitter.send(SseEmitter.event().name("done").data(donePayload));
                run.completeEmitterQuietly();
            }
        } catch (Exception e) {
            log.error("Stream limit completion failed", e);
            run.completeWithErrorQuietly(e);
        }
    }

    private void failStream(ActiveRun run, Throwable e) {
        if (run.isCancelled()) {
            run.ensureCancelledFinalized("error_after_cancel");
            return;
        }
        if (!run.claimFinalized()) {
            return;
        }
        TraceContext prevCtx = TraceContextHolder.get();
        TraceContextHolder.start(run.traceContext);
        try {
            String sid = run.session != null ? run.session.id() : run.sessionId;
            log.error("Agent stream failed for session {}", sid, e);
            chatMetrics.recordFailure(run.elapsed());
            if (run.traceCompleted.compareAndSet(false, true)) {
                recordLlmCall(run.traceContext, "stream", new TokenUsage(),
                        run.elapsed(), "error", e.getMessage());
                recordRequestComplete(run.traceContext, run.userId, run.userPrompt, run.resolvedQuery,
                        AgentScope.MAIN, sid, run.stats.turns(), run.stats.toolCalls(),
                        0, 0, 0.0, "", "error", e.getMessage(), run.requestStart,
                        contextTraceExtra(run));
            }
            if (run.emitter != null) {
                try {
                    run.emitter.send(SseEmitter.event().name("error")
                            .data(Map.of("message",
                                    e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName())));
                    run.completeEmitterQuietly();
                } catch (IllegalStateException | java.io.IOException ignored) {
                    // Already completed or connection closed; nothing left to do.
                } catch (Exception sendError) {
                    log.debug("Failed to send error event session {}: {}", sid, sendError.getMessage());
                }
            }
        } finally {
            removeActiveRun(run);
            restoreTraceContext(prevCtx);
        }
    }

    /** Backward-compatible overload (fresh stats when callers do not track them). */
    private ToolCallback[] buildToolCallbacks(Long userId, ToolExecutionContext context,
                                              Set<String> excludedTools) {
        return buildToolCallbacks(userId, context, excludedTools, new AgentLoopStats(), null);
    }

    private ToolCallback[] buildToolCallbacks(Long userId, ToolExecutionContext context,
                                              Set<String> excludedTools, AgentLoopStats stats) {
        return buildToolCallbacks(userId, context, excludedTools, stats, null);
    }

    private ToolCallback[] buildToolCallbacks(Long userId, ToolExecutionContext context,
                                              Set<String> excludedTools, AgentLoopStats stats,
                                              AgentLoopGuard guard) {
        List<ToolCallback> callbacks = new ArrayList<>();
        // Capture the request trace context (traceId/userId/sessionId) on the agent
        // thread so it can be re-bound inside tool callbacks executed on Spring AI's
        // async/boundedElastic threads.
        TraceContext requestTrace = TraceContextHolder.current().orElse(null);

        // 1. Custom HarnessTools (via ToolRegistry), minus the ones excluded for
        //    this run (orchestration primitives, per the configured mode)
        toolRegistry.getAll().stream()
                .filter(tool -> !excludedTools.contains(tool.getName()))
                .map(tool -> (ToolCallback) new TraceContextToolCallback(
                        new HarnessToolCallbackAdapter(tool, toolExecutionService, context),
                        requestTrace, stats, guard))
                .forEach(callbacks::add);

        // 2. MCP tools — dynamically connected from the user's own MCP servers
        List<ToolCallback> mcpCallbacks = mcpConnectionManager.getToolCallbacks(userId);
        log.info("Agent tools: {} custom + {} MCP", callbacks.size(), mcpCallbacks.size());
        for (ToolCallback mcpCallback : mcpCallbacks) {
            // MCP/foreign callbacks cannot prove read-only side effects, so permission is
            // enforced conservatively (readOnly=false) before the callback runs.
            ToolCallback permissionChecked = new PermissionAwareToolCallback(
                    mcpCallback, permissionChecker, context,
                    toolInvocationJournalService, properties);
            callbacks.add(new TraceContextToolCallback(permissionChecked, requestTrace, stats, guard));
        }

        return callbacks.toArray(ToolCallback[]::new);
    }

    /** Extract {@link TokenUsage} from Spring AI's {@link ChatResponse} metadata. */
    private static TokenUsage extractUsage(ChatResponse resp) {
        if (resp == null || resp.getMetadata() == null) return new TokenUsage();
        var usage = resp.getMetadata().getUsage();
        if (usage == null) return new TokenUsage();
        return TokenUsage.of(
                usage.getPromptTokens(),
                usage.getCompletionTokens() != null ? usage.getCompletionTokens() : 0L);
    }

    /**
     * Rough token estimate for a string, used as a fallback when the streaming
     * provider does not return usage metadata (DeepSeek streaming returns usage only
     * in the final chunk, and only when {@code stream_options.include_usage} is set —
     * which Spring AI does not pass by default).
     *
     * <p>Heuristic: mixed CJK/Latin text averages ~2 chars per token, so divide by 2.
     * This is intentionally approximate; cost accounting remains approximately correct.
     */
    private static long estimateTokens(String text) {
        return AgentLoopGuard.estimateTokens(text);
    }
}
