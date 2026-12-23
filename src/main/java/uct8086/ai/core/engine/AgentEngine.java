package uct8086.ai.core.engine;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import java.util.stream.Collectors;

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
import reactor.core.publisher.Flux;
import org.springframework.ai.document.Document;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.ApplicationContext;
import org.springframework.stereotype.Component;

import uct8086.ai.common.enums.PermissionMode;
import uct8086.ai.common.model.AgentMessage;
import uct8086.ai.common.model.ConversationState.PendingClarify;
import uct8086.ai.common.model.TokenUsage;
import uct8086.ai.common.model.ToolExecutionContext;
import uct8086.ai.coordinator.AgentScope;
import uct8086.ai.coordinator.OrchestrationMode;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.core.conversation.QueryRewriteResult;
import uct8086.ai.core.conversation.QueryRewriteService;
import uct8086.ai.core.cost.CostTracker;
import uct8086.ai.core.permission.PermissionChecker;
import uct8086.ai.core.prompt.PromptAssembler;
import uct8086.ai.core.session.SessionManager;
import uct8086.ai.core.tool.ToolExecutionService;
import uct8086.ai.core.tool.ToolRegistry;
import uct8086.ai.mcp.McpConnectionManager;
import uct8086.ai.metrics.ChatMetrics;
import uct8086.ai.skills.Skill;
import uct8086.ai.skills.SkillPromptBuilder;
import uct8086.ai.skills.SkillRegistry;
import uct8086.ai.skills.SkillRoutingResult;
import uct8086.ai.skills.SkillRouter;
import uct8086.ai.memory.MemoryContext;
import uct8086.ai.memory.MemoryContextBuilder;
import uct8086.ai.memory.MemoryEntry;
import uct8086.ai.memory.MemoryVectorService;

@Component
public class AgentEngine {

    private static final Logger log = LoggerFactory.getLogger(AgentEngine.class);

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
    @Qualifier("pgVectorStore")
    private VectorStore vectorStore;

    @Autowired(required = false)
    private MemoryContextBuilder memoryContextBuilder;

    @Autowired(required = false)
    private SkillRouter skillRouter;

    @Autowired(required = false)
    private SkillPromptBuilder skillPromptBuilder;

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
    private void emitClarificationStream(Long userId, String sessionId, String userPrompt,
                                         QueryRewriteResult rewriteResult, SseEmitter emitter) {
        PendingClarify pending = rewriteResult.state().pendingClarify();
        String question = pending.question();
        String reason = pending.reason();
        sessionManager.addMessage(userId, sessionId, AgentMessage.user(userPrompt));
        sessionManager.addMessage(userId, sessionId, AgentMessage.assistant(question));
        log.info("[CLARIFY-SHORT-CIRCUIT] session={} reason={} question='{}' (stream)",
                sessionId, reason, question);
        try {
            emitter.send(SseEmitter.event().name("session")
                    .data(Map.of("sessionId", sessionId)));
            Map<String, Object> clarification = new LinkedHashMap<>();
            clarification.put("question", question);
            clarification.put("reason", reason);
            clarification.put("options", List.of());
            emitter.send(SseEmitter.event().name("clarification").data(clarification));
            Map<String, Object> done = new LinkedHashMap<>();
            done.put("sessionId", sessionId);
            done.put("inputTokens", 0L);
            done.put("outputTokens", 0L);
            done.put("totalTokens", 0L);
            done.put("cost", 0.0);
            emitter.send(SseEmitter.event().name("done").data(done));
            emitter.complete();
        } catch (IllegalStateException alreadyCompleted) {
            log.warn("Stream emitter already completed when sending clarification for session {}", sessionId);
        } catch (Exception e) {
            log.error("Stream clarification delivery failed for session {}", sessionId, e);
            emitter.completeWithError(e);
        }
    }

