package uct8086.ai.core.tool;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.test.util.ReflectionTestUtils;
import uct8086.ai.common.enums.PermissionMode;
import uct8086.ai.common.model.ToolExecutionContext;
import uct8086.ai.common.model.ToolResult;
import uct8086.ai.common.model.TokenUsage;
import uct8086.ai.coordinator.model.AgentScope;
import uct8086.ai.coordinator.registry.InMemorySubagentRegistry;
import uct8086.ai.coordinator.registry.SubagentRegistry;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.core.engine.AgentEngine;
import uct8086.ai.core.engine.AgentLoopResult;
import uct8086.ai.core.session.SessionManager;

/**
 * Verifies P1 phase A orchestration tool behavior: registry preemption before session
 * creation, recursion depth rejection/propagation, cooperative stop, late-result
 * discard, background execution, cross-instance send_message continuation and
 * shared-state polling when no local future exists.
 */
class OrchestrationToolsTest {

    private HarnessProperties properties;
    private AgentEngine engine;
    private ObjectProvider<AgentEngine> engineProvider;
    private SessionManager sessionManager;
    private InMemorySubagentRegistry registry;
    private AgentTool agentTool;
    private SendMessageTool sendMessageTool;
    private TaskStopTool taskStopTool;

    @SuppressWarnings("unchecked")
    @BeforeEach
    void setUp() {
        properties = new HarnessProperties();
        properties.getOrchestration().setMaxSubagentDepth(2);
        engine = mock(AgentEngine.class);
        engineProvider = mock(ObjectProvider.class);
        when(engineProvider.getIfAvailable()).thenReturn(engine);
        sessionManager = mock(SessionManager.class);
        when(sessionManager.resolveUserId("s1")).thenReturn(java.util.Optional.of(7L));
        when(sessionManager.createSession(eq(7L), any(), anyBoolean()))
                .thenAnswer(inv -> new SessionManager.ConversationSession("sess-1",
                        inv.getArgument(1), Instant.now(), Instant.now(), 0));
        registry = new InMemorySubagentRegistry();
        agentTool = new AgentTool(engineProvider, sessionManager, registry, properties);
        sendMessageTool = new SendMessageTool(engineProvider, sessionManager, registry,
                Thread::sleep, 5L);
        taskStopTool = new TaskStopTool(registry, sessionManager);
    }

    private static Map<String, Object> agentArgs(String name, String role, String task,
                                                 Boolean wait) {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("name", name);
        args.put("role", role);
        args.put("task", task);
        if (wait != null) {
            args.put("wait", wait);
        }
        return args;
    }

    private static ToolExecutionContext context(int depth, String agentName) {
        return new ToolExecutionContext("s1", Path.of("."), PermissionMode.AUTO, 7L, null,
                "run-1", null, () -> false, depth, agentName);
    }

    private static AgentLoopResult ok(String response) {
        return AgentLoopResult.success(response, 1, List.of(), new TokenUsage());
    }

    // ------------------------------------------------------------ AgentTool

    @Test
    void agentToolPropagatesDepthAndParentAndReservesBeforeSession() {
        AtomicReference<BooleanSupplier> cancelRef = new AtomicReference<>();
        when(engine.execute(eq(7L), eq("do work"), eq("sess-1"), eq("role-x"),
                eq(AgentScope.SUBAGENT), isNull(), eq(2), eq("researcher"), any()))
                .thenAnswer(inv -> {
                    cancelRef.set(inv.getArgument(8));
                    return ok("done");
                });

        ToolResult result = agentTool.execute(
                agentArgs("researcher", "role-x", "do work", true), context(1, "parent"));

        assertThat(result.isError()).isFalse();
        assertThat(result.output()).isEqualTo("done");
        assertThat(result.metadata())
                .containsEntry("subagent", "researcher")
                .containsEntry("sessionId", "sess-1")
                .containsEntry("depth", 2);
        assertThat(cancelRef.get()).isNotNull();
        SubagentRegistry.SubagentState state = registry.get(7L, "researcher").orElseThrow();
        assertThat(state.status()).isEqualTo(SubagentRegistry.Status.COMPLETED);
        assertThat(state.depth()).isEqualTo(2);
        assertThat(state.parentName()).isEqualTo("parent");
        assertThat(state.sessionId()).isEqualTo("sess-1");
        verify(sessionManager).createSession(7L, "subagent:researcher", true);
    }

