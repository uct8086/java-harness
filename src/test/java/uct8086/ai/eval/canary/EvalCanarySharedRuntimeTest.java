package uct8086.ai.eval.canary;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.core.lock.RedisLockService;
import uct8086.ai.eval.EvalTestSupport;
import uct8086.ai.eval.api.EvalApiModels.RunSummary;
import uct8086.ai.eval.api.EvalCanaryModels.CanaryStatus;
import uct8086.ai.eval.api.EvalCanaryModels.CanaryTriggerResult;
import uct8086.ai.eval.dsl.SuiteRegistry;
import uct8086.ai.eval.model.EvalError;
import uct8086.ai.eval.model.EvalRunRequest;
import uct8086.ai.eval.persistence.EvalCanaryEventEntity;
import uct8086.ai.eval.service.EvalAccessService;
import uct8086.ai.eval.service.EvalCanaryEventService;
import uct8086.ai.eval.service.EvalRunService;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** P2-A: canary current-run state is shared across instances via CanaryRuntimeStore. */
class EvalCanarySharedRuntimeTest {

    private static final Instant FIXED_NOW = Instant.parse("2026-01-02T03:04:05Z");

    private HarnessProperties properties;
    private EvalRunService runService;
    private SuiteRegistry suiteRegistry;
    private EvalAccessService accessService;
    private EvalCanaryEventService eventService;
    private EvalAlertNotifier notifier;
    private ObjectMapper mapper;
    private RedisLockService sharedLock;
    private CanaryRuntimeStore sharedRuntime;
    private List<EvalCanaryEventEntity> savedEvents;
    private AtomicInteger eventIds;

    @BeforeEach
    void setUp() {
        properties = new HarnessProperties();
        HarnessProperties.Eval.Canary canary = properties.getEval().getCanary();
        canary.setEnabled(true);
        canary.setSuiteId("smoke-compliance");
        canary.setEpochs(1);
        canary.setNamePrefix("[CANARY]");
        canary.setPollIntervalMs(1000L);
        canary.setTimeoutMs(5000L);
        canary.setAlertOnGateFail(true);
        canary.setAlertOnRegression(true);
        canary.setAlertOnRunError(true);
        canary.setAlertCooldownSeconds(0L);

        runService = mock(EvalRunService.class);
        suiteRegistry = mock(SuiteRegistry.class);
        accessService = mock(EvalAccessService.class);
        eventService = mock(EvalCanaryEventService.class);
        notifier = mock(EvalAlertNotifier.class);
        mapper = EvalTestSupport.mapper();
        sharedLock = new RedisLockService((org.springframework.data.redis.core.StringRedisTemplate) null);
        sharedRuntime = new CanaryRuntimeStore(
                (org.springframework.data.redis.core.StringRedisTemplate) null, mapper);
        savedEvents = new ArrayList<>();
        eventIds = new AtomicInteger();

        when(suiteRegistry.find(anyString())).thenAnswer(inv -> {
            String id = inv.getArgument(0);
            return "smoke-compliance".equals(id)
                    ? Optional.of(CanaryTestSupport.suite(id)) : Optional.empty();
        });
        when(accessService.resolveEvalUserId(null)).thenReturn(42L);
        when(runService.listRuns(200, 0)).thenReturn(List.of());
        when(notifier.send(any(CanaryAlertPayload.class))).thenReturn(AlertSendResult.sent());
        when(eventService.save(any(EvalCanaryEventEntity.class))).thenAnswer(inv -> {
            EvalCanaryEventEntity e = inv.getArgument(0);
            if (e.getId() == null) {
                e.setId((long) eventIds.incrementAndGet());
            }
            savedEvents.add(e);
            return e;
        });
        when(eventService.latest()).thenReturn(Optional.empty());
        when(eventService.listRecent(anyInt())).thenReturn(List.of());
        when(eventService.findCooldownAnchor(anyString())).thenReturn(Optional.empty());
    }

    private EvalCanaryService instance(List<Runnable> tasks, String sharedLockTokenUnused) {
        Clock clock = Clock.fixed(FIXED_NOW, ZoneId.of("UTC"));
        Executor capturing = tasks::add;
        return new EvalCanaryService(properties, runService, suiteRegistry, accessService, eventService,
                notifier, mapper, sharedLock, sharedRuntime, clock, capturing,
                millis -> { });
    }

    private RunSummary runningSummary(String runId) {
        return CanaryTestSupport.summary(runId, "smoke-compliance",
                "[CANARY] smoke-compliance 2026-01-02T03:04:05Z", "RUNNING",
                null, null, null, null);
    }