    /**
     * Build the base system prompt, then inject a budget-bounded skill directory
     * (progressive disclosure: names/triggers/exclusions/tree only, never full
     * contents) via {@link SkillRouter}, plus relevant memories.
     */
    private String buildSystemPrompt(Long userId, String userPrompt, String additionalContext, Set<String> excludedTools) {
        String base = (additionalContext != null)
                ? promptAssembler.buildSystemPrompt(additionalContext, excludedTools)
                : (properties.getSystemPrompt() != null
                        ? properties.getSystemPrompt()
                        : promptAssembler.buildSystemPrompt(null, excludedTools));

        StringBuilder sb = new StringBuilder(base);
        appendSkills(sb, userId, userPrompt);
        appendMemories(sb, userId, userPrompt);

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
        if (!properties.getSkills().isEnabled()) {
            log.info("[SKILL-INJECT] userId={} skills disabled, skipped", userId);
            return;
        }
        SkillRoutingResult routing = null;
        if (skillRouter != null) {
            try {
                routing = skillRouter.route(userId, userPrompt);
            } catch (Exception e) {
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
            } catch (Exception e) {
                log.warn("[SKILL-INJECT] userId={} fallback skill directory failed, skipped: {}",
                        userId, e.getMessage());
            }
        }
        if (promptText == null || promptText.isBlank()) {
            log.info("[SKILL-INJECT] userId={} 无技能目录注入 (mode={})",
                    userId, routing == null ? "none" : routing.mode());
            return;
        }
        sb.append("\n\n").append(promptText);
        log.info("[SKILL-INJECT] userId={} mode={} total={} selected={} chars={}",
                userId,
                routing == null ? "fallback" : routing.mode(),
                routing == null ? "?" : routing.totalSkills(),
                routing == null ? "?" : routing.selectedSkills().size(),
                promptText.length());
    }

