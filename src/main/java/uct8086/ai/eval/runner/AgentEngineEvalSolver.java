package uct8086.ai.eval.runner;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import uct8086.ai.auth.entity.UserEntity;
import uct8086.ai.auth.mapper.UserMapper;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.core.engine.AgentEngine;
import uct8086.ai.core.engine.AgentLoopResult;
import uct8086.ai.core.engine.AgentRunOptions;
import uct8086.ai.core.session.SessionManager;
import uct8086.ai.coordinator.model.AgentScope;
import uct8086.ai.eval.model.EvalCase;
import uct8086.ai.eval.model.TrialEvidence;
import uct8086.ai.eval.service.EvalAccessService;
import uct8086.ai.observability.TraceContext;
import uct8086.ai.observability.TraceContextHolder;
import uct8086.ai.observability.TraceEventEntity;
import uct8086.ai.observability.TraceRecorder;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Real solver backed by {@link AgentEngine}. Every trial creates a fresh independent
 * session; all turns of the case run in that same session, and each turn gets its own
 * explicit trace context so trace events can be collected by trace id afterwards.
 */
@Component
public class AgentEngineEvalSolver implements EvalSolver {

    private static final Logger log = LoggerFactory.getLogger(AgentEngineEvalSolver.class);
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};
    private static final int MAX_SESSION_NAME_CHARS = 200;

    private final AgentEngine agentEngine;
    private final SessionManager sessionManager;
    private final TraceRecorder traceRecorder;
    private final UserMapper userMapper;
    private final HarnessProperties properties;
    private final ObjectMapper objectMapper;
    private final EvalAccessService evalAccessService;

    @Autowired
    public AgentEngineEvalSolver(AgentEngine agentEngine,
                                 SessionManager sessionManager,
                                 TraceRecorder traceRecorder,
                                 UserMapper userMapper,
                                 HarnessProperties properties,
                                 ObjectMapper objectMapper,
                                 EvalAccessService evalAccessService) {
        this.agentEngine = agentEngine;
        this.sessionManager = sessionManager;
        this.traceRecorder = traceRecorder;
        this.userMapper = userMapper;
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.evalAccessService = evalAccessService;
    }

    /** Legacy/lightweight constructor without {@link EvalAccessService} (uses old eval-user-id logic). */
    public AgentEngineEvalSolver(AgentEngine agentEngine,
                                 SessionManager sessionManager,
                                 TraceRecorder traceRecorder,
                                 UserMapper userMapper,
                                 HarnessProperties properties,
                                 ObjectMapper objectMapper) {
        this(agentEngine, sessionManager, traceRecorder, userMapper, properties,
                objectMapper, null);
    }

    @Override
    public TrialExecution execute(EvalCase caseDef, TrialContext ctx) {
        long started = System.currentTimeMillis();
        Long effectiveUserId = resolveUserId(ctx.userId());
        if (effectiveUserId == null) {
            return TrialExecution.error("no eval user id available (caller and eval-user-id are null)",
                    List.of(), null, List.of(), 0);
        }
        List<String> inputTurns = caseDef.input().effectiveTurns();
        if (inputTurns.isEmpty()) {
            return TrialExecution.error("case has no input turns", List.of(), null, List.of(), 0);
        }
        String sessionId;
        try {
            sessionId = sessionManager.createSession(effectiveUserId,
                    sessionName(ctx, caseDef)).id();
        } catch (Exception e) {
            return TrialExecution.error("failed to create eval session: " + e.getMessage(),
                    List.of(), null, List.of(), System.currentTimeMillis() - started);
        }

        List<TrialEvidence.TurnEvidence> turns = new ArrayList<>();
        List<TrialEvidence.ToolCallEvidence> allToolCalls = new ArrayList<>();
        List<String> traceIds = new ArrayList<>();
        long inputTokens = 0, outputTokens = 0, totalTokens = 0;
        double totalCost = 0.0;
        String additionalContext = caseDef.input().additionalContext();

        for (String userMessage : inputTurns) {
            long turnStarted = System.currentTimeMillis();
            TraceContext previous = TraceContextHolder.current().orElse(null);
            TraceContext traceCtx = traceRecorder != null
                    ? traceRecorder.startTrace(null, effectiveUserId, sessionId)
                    : new TraceContext(UUID.randomUUID().toString(), effectiveUserId,
                    sessionId, UUID.randomUUID().toString());
            AgentLoopResult result;
            try {
                TraceContextHolder.start(traceCtx);
                AgentRunOptions runOptions = AgentRunOptions.of(ctx.agentModel(),
                        ctx.temperature(), ctx.systemPromptSuffix());
                if (!runOptions.isEmpty()) {
                    result = agentEngine.execute(effectiveUserId, userMessage, sessionId,
                            additionalContext, AgentScope.MAIN, ctx.workspace(), 0,
                            "main", null, runOptions);
                } else if (ctx.workspace() != null) {
                    result = agentEngine.execute(effectiveUserId, userMessage, sessionId,
                            additionalContext, AgentScope.MAIN, ctx.workspace());
                } else {
                    result = agentEngine.execute(effectiveUserId, userMessage, sessionId,
                            additionalContext);
                }
            } catch (Exception e) {
                log.warn("[EVAL-SOLVER] turn failed for case {}: {}", caseDef.id(), e.getMessage());
                TrialEvidence.TurnEvidence failedTurn = new TrialEvidence.TurnEvidence(
                        userMessage, additionalContext, null, null, null, null, false,
                        e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage(),
                        null, List.of(), 0, List.of(), TrialEvidence.TokenUsageEvidence.ZERO,
                        0.0, traceCtx.traceId(), List.of(), System.currentTimeMillis() - turnStarted);
                turns.add(failedTurn);
                addToSink(ctx, failedTurn);
                return TrialExecution.error(failedTurn.error(), turns, sessionId, traceIds,
                        System.currentTimeMillis() - started);
            } finally {
                if (previous != null) {
                    TraceContextHolder.start(previous);
                } else {
                    TraceContextHolder.clear();
                }
            }

            List<TrialEvidence.TraceEventEvidence> traceEvents = collectTraceEvents(traceCtx.traceId());
            String resolvedQuery = traceAttr(traceEvents, "query_rewrite", "resolvedQuery");
            String retrievalQuery = traceAttr(traceEvents, "query_rewrite", "retrievalQuery");
            traceIds.add(traceCtx.traceId());

            var usage = result.tokenUsage() == null
                    ? new uct8086.ai.common.model.TokenUsage()
                    : result.tokenUsage();
            List<TrialEvidence.ToolCallEvidence> turnToolCalls = result.toolCalls() == null
                    ? List.of()
                    : result.toolCalls().stream()
                    .map(tc -> new TrialEvidence.ToolCallEvidence(
                            tc.toolName(), tc.arguments(), tc.result(), tc.isError(), tc.durationMs()))
                    .toList();
            var clarification = result.pendingClarify() == null ? null
                    : new TrialEvidence.ClarificationEvidence(
                    result.pendingClarify().question(), result.pendingClarify().reason());
            TrialEvidence.TurnEvidence turn = new TrialEvidence.TurnEvidence(
                    userMessage,
                    additionalContext,
                    resolvedQuery,
                    retrievalQuery,
                    retrievalQuery,
                    result.response(),
                    result.success(),
                    result.error(),
                    clarification,
                    result.citations(),
                    result.turns(),
                    turnToolCalls,
                    new TrialEvidence.TokenUsageEvidence(
                            usage.inputTokens(), usage.outputTokens(), usage.totalTokens(), usage.cost()),
                    usage.cost(),
                    traceCtx.traceId(),
                    traceEvents,
                    System.currentTimeMillis() - turnStarted);
            turns.add(turn);
            addToSink(ctx, turn);
            allToolCalls.addAll(turnToolCalls);
            inputTokens += usage.inputTokens();
            outputTokens += usage.outputTokens();
            totalTokens += usage.totalTokens() > 0 ? usage.totalTokens()
                    : usage.inputTokens() + usage.outputTokens();
            totalCost += usage.cost();

            if (!result.success()) {
                String error = result.error() == null || result.error().isBlank()
                        ? "agent execution failed" : result.error();
                return new TrialExecution(TrialExecution.Status.ERROR, turns, lastOutput(turns),
                        allToolCalls, inputTokens, outputTokens, totalTokens, totalCost,
                        System.currentTimeMillis() - started, sessionId, traceIds, error, 0);
            }
        }
        String finalOutput = lastOutput(turns);
        return new TrialExecution(TrialExecution.Status.OK, turns, finalOutput, allToolCalls,
                inputTokens, outputTokens, totalTokens, totalCost,
                System.currentTimeMillis() - started, sessionId, traceIds, null, 0);
    }

    private Long resolveUserId(Long callerUserId) {
        if (evalAccessService != null) {
            return evalAccessService.resolveEvalUserId(callerUserId);
        }
        Long configured = properties.getEval().getEvalUserId();
        if (configured != null) {
            if (userMapper == null) {
                return configured;
            }
            try {
                UserEntity user = userMapper.selectById(configured);
                if (user != null) {
                    return configured;
                }
                log.warn("[EVAL-SOLVER] configured eval-user-id {} not found; falling back to caller {}",
                        configured, callerUserId);
            } catch (Exception e) {
                log.warn("[EVAL-SOLVER] failed to verify eval-user-id {}: {}; falling back to caller",
                        configured, e.getMessage());
            }
        }
        return callerUserId;
    }

    private static String sessionName(TrialContext ctx, EvalCase caseDef) {
        String name = "Eval " + ctx.runId() + " " + caseDef.id() + " e" + ctx.epoch();
        return name.length() <= MAX_SESSION_NAME_CHARS
                ? name : name.substring(0, MAX_SESSION_NAME_CHARS);
    }

    private void addToSink(TrialContext ctx, TrialEvidence.TurnEvidence turn) {
        if (ctx != null && ctx.turnSink() != null) {
            try {
                ctx.turnSink().add(turn);
            } catch (Exception ignored) {
                // progress sink is best-effort only
            }
        }
    }

    private List<TrialEvidence.TraceEventEvidence> collectTraceEvents(String traceId) {
        if (traceRecorder == null || traceId == null || traceId.isBlank()) {
            return List.of();
        }
        List<TraceEventEntity> rows;
        try {
            rows = traceRecorder.findByTraceId(traceId);
        } catch (Exception e) {
            log.warn("[EVAL-SOLVER] failed to read trace {}: {}", traceId, e.getMessage());
            return List.of();
        }
        if (rows == null || rows.isEmpty()) {
            return List.of();
        }
        List<TrialEvidence.TraceEventEvidence> events = new ArrayList<>();
        for (TraceEventEntity row : rows) {
            Map<String, Object> attrs = Map.of();
            if (row.getAttributesJson() != null && !row.getAttributesJson().isBlank()) {
                try {
                    Map<String, Object> parsed = objectMapper.readValue(row.getAttributesJson(), MAP_TYPE);
                    if (parsed != null) {
                        attrs = parsed;
                    }
                } catch (Exception e) {
                    attrs = Map.of("_rawAttributes", row.getAttributesJson());
                }
            }
            events.add(new TrialEvidence.TraceEventEvidence(
                    row.getStage(), row.getName(), row.getStatus(), row.getDurationMs(), attrs));
        }
        return events;
    }

    private static String traceAttr(List<TrialEvidence.TraceEventEvidence> events,
                                    String stage, String attr) {
        for (TrialEvidence.TraceEventEvidence event : events) {
            if (stage.equals(event.stage()) && event.attributes() != null) {
                Object value = event.attributes().get(attr);
                if (value instanceof String s && !s.isBlank()) {
                    return s;
                }
            }
        }
        return null;
    }

    private static String lastOutput(List<TrialEvidence.TurnEvidence> turns) {
        if (turns == null || turns.isEmpty()) {
            return null;
        }
        return turns.get(turns.size() - 1).output();
    }
}
