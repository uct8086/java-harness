package uct8086.ai.eval.runner;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import uct8086.ai.auth.entity.UserEntity;
import uct8086.ai.auth.mapper.UserMapper;
import uct8086.ai.common.model.TokenUsage;
import uct8086.ai.coordinator.model.AgentScope;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.core.engine.AgentEngine;
import uct8086.ai.core.engine.AgentLoopResult;
import uct8086.ai.core.session.SessionManager;
import uct8086.ai.eval.model.EvalCase;
import uct8086.ai.eval.model.TrialEvidence;
import uct8086.ai.eval.service.EvalAccessService;
import uct8086.ai.observability.TraceContext;
import uct8086.ai.observability.TraceContextHolder;
import uct8086.ai.observability.TraceEventEntity;
import uct8086.ai.observability.TraceRecorder;

import java.time.Instant;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static uct8086.ai.eval.EvalTestSupport.caseBuilder;
import static uct8086.ai.eval.EvalTestSupport.mapper;

class AgentEngineEvalSolverTest {

    private AgentEngine agentEngine;
    private SessionManager sessionManager;
    private TraceRecorder traceRecorder;
    private UserMapper userMapper;
    private HarnessProperties properties;
    private ObjectMapper objectMapper;
    private AgentEngineEvalSolver solver;

    @BeforeEach
    void setUp() {
        agentEngine = mock(AgentEngine.class);
        sessionManager = mock(SessionManager.class);
        traceRecorder = mock(TraceRecorder.class);
        userMapper = mock(UserMapper.class);
        properties = new HarnessProperties();
        objectMapper = mapper();
        solver = new AgentEngineEvalSolver(agentEngine, sessionManager, traceRecorder,
                userMapper, properties, objectMapper);
    }

    @AfterEach
    void tearDown() {
        TraceContextHolder.clear();
    }

    private static TraceEventEntity event(String traceId, String stage, String attrsJson) {
        TraceEventEntity e = new TraceEventEntity();
        e.setTraceId(traceId);
        e.setStage(stage);
        e.setName(stage);
        e.setStatus("ok");
        e.setDurationMs(5L);
        e.setAttributesJson(attrsJson);
        return e;
    }

    @Test
    void runsMultiTurnInSingleFreshSessionWithExplicitTracePerTurn() {
        EvalCase c = caseBuilder("case-1").turns("星巴克年假有几天？", "爱心假呢？").build();
        when(sessionManager.createSession(eq(7L), any())).thenReturn(
                new SessionManager.ConversationSession("sess-1", "Eval run-1 case-1 e2",
                        Instant.now(), Instant.now(), 0));
        when(traceRecorder.startTrace(isNull(), eq(7L), eq("sess-1")))
                .thenReturn(new TraceContext("trace-1", 7L, "sess-1", "sp1"))
                .thenReturn(new TraceContext("trace-2", 7L, "sess-1", "sp2"));
        AtomicReference<String> seenTrace1 = new AtomicReference<>();
        AtomicReference<String> seenTrace2 = new AtomicReference<>();
        when(agentEngine.execute(eq(7L), eq("星巴克年假有几天？"), eq("sess-1"), isNull()))
                .thenAnswer(inv -> {
                    seenTrace1.set(TraceContextHolder.current().orElseThrow().traceId());
                    return AgentLoopResult.success("年假答案", 2,
                            List.of(new AgentLoopResult.ToolCallRecord("knowledge_search", "{}", "ok", false, 5)),
                            TokenUsage.of(100, 20, 0.03),
                            List.of());
                });
        when(agentEngine.execute(eq(7L), eq("爱心假呢？"), eq("sess-1"), isNull()))
                .thenAnswer(inv -> {
                    seenTrace2.set(TraceContextHolder.current().orElseThrow().traceId());
                    return AgentLoopResult.success("爱心假答案", 1, List.of(),
                            TokenUsage.of(80, 10, 0.02), List.of());
                });
        when(traceRecorder.findByTraceId("trace-1")).thenReturn(List.of(
                event("trace-1", "query_rewrite",
                        "{\"resolvedQuery\":\"星巴克年假有几天\",\"retrievalQuery\":\"星巴克 年假\"}")));
        when(traceRecorder.findByTraceId("trace-2")).thenReturn(List.of(
                event("trace-2", "query_rewrite",
                        "{\"resolvedQuery\":\"星巴克 爱心假呢\",\"retrievalQuery\":\"星巴克 爱心假\"}")));

        List<TrialEvidence.TurnEvidence> sink = new ArrayList<>();
        TrialExecution ex = solver.execute(c, new TrialContext("run-1", "case-1", 2, 7L, 5000, sink));

        assertThat(ex.status()).isEqualTo(TrialExecution.Status.OK);
        assertThat(ex.sessionId()).isEqualTo("sess-1");
        assertThat(ex.turns()).hasSize(2);
        assertThat(ex.finalOutput()).isEqualTo("爱心假答案");
        assertThat(ex.traceIds()).containsExactly("trace-1", "trace-2");
        assertThat(ex.toolCalls()).hasSize(1);
        assertThat(ex.inputTokens()).isEqualTo(180);
        assertThat(ex.outputTokens()).isEqualTo(30);
        assertThat(ex.totalTokens()).isEqualTo(210);
        assertThat(ex.cost()).isCloseTo(0.05, org.assertj.core.data.Offset.offset(1e-9));
        assertThat(seenTrace1.get()).isEqualTo("trace-1");
        assertThat(seenTrace2.get()).isEqualTo("trace-2");
        assertThat(ex.turns().get(1).resolvedQuery()).isEqualTo("星巴克 爱心假呢");
        assertThat(ex.turns().get(1).retrievalQuery()).isEqualTo("星巴克 爱心假");
        assertThat(ex.turns().get(1).traceEvents()).hasSize(1);
        assertThat(sink).hasSize(2);
        assertThat(TraceContextHolder.current()).isEmpty();

        verify(sessionManager, times(1)).createSession(eq(7L), any());
        ArgumentCaptor<String> nameCaptor = ArgumentCaptor.forClass(String.class);
        verify(sessionManager).createSession(eq(7L), nameCaptor.capture());
        assertThat(nameCaptor.getValue()).isEqualTo("Eval run-1 case-1 e2");
        verify(agentEngine, times(2)).execute(eq(7L), any(), eq("sess-1"), isNull());
    }