    @Test
    void duplicateRunningNameIsRejectedBeforeCreatingSession() {
        registry.reserve(7L, "researcher", "old", "old task", 1, "main");

        ToolResult result = agentTool.execute(
                agentArgs("researcher", "role", "task", true), context(0, "main"));

        assertThat(result.isError()).isTrue();
        assertThat(result.output()).contains("already running");
        verify(sessionManager, never()).createSession(any(), any(), anyBoolean());
        verify(engine, never()).execute(anyLong(), any(), any(), any(), any(), any(),
                anyInt(), any(), any());
    }

    @Test
    void depthLimitRejectsSpawnWithClearError() {
        properties.getOrchestration().setMaxSubagentDepth(1);

        ToolResult result = agentTool.execute(
                agentArgs("grandchild", "role", "task", true), context(1, "child"));

        assertThat(result.isError()).isTrue();
        assertThat(result.output()).contains("maximum sub-agent depth (1)")
                .contains("child");
        verify(sessionManager, never()).createSession(any(), any(), anyBoolean());
        assertThat(registry.get(7L, "grandchild")).isEmpty();
    }

    @Test
    void engineFailureAndExceptionMarkRegistryFailed() {
        when(engine.execute(eq(7L), eq("task"), eq("sess-1"), eq("role"),
                eq(AgentScope.SUBAGENT), isNull(), eq(1), eq("worker"), any()))
                .thenReturn(AgentLoopResult.failure("model boom", 1, List.of(), new TokenUsage()));
        ToolResult failed = agentTool.execute(agentArgs("worker", "role", "task", true),
                context(0, "main"));
        assertThat(failed.isError()).isTrue();
        assertThat(failed.output()).contains("model boom");
        assertThat(registry.get(7L, "worker").orElseThrow().status())
                .isEqualTo(SubagentRegistry.Status.FAILED);

        when(engine.execute(eq(7L), eq("task2"), eq("sess-1"), eq("role"),
                eq(AgentScope.SUBAGENT), isNull(), eq(1), eq("worker2"), any()))
                .thenThrow(new RuntimeException("engine exploded"));
        ToolResult thrown = agentTool.execute(agentArgs("worker2", "role", "task2", true),
                context(0, "main"));
        assertThat(thrown.isError()).isTrue();
        assertThat(thrown.output()).contains("engine exploded");
        assertThat(registry.get(7L, "worker2").orElseThrow().status())
                .isEqualTo(SubagentRegistry.Status.FAILED);
    }

    @Test
    void lateSuccessCannotOverwriteStoppedState() {
        when(engine.execute(eq(7L), eq("task"), eq("sess-1"), eq("role"),
                eq(AgentScope.SUBAGENT), isNull(), eq(1), eq("worker"), any()))
                .thenAnswer(inv -> {
                    registry.markStopped(7L, "worker");
                    return ok("late success");
                });

        agentTool.execute(agentArgs("worker", "role", "task", true), context(0, "main"));

        SubagentRegistry.SubagentState state = registry.get(7L, "worker").orElseThrow();
        assertThat(state.status()).isEqualTo(SubagentRegistry.Status.STOPPED);
        assertThat(state.lastResponse()).isNull();
    }

    @Test
    void cooperativeCancelChecksSharedStoppedState() {
        SubagentRegistry.SubagentState state = registry.reserve(7L, "worker", "role",
                "task", 1, "main");
        agentTool.coopCancelCheckIntervalMs = 0L;
        BooleanSupplier cancel = ReflectionTestUtils.invokeMethod(agentTool,
                "cooperativeCancel", 7L, "worker", state);
        assertThat(cancel).isNotNull();
        assertThat(cancel.getAsBoolean()).isFalse();

        registry.markStopped(state);

        assertThat(cancel.getAsBoolean()).isTrue();
    }

    @Test
    void backgroundWaitFalseRunsBoundedPoolAndCompletes() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch entered = new CountDownLatch(1);
        when(engine.execute(eq(7L), eq("task"), eq("sess-1"), eq("role"),
                eq(AgentScope.SUBAGENT), isNull(), eq(1), eq("worker"), any()))
                .thenAnswer(inv -> {
                    entered.countDown();
                    release.await(5, TimeUnit.SECONDS);
                    return ok("background done");
                });

        ToolResult result = agentTool.execute(agentArgs("worker", "role", "task", false),
                context(0, "main"));

