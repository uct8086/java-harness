package uct8086.ai.core.tool;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import uct8086.ai.common.enums.ToolCategory;
import uct8086.ai.common.model.ToolExecutionContext;
import uct8086.ai.common.model.ToolResult;
import uct8086.ai.coordinator.model.AgentScope;
import uct8086.ai.coordinator.registry.SubagentRegistry;
import uct8086.ai.core.engine.AgentEngine;
import uct8086.ai.core.engine.AgentLoopResult;
import uct8086.ai.core.session.SessionManager;

/**
 * Continue (or collect the result of) a sub-agent spawned with the {@code agent} tool.
 * Maps to OpenHarness's coordinator {@code send_message} primitive: the orchestrator
 * talks to a spawned agent by name.
 *
 * <ul>
 *   <li>If the sub-agent already finished, the message continues its conversation in its
 *       own session — the sub-agent remembers its full context (task, tools used, results).
 *       The session/messages live in MySQL and the state (sessionId/role/depth/status)
 *       lives in the shared registry, so continuation works even when the sub-agent was
 *       originally spawned on another instance.</li>
 *   <li>If the sub-agent is still running in the background (spawned with wait=false),
 *       this waits up to {@code wait_seconds} for it to finish and then delivers the
 *       message to it, returning its reply. When the run belongs to this instance the
 *       local {@link Future} handle is used (fast, interruptible); when it has no local
 *       handle (spawned on another instance / no local future) the shared registry state
 *       is polled and a clear timeout/disappeared message is returned instead of
 *       pretending a local future exists.</li>
 * </ul>
 *
 * <p>Arguments:
 * <ul>
 *   <li>{@code name} (required) — the sub-agent name given to the {@code agent} tool</li>
 *   <li>{@code message} (required) — the message to deliver</li>
 *   <li>{@code wait_seconds} (optional, default 120) — how long to wait for a still-running
 *       sub-agent before giving up (0 = do not wait)</li>
 * </ul>
 */
@Component
public class SendMessageTool extends AbstractTool {

    private static final Logger log = LoggerFactory.getLogger(SendMessageTool.class);
    private static final long DEFAULT_POLL_INTERVAL_MS = 250L;

    @FunctionalInterface
    interface Sleeper {
        void sleep(long millis) throws InterruptedException;
    }

    private final ObjectProvider<AgentEngine> agentEngineProvider;
    private final SessionManager sessionManager;
    private final SubagentRegistry subagentRegistry;
    private final Sleeper sleeper;
    private final long pollIntervalMs;

    @Autowired
    public SendMessageTool(ObjectProvider<AgentEngine> agentEngineProvider,
                           SessionManager sessionManager,
                           SubagentRegistry subagentRegistry) {
        this(agentEngineProvider, sessionManager, subagentRegistry, Thread::sleep,
                DEFAULT_POLL_INTERVAL_MS);
    }

    SendMessageTool(ObjectProvider<AgentEngine> agentEngineProvider,
                    SessionManager sessionManager,
                    SubagentRegistry subagentRegistry,
                    Sleeper sleeper,
                    long pollIntervalMs) {
        super("send_message",
                "Send a message to a sub-agent you spawned with the agent tool. If the "
                        + "sub-agent already finished, it continues the conversation in its own "
                        + "session with full context of its previous work. If it is still running "
                        + "in the background, this waits for it to finish (up to wait_seconds) "
                        + "and then delivers your message. Use it to collect results of parallel "
                        + "sub-agents or to ask follow-up questions.",
                ToolCategory.AGENT);
        this.agentEngineProvider = agentEngineProvider;
        this.sessionManager = sessionManager;
        this.subagentRegistry = subagentRegistry;
        this.sleeper = sleeper != null ? sleeper : Thread::sleep;
        this.pollIntervalMs = Math.max(1L, pollIntervalMs);
    }