    @Test
    void missingTraceLeavesResolvedQueryNullInsteadOfFabricatingRawQuery() {
        EvalCase c = caseBuilder("case-n").turns("q").build();
        when(sessionManager.createSession(eq(7L), any())).thenReturn(
                new SessionManager.ConversationSession("s", "n", Instant.now(), Instant.now(), 0));
        when(traceRecorder.startTrace(isNull(), eq(7L), eq("s")))
                .thenReturn(new TraceContext("t", 7L, "s", "sp"));
        when(agentEngine.execute(eq(7L), eq("q"), eq("s"), isNull()))
                .thenReturn(AgentLoopResult.success("a", 1, List.of(), new TokenUsage()));
        when(traceRecorder.findByTraceId("t")).thenReturn(List.of());

        TrialExecution ex = solver.execute(c, new TrialContext("r", "case-n", 1, 7L, 5000, null));
        assertThat(ex.status()).isEqualTo(TrialExecution.Status.OK);
        assertThat(ex.turns().get(0).resolvedQuery()).isNull();
        assertThat(ex.turns().get(0).traceEvents()).isEmpty();
    }

    @Test
    void agentFailureReturnsErrorWithPartialTurns() {
        EvalCase c = caseBuilder("case-e").turns("q1", "q2").build();
        when(sessionManager.createSession(eq(7L), any())).thenReturn(
                new SessionManager.ConversationSession("s", "n", Instant.now(), Instant.now(), 0));
        when(traceRecorder.startTrace(isNull(), eq(7L), eq("s")))
                .thenReturn(new TraceContext("t1", 7L, "s", "sp"));
        when(agentEngine.execute(eq(7L), eq("q1"), eq("s"), isNull()))
                .thenReturn(AgentLoopResult.failure("model down", 0, List.of(), new TokenUsage()));
        when(traceRecorder.findByTraceId("t1")).thenReturn(List.of());

        TrialExecution ex = solver.execute(c, new TrialContext("r", "case-e", 1, 7L, 5000, null));
        assertThat(ex.status()).isEqualTo(TrialExecution.Status.ERROR);
        assertThat(ex.errorMessage()).isEqualTo("model down");
        assertThat(ex.turns()).hasSize(1);
        verify(agentEngine, times(1)).execute(eq(7L), eq("q1"), eq("s"), isNull());
        verify(agentEngine, never()).execute(eq(7L), eq("q2"), eq("s"), isNull());
    }