    @Test
    void runningStateIsVisibleAcrossInstancesAndClearedByOwnerAfterMonitor() {
        List<Runnable> tasksA = new ArrayList<>();
        EvalCanaryService instanceA = instance(tasksA, "a");
        EvalCanaryService instanceB = instance(new ArrayList<>(), "b");
        when(runService.startRun(any(EvalRunRequest.class), eq(42L)))
                .thenReturn(runningSummary("run-1"));
        when(runService.getRunDetail("run-1", null))
                .thenReturn(CanaryTestSupport.passDetail("run-1"));

        CanaryTriggerResult result = instanceA.trigger("MANUAL", 7L);
        assertThat(result.accepted()).isTrue();

        CanaryStatus statusA = instanceA.status();
        CanaryStatus statusB = instanceB.status();
        for (CanaryStatus status : List.of(statusA, statusB)) {
            assertThat(status.running()).isTrue();
            assertThat(status.currentRunId()).isEqualTo("run-1");
            assertThat(status.currentRunStatus()).isEqualTo("RUNNING");
            assertThat(status.currentTrigger()).isEqualTo("MANUAL");
            assertThat(status.currentRunStartedAt()).isEqualTo(FIXED_NOW);
            assertThat(status.currentOwnerInstance()).isNotBlank();
        }
        assertThat(statusA.currentOwnerInstance()).isEqualTo(statusB.currentOwnerInstance());
        // Cross-instance manual concurrency still conflicts (distributed lock + local guard).
        assertThatThrownBy(() -> instanceB.trigger("MANUAL", 7L))
                .isInstanceOf(EvalError.Conflict.class);
        verify(runService, times(1)).startRun(any(), eq(42L));

        assertThat(tasksA).hasSize(1);
        tasksA.remove(0).run();

        assertThat(instanceA.status().running()).isFalse();
        assertThat(instanceA.status().currentRunId()).isNull();
        assertThat(instanceB.status().running()).isFalse();
        assertThat(instanceB.status().currentRunId()).isNull();
        assertThat(sharedRuntime.read()).isEmpty();
        assertThat(savedEvents).hasSize(1);
    }

    @Test
    void statusReadsSharedStateWrittenByAnotherReplica() {
        EvalCanaryService observer = instance(new ArrayList<>(), "observer");
        sharedRuntime.set(new CanaryRuntimeState("run-remote", FIXED_NOW, "SCHEDULE",
                "remote-instance:token", "remote-instance", "RUNNING"), Duration.ofSeconds(60));

        CanaryStatus status = observer.status();

        assertThat(status.running()).isTrue();
        assertThat(status.currentRunId()).isEqualTo("run-remote");
        assertThat(status.currentTrigger()).isEqualTo("SCHEDULE");
        assertThat(status.currentOwnerInstance()).isEqualTo("remote-instance");
        assertThat(status.currentRunStatus()).isEqualTo("RUNNING");
        assertThat(status.currentRunStartedAt()).isEqualTo(FIXED_NOW);
        // Observer must not clear another instance's shared state.
        assertThat(sharedRuntime.clear("observer:wrong-owner")).isFalse();
        assertThat(sharedRuntime.read()).isPresent();
    }

    @Test
    void timeoutCancellationClearsSharedRuntimeState() {
        List<Runnable> tasks = new ArrayList<>();
        MutableClock clock = new MutableClock(FIXED_NOW, ZoneId.of("UTC"));
        Executor capturing = tasks::add;
        EvalCanaryService timeoutService = new EvalCanaryService(properties, runService, suiteRegistry,
                accessService, eventService, notifier, mapper, sharedLock, sharedRuntime, clock,
                capturing, millis -> clock.advance(Duration.ofMillis(millis)));
        when(runService.startRun(any(EvalRunRequest.class), eq(42L)))
                .thenReturn(runningSummary("run-timeout"));
        when(runService.getRunDetail("run-timeout", null))
                .thenReturn(CanaryTestSupport.statusDetail("run-timeout", "RUNNING"));
        when(runService.cancelRun(eq("run-timeout"), anyString(),
                isNull())).thenReturn(CanaryTestSupport.summary("run-timeout", "smoke-compliance",
                "[CANARY] run", "CANCELLED", null, null, null, null));

        timeoutService.trigger("SCHEDULE", null);
        assertThat(sharedRuntime.read()).isPresent();
        tasks.remove(0).run();

        ArgumentCaptor<String> reasonCaptor = ArgumentCaptor.forClass(String.class);
        verify(runService).cancelRun(eq("run-timeout"), reasonCaptor.capture(), isNull());
        assertThat(reasonCaptor.getValue()).contains("canary timeout");
        assertThat(timeoutService.status().running()).isFalse();
        assertThat(timeoutService.status().currentRunId()).isNull();
        assertThat(sharedRuntime.read()).isEmpty();
    }

    private static final class MutableClock extends Clock {
        private Instant current;
        private final ZoneId zone;

        private MutableClock(Instant start, ZoneId zone) {
            this.current = start;
            this.zone = zone;
        }

        void advance(Duration duration) {
            current = current.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return zone;
        }

        @Override
        public Clock withZone(ZoneId newZone) {
            return new MutableClock(current, newZone);
        }

        @Override
        public Instant instant() {
            return current;
        }
    }
}