    /**
     * Inject only the memories relevant to the current prompt (relevance search over
     * the vector index) rather than all of the user's memories, keeping the prompt small.
     */
    private void appendMemories(StringBuilder sb, Long userId, String userPrompt) {
        if (userPrompt == null || userPrompt.isBlank()) {
            log.info("[MEMORY-INJECT] userPrompt 为空，跳过记忆检索");
            return;
        }
        if (memoryContextBuilder == null) {
            log.info("[MEMORY-INJECT] MemoryContextBuilder 不可用，跳过记忆注入 (userId={})", userId);
            return;
        }
        try {
            MemoryContext context = memoryContextBuilder.build(userId, userPrompt);
            if (context == null || context.text() == null || context.text().isBlank()) {
                log.info("[MEMORY-INJECT] userId={} 无相关记忆命中，未注入", userId);
                return;
            }
            sb.append("\n\n").append(context.text());
            log.info("[MEMORY-INJECT] userId={} 注入 {} 条相关记忆 (候选 {} 条, {} chars, 估算 {} tokens): {}",
                    userId, context.injectedIds().size(), context.totalCandidates(),
                    context.text().length(), context.estimatedTokens(), context.injectedIds());
        } catch (Exception e) {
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

    private Message toSpringMessage(AgentMessage m) {
        return switch (m.role()) {
            case ASSISTANT -> new AssistantMessage(m.content());
            case SYSTEM -> new org.springframework.ai.chat.messages.SystemMessage(m.content());
            default -> new UserMessage(m.content());
        };
    }

    private String enrichWithRag(String systemPrompt, String userPrompt) {
        if (vectorStore == null) {
            log.info("[RAG-SEARCH] pgvector 不可用，跳过 RAG");
            return systemPrompt;
        }
        try {
            // Fetch a bit more, then exclude memory documents so RAG (knowledge base)
            // and memory retrieval stay isolated.
            List<Document> docs = vectorStore.similaritySearch(
                    SearchRequest.builder().query(userPrompt).topK(10).build());
            long total = docs.size();
            List<Document> kbDocs = docs.stream()
                    .filter(d -> !MemoryVectorService.METADATA_TYPE_MEMORY.equals(
                            d.getMetadata().get(MemoryVectorService.METADATA_TYPE)))
                    .limit(3)
                    .toList();
            log.info("[RAG-SEARCH] query='{}' pgvector 返回 {} 条(排除 memory 后知识库 {} 条), 最终注入 {} 条",
                    truncate(userPrompt, 50), total, kbDocs.size(), kbDocs.size());
            if (kbDocs.isEmpty()) return systemPrompt;
            String context = kbDocs.stream()
                    .map(Document::getText)
                    .collect(Collectors.joining("\n---\n"));
            return systemPrompt + "\n\n## Relevant Documents (from vector store)\n" + context;
        } catch (Exception e) {
            log.warn("RAG enrichment failed, continuing without vector context", e);
            return systemPrompt;
        }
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
        return executeInternal(userId, userPrompt, sessionId, additionalContext, scope);
    }

    /**
     * Orchestration primitives hidden from a run, per the configured mode:
     * LOCAL hides them from everyone; COORDINATOR hides them from sub-agents
     * (star topology — only the main agent orchestrates); SWARM hides nothing.
     */
    private Set<String> orchestrationExcludedTools(AgentScope scope) {
        OrchestrationMode mode = properties.getOrchestration().getMode();
        return mode.excludesOrchestrationTools(scope == AgentScope.SUBAGENT)
                ? OrchestrationMode.ORCHESTRATION_TOOLS
                : Set.of();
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
            (r, executor) -> log.error("Stream task rejected: executor queue full"));

    /**
     * Execute the agent loop asynchronously, pushing SSE events to the given emitter
     * token-by-token (true streaming). The caller (controller) returns immediately;
     * results arrive via the emitter as {@code token}, {@code tool} and {@code done} events.
     */
    public void executeStream(Long userId, String userPrompt, String sessionId,
                              SseEmitter emitter) {
        // Enforce per-user cost quota BEFORE dispatching (circuit breaker).
        try {
            costTracker.assertQuota(userId);
        } catch (Exception e) {
            try {
                emitter.send(SseEmitter.event().name("error")
                        .data(java.util.Map.of("message",
                                e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName())));
            } catch (Exception ignored) {
            }
            emitter.completeWithError(e);
            return;
        }
        streamExecutor.submit(() -> executeInternalStream(userId, userPrompt, sessionId, emitter));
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
    private AgentLoopResult executeInternal(Long userId, String userPrompt, String sessionId, String additionalContext, AgentScope scope) {
        // Enforce per-user cost quota BEFORE processing (circuit breaker).
        costTracker.assertQuota(userId);

        // Tools hidden from this run: orchestration primitives, per mode topology.
        Set<String> excludedTools = orchestrationExcludedTools(scope);

        SessionManager.ConversationSession session = (sessionId != null)
                ? sessionManager.getSession(userId, sessionId).orElseGet(() -> sessionManager.createSession(userId))
                : sessionManager.createSession(userId);

        // Read the current default permission mode (per-request) instead of mutating
        // a global singleton field, which caused concurrent requests to overwrite
        // each other's mode.
        PermissionMode permissionMode = permissionChecker.getMode();
        Path workingDir = Path.of(properties.getWorkingDirectory());
        ToolExecutionContext context = new ToolExecutionContext(
                session.id(), workingDir, permissionMode);

        QueryRewriteResult rewriteResult = resolveQuery(userId, session.id(), userPrompt, scope);
        if (scope == AgentScope.MAIN && rewriteResult.needsClarification()) {
            return clarificationResult(userId, session.id(), userPrompt, rewriteResult);
        }
        final String resolvedQuery = rewriteResult.resolvedQuery();
        String baseSystemPrompt = buildSystemPrompt(userId, resolvedQuery, additionalContext, excludedTools);
        final String systemPrompt = enrichWithRag(baseSystemPrompt, resolvedQuery);
        // Load prior conversation history BEFORE persisting the current turn, so the
        // history injected into the prompt excludes the current user message (which is
        // appended separately via .user(...)).
        // The original (raw) user message is preserved in MySQL history for auditing;
        // downstream model/RAG use the resolved query instead.
        List<Message> historyMessages = buildHistoryMessages(userId, session.id());
        sessionManager.addMessage(userId, session.id(), AgentMessage.user(userPrompt));

        ToolCallback[] callbacks = buildToolCallbacks(userId, context, excludedTools);
        int maxTurns = properties.getMaxTurns();
        log.info("Starting agent loop for session {} (scope={}, tools: {}, maxTurns: {}{})",
                session.id(), scope, callbacks.length, maxTurns,
                excludedTools.isEmpty() ? "" : ", excluded=" + excludedTools);

        long startTime = System.currentTimeMillis();

        try {
            // Build the metrics-capturing advisor wrapping the official Spring AI ToolCallingAdvisor
            HarnessToolCallingAdvisor harnessAdvisor = new HarnessToolCallingAdvisor(
                    ToolCallingManager.builder().build(),
                    ToolCallingAdvisor.DEFAULT_ORDER,
                    true);

            // Build default ChatOptions with tool definitions (OpenAiChatOptions extends ToolCallingChatOptions)
            // NOTE: defaultOptions() accepts ChatOptions.Builder (raw type), NOT ChatOptions instance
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

            ChatClientResponse clientResponse = chatClient.prompt()
                    .messages(historyMessages)
                    .user(resolvedQuery)
                    .call()
                    .chatClientResponse();

            // Extract final response text
            ChatResponse chatResponse = clientResponse.chatResponse();
            String response = chatResponse != null && chatResponse.getResult() != null
                    && chatResponse.getResult().getOutput() != null
                    && chatResponse.getResult().getOutput().getText() != null
                    ? chatResponse.getResult().getOutput().getText()
                    : "";

            TokenUsage usage = extractUsage(chatResponse);

            // Extract metrics captured by HarnessToolCallingAdvisor
            List<AgentLoopResult.ToolCallRecord> toolCallRecords =
                    (List<AgentLoopResult.ToolCallRecord>) clientResponse.context()
                            .getOrDefault(HarnessToolCallingAdvisor.CONTEXT_TOOL_CALL_RECORDS,
                                    Collections.emptyList());

            int[] turnCounter = (int[]) clientResponse.context()
                    .get(HarnessToolCallingAdvisor.CONTEXT_TURNS);
            int turns = (turnCounter != null) ? turnCounter[0] : 1;

            long elapsed = System.currentTimeMillis() - startTime;
            log.info("Agent loop finished (scope={}): {} turns, {} tool calls, {}ms, in={} out={}",
                    scope, turns, toolCallRecords.size(), elapsed,
                    usage.inputTokens(), usage.outputTokens());

            sessionManager.addMessage(userId, session.id(), AgentMessage.assistant(response));
            costTracker.record(userId, session.id(), usage);
            chatMetrics.recordSuccess(elapsed, usage.inputTokens(), usage.outputTokens(), turns, toolCallRecords.size());
            return AgentLoopResult.success(response, turns, toolCallRecords, usage);

        } catch (Exception e) {
            long elapsed = System.currentTimeMillis() - startTime;
            log.error("Agent loop failed for session {}", session.id(), e);
            chatMetrics.recordFailure(elapsed);
            return AgentLoopResult.failure(e.getMessage(), 0, List.of(), new TokenUsage());
        }
    }

    /**
     * Streaming variant of the agent loop: subscribes to Spring AI's {@code stream()}
     * Flux and pushes each text token (and tool-call events) to the SSE emitter in
     * real time, so the frontend renders text as it is generated (typewriter effect).
     */
    private void executeInternalStream(Long userId, String userPrompt, String sessionId,
                                       SseEmitter emitter) {
        SessionManager.ConversationSession session = (sessionId != null)
                ? sessionManager.getSession(userId, sessionId).orElseGet(() -> sessionManager.createSession(userId))
                : sessionManager.createSession(userId);

        PermissionMode permissionMode = permissionChecker.getMode();
        Path workingDir = Path.of(properties.getWorkingDirectory());
        ToolExecutionContext context = new ToolExecutionContext(session.id(), workingDir, permissionMode);

        QueryRewriteResult rewriteResult = resolveQuery(userId, session.id(), userPrompt, AgentScope.MAIN);
        if (rewriteResult.needsClarification()) {
            emitClarificationStream(userId, session.id(), userPrompt, rewriteResult, emitter);
            return;
        }
        final String resolvedQuery = rewriteResult.resolvedQuery();
        String baseSystemPrompt = buildSystemPrompt(userId, resolvedQuery, null, orchestrationExcludedTools(AgentScope.MAIN));
        final String systemPrompt = enrichWithRag(baseSystemPrompt, resolvedQuery);
        // Load prior history before persisting the current turn (see executeInternal).
        // The original (raw) user message is preserved in MySQL history for auditing.
        List<Message> historyMessages = buildHistoryMessages(userId, session.id());
        sessionManager.addMessage(userId, session.id(), AgentMessage.user(userPrompt));

        ToolCallback[] callbacks = buildToolCallbacks(userId, context, orchestrationExcludedTools(AgentScope.MAIN));
        long startTime = System.currentTimeMillis();

        // Accumulators for the full response (tokens arrive as deltas).
        StringBuilder fullText = new StringBuilder();
        final long[] inputTokens = {0};
        final long[] outputTokens = {0};
        final int[] toolCallCount = {0};

        try {
            HarnessToolCallingAdvisor harnessAdvisor = new HarnessToolCallingAdvisor(
                    ToolCallingManager.builder().build(),
                    ToolCallingAdvisor.DEFAULT_ORDER,
                    true);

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

            // Push the session id first so the frontend can track the conversation.
            emitter.send(SseEmitter.event().name("session")
                    .data(java.util.Map.of("sessionId", session.id())));

            Flux<ChatClientResponse> flux = chatClient.prompt()
                    .messages(historyMessages)
                    .user(resolvedQuery)
                    .stream()
                    .chatClientResponse();

            flux.doOnNext(clientResponse -> {
                ChatResponse chatResponse = clientResponse.chatResponse();
                if (chatResponse == null) return;

                // Track token usage if metadata is present.
                TokenUsage usage = extractUsage(chatResponse);
                if (usage.inputTokens() > 0) inputTokens[0] = usage.inputTokens();
                if (usage.outputTokens() > 0) outputTokens[0] = usage.outputTokens();

                Generation generation = chatResponse.getResult();
                if (generation == null) return;
                AssistantMessage output = generation.getOutput();

                // Tool call round: signal the frontend and don't append to text.
                if (output.hasToolCalls()) {
                    output.getToolCalls().forEach(tc -> {
                        toolCallCount[0]++;
                        try {
                            emitter.send(SseEmitter.event().name("tool")
                                    .data(java.util.Map.of("name", tc.name())));
                        } catch (Exception ignored) {
                        }
                    });
                    return;
                }

                // Text delta: append and push as a token event.
                String delta = output.getText();
                if (delta != null && !delta.isEmpty()) {
                    fullText.append(delta);
                    try {
                        emitter.send(SseEmitter.event().name("token")
                                .data(java.util.Map.of("text", delta)));
                    } catch (Exception ignored) {
                    }
                }
            }).doOnComplete(() -> {
                try {
                    String response = fullText.toString();

                    // Fallback: if the streaming provider did not return usage metadata
                    // (DeepSeek streaming omits usage without stream_options.include_usage),
                    // estimate tokens so cost tracking still works.
                    long in = inputTokens[0] > 0 ? inputTokens[0]
                            : estimateTokens(systemPrompt) + estimateTokens(resolvedQuery);
                    long out = outputTokens[0] > 0 ? outputTokens[0]
                            : estimateTokens(response);

                    TokenUsage usage = TokenUsage.of(in, out);
                    sessionManager.addMessage(userId, session.id(), AgentMessage.assistant(response));
                    costTracker.record(userId, session.id(), usage);
                    chatMetrics.recordSuccess(System.currentTimeMillis() - startTime,
                            in, out, 1, toolCallCount[0]);

                    final long finalIn = in;
                    final long finalOut = out;
                    final long finalTotal = usage.totalTokens();
                    final double finalCost = usage.cost();
                    emitter.send(SseEmitter.event().name("done")
                            .data(java.util.Map.of(
                                    "sessionId", session.id(),
                                    "inputTokens", finalIn,
                                    "outputTokens", finalOut,
                                    "totalTokens", finalTotal,
                                    "cost", finalCost)));
                    emitter.complete();
                } catch (IllegalStateException alreadyCompleted) {
                    // Emitter may have been completed by the error path racing onComplete.
                    log.warn("Stream emitter already completed when sending 'done' for session {}", session.id());
                } catch (Exception e) {
                    log.error("Stream completion failed", e);
                    emitter.completeWithError(e);
                }
            }).doOnError(e -> {
                log.error("Agent stream failed for session {}", session.id(), e);
                chatMetrics.recordFailure(System.currentTimeMillis() - startTime);
                try {
                    emitter.send(SseEmitter.event().name("error")
                            .data(java.util.Map.of("message",
                                    e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName())));
                    emitter.complete();
                } catch (IllegalStateException | java.io.IOException ignored) {
                    // Already completed or connection closed; nothing left to do.
                }
            }).subscribe();

        } catch (Exception e) {
            log.error("Failed to start agent stream for session {}", session.id(), e);
            chatMetrics.recordFailure(System.currentTimeMillis() - startTime);
            try {
                emitter.send(SseEmitter.event().name("error")
                        .data(java.util.Map.of("message",
                                e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName())));
            } catch (Exception ignored) {
            }
            emitter.completeWithError(e);
        }
    }

    private ToolCallback[] buildToolCallbacks(Long userId, ToolExecutionContext context, Set<String> excludedTools) {
        List<ToolCallback> callbacks = new ArrayList<>();

        // 1. Custom HarnessTools (via ToolRegistry), minus the ones excluded for
        //    this run (orchestration primitives, per the configured mode)
        toolRegistry.getAll().stream()
                .filter(tool -> !excludedTools.contains(tool.getName()))
                .map(tool -> (ToolCallback) new HarnessToolCallbackAdapter(tool, toolExecutionService, context))
                .forEach(callbacks::add);

        // 2. MCP tools — dynamically connected from the user's own MCP servers
        List<ToolCallback> mcpCallbacks = mcpConnectionManager.getToolCallbacks(userId);
        log.info("Agent tools: {} custom + {} MCP", callbacks.size(), mcpCallbacks.size());
        callbacks.addAll(mcpCallbacks);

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
        if (text == null || text.isEmpty()) return 0L;
        return Math.max(1L, text.length() / 2L);
    }
}