    @Override
    protected ToolResult doExecute(Map<String, Object> arguments, ToolExecutionContext context) throws Exception {
        String name = requireString(arguments, "name");
        String message = requireString(arguments, "message");
        int waitSeconds = optionalInt(arguments, "wait_seconds", 120);

        Long userId = sessionManager.resolveUserId(context.sessionId()).orElse(null);
        if (userId == null) {
            return ToolResult.error("Cannot send message: unable to resolve user for session "
                    + context.sessionId());
        }

        SubagentRegistry.SubagentState state = subagentRegistry.get(userId, name).orElse(null);
        if (state == null) {
            return ToolResult.error("No sub-agent named '" + name
                    + "'. Spawn one first with the agent tool.");
        }

        // A background sub-agent may still be running: wait for it (bounded), then deliver.
        if (state.status() == SubagentRegistry.Status.RUNNING) {
            log.info("Sub-agent '{}' still running, waiting up to {}s before delivering message "
                    + "(localHandle={})", name, waitSeconds, state.future() != null);
            if (waitSeconds <= 0) {
                return stillRunningImmediate(state, name);
            }
            if (state.future() != null) {
                ToolResult awaited = awaitLocalCompletion(state, name, waitSeconds);
                if (awaited != null) {
                    return awaited;
                }
                state = subagentRegistry.get(userId, name).orElse(state);
            } else {
                ToolResult awaited = awaitSharedState(userId, name, waitSeconds);
                if (awaited != null) {
                    return awaited;
                }
                Optional<SubagentRegistry.SubagentState> refreshed =
                        subagentRegistry.get(userId, name);
                if (refreshed.isEmpty()) {
                    return ToolResult.error("No sub-agent named '" + name
                            + "' is visible in the registry (expired or unavailable).");
                }
                state = refreshed.get();
            }
            if (state.status() == SubagentRegistry.Status.RUNNING) {
                return stillRunningImmediate(state, name);
            }
        }

        switch (state.status()) {
            case COMPLETED -> {
                if (state.sessionId() == null || state.sessionId().isBlank()) {
                    return ToolResult.error("Cannot continue sub-agent '" + name
                            + "': its session id is missing. Re-spawn it with the agent tool.");
                }
                AgentEngine engine = agentEngineProvider.getIfAvailable();
                if (engine == null) {
                    return ToolResult.error("Cannot continue sub-agent: AgentEngine not initialized");
                }
                log.info("Continuing sub-agent '{}' in session {} (depth={})",
                        name, state.sessionId(), state.depth());
                AgentLoopResult result = engine.execute(userId, message, state.sessionId(),
                        state.role(), AgentScope.SUBAGENT, null, state.depth(), state.name(), null);
                subagentRegistry.markCompleted(state, result.response());

                Map<String, Object> metadata = new LinkedHashMap<>();
                metadata.put("subagent", name);
                metadata.put("sessionId", state.sessionId());
                metadata.put("turns", result.turns());
                metadata.put("success", result.success());
                if (result.success()) {
                    return ToolResult.success(result.response(), metadata);
                }
                return ToolResult.error("Sub-agent '" + name + "' failed: " + result.error(), metadata);
            }
            case FAILED -> {
                return ToolResult.error("Sub-agent '" + name + "' failed earlier: "
                        + safe(state.lastResponse()) + ". Re-spawn it with the agent tool if needed.");
            }
            case STOPPED -> {
                return ToolResult.error("Sub-agent '" + name
                        + "' was stopped with task_stop. Re-spawn it with the agent tool to run a new task.");
            }
            default -> {
                return statusError(state, name);
            }
        }
    }

    /**
     * Block on the local execution handle (sub-agent spawned by this instance).
     *
     * @return an error ToolResult if it is still running / was stopped while waiting,
     *         or null if it finished and the caller should proceed.
     */
    private ToolResult awaitLocalCompletion(SubagentRegistry.SubagentState state, String name,
                                            int waitSeconds) throws InterruptedException {
        Future<?> future = state.future();
        try {
            future.get(waitSeconds, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            return ToolResult.error("Sub-agent '" + name + "' is still running after " + waitSeconds
                    + "s. Retry later, raise wait_seconds, or use task_stop to abort it.");
        } catch (CancellationException e) {
            return ToolResult.error("Sub-agent '" + name + "' was stopped while running.");
        } catch (ExecutionException e) {
            log.warn("Background sub-agent '{}' ended with error: {}", name,
                    e.getCause() != null ? e.getCause().getMessage() : e.getMessage());
            // The registry recorded the failure; fall through so the caller reports it.
        }
        return null;
    }

    /**
     * Poll the shared registry when there is no local future (sub-agent running on
     * another instance, or a registry snapshot without a local handle).
     *
     * @return an error ToolResult on timeout / interruption / disappeared state, or null
     *         when the status left RUNNING.
     */
    private ToolResult awaitSharedState(Long userId, String name, int waitSeconds)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + waitSeconds * 1000L;
        while (true) {
            long remaining = deadline - System.currentTimeMillis();
            if (remaining <= 0) {
                break;
            }
            try {
                sleeper.sleep(Math.min(pollIntervalMs, remaining));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return ToolResult.error("Interrupted while waiting for sub-agent '" + name + "'.");
            }
            Optional<SubagentRegistry.SubagentState> current = subagentRegistry.get(userId, name);
            if (current.isEmpty()) {
                return ToolResult.error("Sub-agent '" + name + "' disappeared from the shared "
                        + "registry while waiting (expired or Redis unavailable). It may still "
                        + "be running on another instance; retry later or re-spawn it.");
            }
            if (current.get().status() != SubagentRegistry.Status.RUNNING) {
                return null;
            }
        }
        return ToolResult.error("Sub-agent '" + name + "' is still running after " + waitSeconds
                + "s but has no local wait handle (it may be running on another instance). "
                + "Retry later, raise wait_seconds, or use task_stop to abort it.");
    }

    private static ToolResult stillRunningImmediate(SubagentRegistry.SubagentState state,
                                                    String name) {
        return ToolResult.error("Sub-agent '" + name + "' is still running"
                + (state.future() == null ? " on another instance / without a local wait handle"
                : " but has no wait handle")
                + ". Retry in a moment or use task_stop.");
    }

    private static ToolResult statusError(SubagentRegistry.SubagentState state, String name) {
        return ToolResult.error("Sub-agent '" + name + "' is in state " + state.status()
                + " and cannot receive messages. Re-spawn it with the agent tool if needed.");
    }

    private static String safe(String value) {
        return value == null ? "unknown error" : value;
    }
}