        assertThat(result.isError()).isFalse();
        assertThat(result.metadata()).containsEntry("async", true);
        assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
        SubagentRegistry.SubagentState state = registry.get(7L, "worker").orElseThrow();
        assertThat(state.status()).isEqualTo(SubagentRegistry.Status.RUNNING);
        assertThat(state.future()).isNotNull();

        release.countDown();
        long deadline = System.currentTimeMillis() + 3000;
        while (registry.get(7L, "worker").orElseThrow().status()
                == SubagentRegistry.Status.RUNNING && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }
        assertThat(registry.get(7L, "worker").orElseThrow().status())
                .isEqualTo(SubagentRegistry.Status.COMPLETED);
    }

    // ------------------------------------------------------------ SendMessageTool

    @Test
    void sendMessageContinuesCompletedAgentCrossInstance() {
        SubagentRegistry.SubagentState state = registry.reserve(7L, "worker", "role",
                "task", 1, "main");
        registry.bindSession(state, "sess-1");
        registry.markCompleted(state, "finished");
        when(engine.execute(eq(7L), eq("follow up"), eq("sess-1"), eq("role"),
                eq(AgentScope.SUBAGENT), isNull(), eq(1), eq("worker"), isNull()))
                .thenReturn(ok("reply"));

        ToolResult result = sendMessageTool.execute(
                Map.of("name", "worker", "message", "follow up"), context(0, "main"));

        assertThat(result.isError()).isFalse();
        assertThat(result.output()).isEqualTo("reply");
        assertThat(registry.get(7L, "worker").orElseThrow().status())
                .isEqualTo(SubagentRegistry.Status.COMPLETED);
        verify(engine).execute(eq(7L), eq("follow up"), eq("sess-1"), eq("role"),
                eq(AgentScope.SUBAGENT), isNull(), eq(1), eq("worker"), isNull());
    }

    @Test
    void sendMessageWaitsOnLocalFutureThenContinues() {
        SubagentRegistry.SubagentState state = registry.reserve(7L, "worker", "role",
                "task", 1, "main");
        registry.bindSession(state, "sess-1");
        Future<Object> localFuture = new Future<>() {
            @Override public boolean cancel(boolean b) { return false; }
            @Override public boolean isCancelled() { return false; }
            @Override public boolean isDone() { return false; }
            @Override public Object get() {
                registry.markCompleted(state, "first result");
                return "first result";
            }
            @Override public Object get(long timeout, TimeUnit unit) { return get(); }
        };
        registry.attachFuture(state, localFuture);
        when(engine.execute(eq(7L), eq("follow up"), eq("sess-1"), eq("role"),
                eq(AgentScope.SUBAGENT), isNull(), eq(1), eq("worker"), isNull()))
                .thenReturn(ok("reply after wait"));

        ToolResult result = sendMessageTool.execute(
                Map.of("name", "worker", "message", "follow up", "wait_seconds", 5),
                context(0, "main"));

        assertThat(result.isError()).isFalse();
        assertThat(result.output()).isEqualTo("reply after wait");
    }

    @Test
    void sendMessagePollsSharedStateWhenNoLocalFuture() {
        SubagentRegistry.SubagentState state = registry.reserve(7L, "worker", "role",
                "task", 1, "main");
        registry.bindSession(state, "sess-1");
        AtomicInteger polls = new AtomicInteger();
        SendMessageTool pollingTool = new SendMessageTool(engineProvider, sessionManager,
                registry, millis -> {
                    if (polls.incrementAndGet() >= 2) {
                        registry.markCompleted(state, "remote done");
                    }
                }, 1L);
        when(engine.execute(eq(7L), eq("follow up"), eq("sess-1"), eq("role"),
                eq(AgentScope.SUBAGENT), isNull(), eq(1), eq("worker"), isNull()))
                .thenReturn(ok("reply"));

        ToolResult result = pollingTool.execute(
                Map.of("name", "worker", "message", "follow up", "wait_seconds", 5),
                context(0, "main"));

        assertThat(result.isError()).isFalse();
        assertThat(result.output()).isEqualTo("reply");
        assertThat(polls.get()).isGreaterThanOrEqualTo(2);
    }

    @Test
    void sendMessageRunningWithoutLocalHandleWaitZeroHasClearMessage() {
        registry.reserve(7L, "worker", "role", "task", 1, "main");

        ToolResult result = sendMessageTool.execute(
                Map.of("name", "worker", "message", "hi", "wait_seconds", 0),
                context(0, "main"));

        assertThat(result.isError()).isTrue();
        assertThat(result.output()).contains("still running")
                .contains("another instance / without a local wait handle");
        verify(engine, never()).execute(anyLong(), any(), any(), any(), any(), any(),
                anyInt(), any(), any());
    }

    @Test
    void sendMessagePollInterruptionIsReported() {
        registry.reserve(7L, "worker", "role", "task", 1, "main");
        SendMessageTool interruptedTool = new SendMessageTool(engineProvider, sessionManager,
                registry, millis -> {
                    throw new InterruptedException("stop polling");
                }, 1L);

        ToolResult result = interruptedTool.execute(
                Map.of("name", "worker", "message", "hi", "wait_seconds", 5),
                context(0, "main"));

        assertThat(result.isError()).isTrue();
        assertThat(result.output()).contains("Interrupted");
        assertThat(Thread.currentThread().isInterrupted()).isTrue();
        Thread.interrupted();
    }

    @Test
    void sendMessageUnknownNameFails() {
        ToolResult result = sendMessageTool.execute(
                Map.of("name", "nobody", "message", "hi"), context(0, "main"));
        assertThat(result.isError()).isTrue();
        assertThat(result.output()).contains("No sub-agent named 'nobody'");
    }

    // ------------------------------------------------------------ TaskStopTool

    @Test
    void taskStopCancelsLocalFutureAndMarksSharedStopped() {
        SubagentRegistry.SubagentState state = registry.reserve(7L, "worker", "role",
                "task", 1, "main");
        CompletableFuture<Object> future = new CompletableFuture<>();
        registry.attachFuture(state, future);

        ToolResult result = taskStopTool.execute(Map.of("name", "worker"), context(0, "main"));

        assertThat(result.isError()).isFalse();
        assertThat(result.output()).contains("stopped");
        assertThat(future.isCancelled()).isTrue();
        assertThat(registry.get(7L, "worker").orElseThrow().status())
                .isEqualTo(SubagentRegistry.Status.STOPPED);
    }

    @Test
    void taskStopRemoteStateWithoutLocalFutureMarksStopped() {
        registry.reserve(7L, "remote-worker", "role", "task", 1, "main");

        ToolResult result = taskStopTool.execute(Map.of("name", "remote-worker"),
                context(0, "main"));

        assertThat(result.isError()).isFalse();
        assertThat(registry.get(7L, "remote-worker").orElseThrow().status())
                .isEqualTo(SubagentRegistry.Status.STOPPED);
    }

    @Test
    void taskStopOnTerminalOrUnknownAgentIsHandled() {
        SubagentRegistry.SubagentState state = registry.reserve(7L, "worker", "role",
                "task", 1, "main");
        registry.markCompleted(state, "done");

        ToolResult done = taskStopTool.execute(Map.of("name", "worker"), context(0, "main"));
        assertThat(done.isError()).isFalse();
        assertThat(done.output()).contains("not running").contains("COMPLETED");

        ToolResult missing = taskStopTool.execute(Map.of("name", "nobody"), context(0, "main"));
        assertThat(missing.isError()).isTrue();
        assertThat(missing.output()).contains("No sub-agent named 'nobody'");
    }

    // ------------------------------------------------------- future helper contract

    @Test
    void sendMessageLocalFutureTimeoutReturnsClearMessage() throws Exception {
        SubagentRegistry.SubagentState state = registry.reserve(7L, "worker", "role",
                "task", 1, "main");
        registry.bindSession(state, "sess-1");
        registry.attachFuture(state, new Future<>() {
            @Override public boolean cancel(boolean b) { return false; }
            @Override public boolean isCancelled() { return false; }
            @Override public boolean isDone() { return false; }
            @Override public Object get(long timeout, TimeUnit unit) throws TimeoutException {
                throw new TimeoutException();
            }
            @Override public Object get() throws InterruptedException, ExecutionException {
                throw new InterruptedException();
            }
        });

        ToolResult result = sendMessageTool.execute(
                Map.of("name", "worker", "message", "hi", "wait_seconds", 1),
                context(0, "main"));

        assertThat(result.isError()).isTrue();
        assertThat(result.output()).contains("still running after 1s");
    }
}