    @Test
    void agentExceptionReturnsErrorAndConfiguredEvalUserIsUsedWhenPresent() {
        EvalCase c = caseBuilder("case-x").turns("q").build();
        properties.getEval().setEvalUserId(99L);
        UserEntity user = new UserEntity();
        user.setId(99L);
        when(userMapper.selectById(99L)).thenReturn(user);
        when(sessionManager.createSession(eq(99L), any())).thenReturn(
                new SessionManager.ConversationSession("s", "n", Instant.now(), Instant.now(), 0));
        when(traceRecorder.startTrace(isNull(), eq(99L), eq("s")))
                .thenReturn(new TraceContext("t", 99L, "s", "sp"));
        when(agentEngine.execute(eq(99L), eq("q"), eq("s"), isNull()))
                .thenThrow(new IllegalStateException("network boom"));

        TrialExecution ex = solver.execute(c, new TrialContext("r", "case-x", 1, 7L, 5000, null));
        assertThat(ex.status()).isEqualTo(TrialExecution.Status.ERROR);
        assertThat(ex.errorMessage()).contains("network boom");
        assertThat(ex.turns()).hasSize(1);
        verify(sessionManager).createSession(eq(99L), any());
    }

    @Test
    void missingConfiguredEvalUserFallsBackToCaller() {
        EvalCase c = caseBuilder("case-f").turns("q").build();
        properties.getEval().setEvalUserId(99L);
        when(userMapper.selectById(99L)).thenReturn(null);
        when(sessionManager.createSession(eq(7L), any())).thenReturn(
                new SessionManager.ConversationSession("s", "n", Instant.now(), Instant.now(), 0));
        when(traceRecorder.startTrace(isNull(), eq(7L), eq("s")))
                .thenReturn(new TraceContext("t", 7L, "s", "sp"));
        when(agentEngine.execute(eq(7L), eq("q"), eq("s"), isNull()))
                .thenReturn(AgentLoopResult.success("a", 1, List.of(), new TokenUsage()));
        when(traceRecorder.findByTraceId("t")).thenReturn(List.of());
        TrialExecution ex = solver.execute(c, new TrialContext("r", "case-f", 1, 7L, 5000, null));
        assertThat(ex.status()).isEqualTo(TrialExecution.Status.OK);
        verify(sessionManager).createSession(eq(7L), any());
    }

    @Test
    void workspaceOverrideIsPassedToAgentEngineWhenContextHasWorkspace() {
        EvalCase c = caseBuilder("case-w").turns("q").build();
        Path workspace = Path.of("target", "test-eval-ws");
        when(sessionManager.createSession(eq(7L), any())).thenReturn(
                new SessionManager.ConversationSession("s", "n", Instant.now(), Instant.now(), 0));
        when(traceRecorder.startTrace(isNull(), eq(7L), eq("s")))
                .thenReturn(new TraceContext("t", 7L, "s", "sp"));
        when(agentEngine.execute(eq(7L), eq("q"), eq("s"), isNull(), eq(AgentScope.MAIN), eq(workspace)))
                .thenReturn(AgentLoopResult.success("a", 1, List.of(), new TokenUsage()));
        when(traceRecorder.findByTraceId("t")).thenReturn(List.of());

        TrialExecution ex = solver.execute(c,
                new TrialContext("r", "case-w", 1, 7L, 5000, null, workspace));

        assertThat(ex.status()).isEqualTo(TrialExecution.Status.OK);
        verify(agentEngine).execute(eq(7L), eq("q"), eq("s"), isNull(),
                eq(AgentScope.MAIN), eq(workspace));
        verify(agentEngine, never()).execute(eq(7L), any(), eq("s"), isNull());
    }

    @Test
    void usesEvalAccessServiceResolvedUserWhenAvailable() {
        EvalAccessService access = mock(EvalAccessService.class);
        when(access.resolveEvalUserId(7L)).thenReturn(99L);
        AgentEngineEvalSolver withAccess = new AgentEngineEvalSolver(agentEngine, sessionManager,
                traceRecorder, userMapper, properties, objectMapper, access);
        EvalCase c = caseBuilder("case-a").turns("q").build();
        when(sessionManager.createSession(eq(99L), any())).thenReturn(
                new SessionManager.ConversationSession("s", "n", Instant.now(), Instant.now(), 0));
        when(traceRecorder.startTrace(isNull(), eq(99L), eq("s")))
                .thenReturn(new TraceContext("t", 99L, "s", "sp"));
        when(agentEngine.execute(eq(99L), eq("q"), eq("s"), isNull()))
                .thenReturn(AgentLoopResult.success("a", 1, List.of(), new TokenUsage()));
        when(traceRecorder.findByTraceId("t")).thenReturn(List.of());

        TrialExecution ex = withAccess.execute(c,
                new TrialContext("r", "case-a", 1, 7L, 5000, null));

        assertThat(ex.status()).isEqualTo(TrialExecution.Status.OK);
        verify(access).resolveEvalUserId(7L);
        verify(sessionManager).createSession(eq(99L), any());
        verify(agentEngine).execute(eq(99L), eq("q"), eq("s"), isNull());
    }
}
