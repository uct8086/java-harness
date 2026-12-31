package uct8086.ai.core.tool;

import jakarta.annotation.PreDestroy;
import uct8086.ai.common.enums.ToolCategory;
import uct8086.ai.common.model.ToolExecutionContext;
import uct8086.ai.common.model.ToolResult;
import uct8086.ai.coordinator.model.AgentScope;
import uct8086.ai.coordinator.registry.SubagentRegistry;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.core.engine.AgentEngine;
import uct8086.ai.core.engine.AgentLoopResult;
import uct8086.ai.core.session.SessionManager;
import uct8086.ai.metrics.HarnessObservabilityMetrics;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * Sub-agent delegation tool. This is the primitive that turns the main agent into an
 * orchestrator: the main agent calls {@code agent} to delegate a subtask to a sub-agent,
 * which runs in its own isolated session with its own role system prompt. The sub-agent's
 * result is returned to the main agent so it can decide the next step.
 *
 * <p>Distributed registry (P1 phase A):
 * <ul>
 *   <li>The RUNNING slot is <b>reserved before</b> creating the sub-agent session, so two
 *       parallel spawns with the same name cannot both succeed (Redis SET NX in Redis
 *       mode, atomic map compute in memory mode).</li>
 *   <li>Depth is enforced: the main agent is depth 0, a directly spawned sub-agent is
 *       depth 1; an orchestrator at depth {@code d} may only spawn while
 *       {@code d < uct8086.ai.orchestration.max-subagent-depth} (default 2). At the limit
 *       the tool rejects with a clear {@link ToolResult#error(String)} and the engine also
 *       hides {@code agent} from the run's tool list/system prompt.</li>
 *   <li>Completion/failure/cancellation always updates the shared terminal state. Late
 *       results never overwrite STOPPED (Redis Lua compare-by-token / memory guard).</li>
 *   <li>A throttled cooperative-cancel check polls the shared registry while running, so
 *       a {@code task_stop} written by another instance aborts the run at the next
 *       checkpoint (between prepare/tool/model-retry stages; an in-flight model call
 *       finishes first).</li>
 * </ul>
 *
 * <p>Blocking semantics: {@code wait=true} (default) blocks the orchestrating agent turn
 * until the sub-agent finishes (it runs on the caller thread / stream worker); it does
 * not start a new thread. {@code wait=false} runs on a bounded daemon pool (core 2,
 * max 6, queue 20) and returns immediately; the handle is local to this instance, so
 * cross-instance result collection relies on the shared registry status (the run itself
 * does not survive an instance crash — RUNNING state expires by TTL/heartbeat and the
 * name becomes reusable).
 *
 * <p>Arguments:
 * <ul>
 *   <li>{@code name} (required) — a short identifier for the sub-agent</li>
 *   <li>{@code role} (required) — the sub-agent's role/system prompt describing its expertise</li>
 *   <li>{@code task} (required) — the task to delegate to the sub-agent</li>
 *   <li>{@code wait} (optional, default true) — wait for the sub-agent to finish and return
 *       its result. Set to false to start it in the background, which allows running
 *       several sub-agents in parallel; fetch results later with {@code send_message}.</li>
 * </ul>
 */
@Component
public class AgentTool extends AbstractTool {

    private static final Logger log = LoggerFactory.getLogger(AgentTool.class);
    private static final long DEFAULT_COOP_CANCEL_CHECK_INTERVAL_MS = 500L;

    private final ObjectProvider<AgentEngine> agentEngineProvider;
    private final SessionManager sessionManager;
    private final SubagentRegistry subagentRegistry;
    private final HarnessProperties properties;

    @Autowired(required = false)
    private HarnessObservabilityMetrics observabilityMetrics;

    /** Throttle interval for shared STOPPED polling during a sub-agent run. */
    long coopCancelCheckIntervalMs = DEFAULT_COOP_CANCEL_CHECK_INTERVAL_MS;

    /** Executes background (wait=false) sub-agents, enabling parallel delegation. */
    private final ExecutorService subagentExecutor = new ThreadPoolExecutor(
            2, 6, 60L, TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(20),
            r -> {
                Thread t = new Thread(r, "uct8086-subagent-" + System.nanoTime());
                t.setDaemon(true);
                return t;
            });

    /** Backward-compatible constructor (default orchestration properties). */
    public AgentTool(ObjectProvider<AgentEngine> agentEngineProvider,
                     SessionManager sessionManager,
                     SubagentRegistry subagentRegistry) {
        this(agentEngineProvider, sessionManager, subagentRegistry, new HarnessProperties());
    }

    @Autowired
    public AgentTool(ObjectProvider<AgentEngine> agentEngineProvider,
                     SessionManager sessionManager,
                     SubagentRegistry subagentRegistry,
                     HarnessProperties properties) {
        super("agent",
                "Delegate a subtask to a sub-agent that runs in its own isolated session "
                        + "with a specialized role. Use this to break a complex task into "
                        + "parts and have a sub-agent handle each part. By default the call "
                        + "waits and returns the sub-agent's final answer. Set wait=false to "
                        + "start it in the background (call agent several times to run "
                        + "sub-agents in parallel), then use send_message to fetch each "
                        + "result and task_stop to abort one if needed.",
                ToolCategory.AGENT);
        this.agentEngineProvider = agentEngineProvider;
        this.sessionManager = sessionManager;
        this.subagentRegistry = subagentRegistry;
        this.properties = properties != null ? properties : new HarnessProperties();
    }

    /** Test/diagnostic hook to attach observability metrics manually. */
    public void setObservabilityMetrics(HarnessObservabilityMetrics observabilityMetrics) {
        this.observabilityMetrics = observabilityMetrics;
    }

    @Override
    protected ToolResult doExecute(Map<String, Object> arguments, ToolExecutionContext context) throws Exception {
        String name = requireString(arguments, "name");
        String role = requireString(arguments, "role");
        String task = requireString(arguments, "task");
        boolean wait = optionalBool(arguments, "wait", true);

        int currentDepth = context != null ? Math.max(0, context.agentDepth()) : 0;
        String currentAgent = context != null && context.agentName() != null
                && !context.agentName().isBlank() ? context.agentName() : "main";
        int maxDepth = Math.max(0, properties.getOrchestration().getMaxSubagentDepth());
        if (currentDepth >= maxDepth) {
            recordSubagentEvent("depth_rejected", "rejected");
            return ToolResult.error("Cannot delegate: maximum sub-agent depth (" + maxDepth
                    + ") reached at depth " + currentDepth + " (agent '" + currentAgent
                    + "'). Do the work directly instead of spawning another sub-agent.");
        }

        // Resolve the owning user from the orchestrator's session so the sub-agent is
        // billed and persisted under the same user.
        Long userId = sessionManager.resolveUserId(context.sessionId()).orElse(null);
        if (userId == null) {
            return ToolResult.error("Cannot delegate: unable to resolve user for session "
                    + context.sessionId());
        }

        AgentEngine engine = agentEngineProvider.getIfAvailable();
        if (engine == null) {
            return ToolResult.error("Cannot delegate: AgentEngine not initialized");
        }

        // Reserve the RUNNING slot BEFORE creating the session so two parallel spawns
        // with the same name cannot both succeed and a rejected spawn leaves no orphan
        // internal session behind.
        SubagentRegistry.SubagentState state;
        try {
            state = subagentRegistry.reserve(userId, name, role, task, currentDepth + 1,
                    currentAgent);
        } catch (IllegalStateException e) {
            return ToolResult.error(e.getMessage());
        }

        // The sub-agent gets its OWN internal session (created up front and registered
        // under the agent name) so its conversation stays isolated from the
        // orchestrator's history, while send_message can later continue it with full
        // context. The role system prompt is injected via additionalContext on every
        // execution.
        SessionManager.ConversationSession subSession;
        try {
            subSession = sessionManager.createSession(userId, "subagent:" + name, true);
            subagentRegistry.bindSession(state, subSession.id());
        } catch (Exception e) {
            subagentRegistry.markFailed(state, "failed to create sub-agent session: "
                    + e.getMessage());
            return ToolResult.error("Cannot start sub-agent '" + name
                    + "': failed to create session: " + e.getMessage());
        }

        log.info("Orchestrator delegating to sub-agent '{}' (userId={}, sessionId={}, depth={}, "
                        + "parent={}, wait={})",
                name, userId, subSession.id(), state.depth(), currentAgent, wait);

        BooleanSupplier sharedCancel = cooperativeCancel(userId, name, state);

        if (wait) {
            AgentLoopResult result = runAndTrack(engine, userId, state, task, sharedCancel);
            String waitOutcome = result.success() ? "completed"
                    : (state.status() == SubagentRegistry.Status.STOPPED ? "cancelled" : "failed");
            recordSubagentEvent("wait", waitOutcome);
            return toToolResult(name, state.depth(), result, subSession.id());
        }

        // Background mode: return immediately, the sub-agent keeps running.
        try {
            Future<?> future = subagentExecutor.submit(
                    () -> runAndTrack(engine, userId, state, task, sharedCancel));
            subagentRegistry.attachFuture(state, future);
        } catch (RejectedExecutionException e) {
            subagentRegistry.markFailed(state, "sub-agent executor is saturated");
            return ToolResult.error("Cannot start sub-agent '" + name + "': too many sub-agents "
                    + "are already queued. Wait for running ones to finish.");
        }
        return ToolResult.success("Sub-agent '" + name + "' started in the background (session "
                + subSession.id() + "). Continue with other work, then call send_message(name='"
                + name + "', message='...') to get its result, or task_stop(name='" + name
                + "') to abort it.",
                Map.of("subagent", name, "sessionId", subSession.id(), "async", true,
                        "depth", state.depth()));
    }

    /**
     * Run the sub-agent through the engine and keep the shared registry status in sync.
     * Interrupted/stopped runs keep STOPPED (late results are discarded by the registry).
     */
    private AgentLoopResult runAndTrack(AgentEngine engine, Long userId,
                                        SubagentRegistry.SubagentState state, String task,
                                        BooleanSupplier sharedCancel) {
        try {
            AgentLoopResult result = engine.execute(userId, task, state.sessionId(), state.role(),
                    AgentScope.SUBAGENT, null, state.depth(), state.name(), sharedCancel);
            if (result.success()) {
                subagentRegistry.markCompleted(state, result.response());
            } else {
                subagentRegistry.markFailed(state, result.error());
            }
            return result;
        } catch (Exception e) {
            // A sub-agent stopped via task_stop is already in the terminal STOPPED state,
            // so the markFailed below is a no-op for it.
            log.warn("Sub-agent '{}' failed: {}", state.name(), e.getMessage());
            subagentRegistry.markFailed(state, e.getMessage());
            return AgentLoopResult.failure("Sub-agent '" + state.name() + "' failed: "
                            + e.getMessage(), 0, java.util.List.of(),
                    new uct8086.ai.common.model.TokenUsage());
        }
    }

    /**
     * Cooperative cross-instance cancellation: poll the shared registry at a throttled
     * interval; STOPPED or a different generation token (name re-spawned) cancels the run.
     */
    private BooleanSupplier cooperativeCancel(Long userId, String name,
                                              SubagentRegistry.SubagentState state) {
        long[] lastCheck = {0L};
        boolean[] lastValue = {false};
        return () -> {
            if (state.status() == SubagentRegistry.Status.STOPPED) {
                return true;
            }
            long now = System.currentTimeMillis();
            if (now - lastCheck[0] < coopCancelCheckIntervalMs) {
                return lastValue[0];
            }
            lastCheck[0] = now;
            try {
                Optional<SubagentRegistry.SubagentState> current =
                        subagentRegistry.get(userId, name);
                boolean stopped = current.isPresent()
                        && (current.get().status() == SubagentRegistry.Status.STOPPED
                        || (state.token() != null && current.get().token() != null
                        && !state.token().equals(current.get().token())));
                lastValue[0] = stopped || state.status() == SubagentRegistry.Status.STOPPED;
            } catch (Exception e) {
                lastValue[0] = state.status() == SubagentRegistry.Status.STOPPED;
            }
            return lastValue[0];
        };
    }

    private static ToolResult toToolResult(String name, int depth, AgentLoopResult result,
                                           String sessionId) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("subagent", name);
        metadata.put("sessionId", sessionId);
        metadata.put("depth", depth);
        metadata.put("turns", result.turns());
        metadata.put("success", result.success());
        if (result.tokenUsage() != null) {
            metadata.put("inputTokens", result.tokenUsage().inputTokens());
            metadata.put("outputTokens", result.tokenUsage().outputTokens());
        }
        if (result.success()) {
            return ToolResult.success(result.response(), metadata);
        }
        return ToolResult.error("Sub-agent '" + name + "' failed: " + result.error(), metadata);
    }

    private static boolean optionalBool(Map<String, Object> arguments, String key, boolean defaultValue) {
        Object value = arguments.get(key);
        if (value == null) return defaultValue;
        if (value instanceof Boolean b) return b;
        return Boolean.parseBoolean(value.toString());
    }

    private void recordSubagentEvent(String action, String outcome) {
        try {
            if (observabilityMetrics != null) {
                String mode;
                try {
                    mode = subagentRegistry != null ? subagentRegistry.backendMode() : "unknown";
                } catch (Exception e) {
                    mode = "unknown";
                }
                observabilityMetrics.recordSubagentEvent(action, outcome, mode);
            }
        } catch (Exception ignored) {
            // metrics must never affect orchestration
        }
    }

    @PreDestroy
    void shutdownExecutor() {
        subagentExecutor.shutdownNow();
    }
}
