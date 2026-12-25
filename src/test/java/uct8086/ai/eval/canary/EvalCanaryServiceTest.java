package uct8086.ai.eval.canary;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.core.lock.RedisLockService;
import uct8086.ai.eval.EvalTestSupport;
import uct8086.ai.eval.api.EvalApiModels.RunDetail;
import uct8086.ai.eval.api.EvalApiModels.RunSummary;
import uct8086.ai.eval.api.EvalCanaryModels.CanaryEventView;
import uct8086.ai.eval.api.EvalCanaryModels.CanaryStatus;
import uct8086.ai.eval.api.EvalCanaryModels.CanaryTriggerResult;
import uct8086.ai.eval.dsl.SuiteRegistry;
import uct8086.ai.eval.model.BaselineComparison;
import uct8086.ai.eval.model.EvalError;
import uct8086.ai.eval.model.EvalRunRequest;
import uct8086.ai.eval.persistence.EvalCanaryEventEntity;
import uct8086.ai.eval.service.EvalAccessService;
import uct8086.ai.eval.service.EvalCanaryEventService;
import uct8086.ai.eval.service.EvalRunService;
import uct8086.ai.metrics.HarnessObservabilityMetrics;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.data.redis.core.StringRedisTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class EvalCanaryServiceTest {

    private static final Instant FIXED_NOW = Instant.parse("2026-01-02T03:04:05Z");
    private static final ZoneId TEST_ZONE = ZoneId.of("UTC");

    private HarnessProperties properties;
    private EvalRunService runService;
    private SuiteRegistry suiteRegistry;
    private EvalAccessService accessService;
    private EvalCanaryEventService eventService;
    private EvalAlertNotifier notifier;
    private ObjectMapper mapper;
    private MutableClock clock;
    private List<EvalCanaryEventEntity> savedEvents;
    private AtomicInteger eventIds;
    private EvalCanaryService service;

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
        canary.setAlertWebhookUrl("https://hooks.example.test/eval");
        canary.setAlertFormat("json");
        canary.setAlertOnGateFail(true);
        canary.setAlertOnRegression(true);
        canary.setAlertOnRunError(true);
        canary.setAlertCooldownSeconds(1800L);
        canary.setDashboardUrl("https://eval.example.test");

        runService = mock(EvalRunService.class);
        suiteRegistry = mock(SuiteRegistry.class);
        accessService = mock(EvalAccessService.class);
        eventService = mock(EvalCanaryEventService.class);
        notifier = mock(EvalAlertNotifier.class);
        mapper = EvalTestSupport.mapper();
        clock = new MutableClock(FIXED_NOW, TEST_ZONE);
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
        when(eventService.findCooldownAnchor(anyString())).thenAnswer(inv -> {
            String suiteId = inv.getArgument(0);
            EvalCanaryEventEntity best = null;
            for (EvalCanaryEventEntity e : savedEvents) {
                if (!Objects.equals(suiteId, e.getSuiteId())) {
                    continue;
                }
                if (!Boolean.TRUE.equals(e.getAlertTriggered())) {
                    continue;
                }
                if (!AlertSendResult.SENT.equals(e.getWebhookStatus())
                        && !AlertSendResult.FAILED.equals(e.getWebhookStatus())) {
                    continue;
                }
                if (best == null || compareDesc(e, best) < 0) {
                    best = e;
                }
            }
            return Optional.ofNullable(best);
        });
        when(eventService.latest()).thenAnswer(inv -> savedEvents.isEmpty()
                ? Optional.empty() : Optional.of(savedEvents.get(savedEvents.size() - 1)));
        when(eventService.listRecent(anyInt())).thenAnswer(inv -> {
            int limit = inv.getArgument(0);
            List<EvalCanaryEventEntity> sorted = new ArrayList<>(savedEvents);
            sorted.sort(EvalCanaryServiceTest::compareDesc);
            return sorted.stream().limit(limit).toList();
        });

        service = new EvalCanaryService(properties, runService, suiteRegistry, accessService,
                eventService, notifier, mapper, clock, Runnable::run,
                millis -> clock.advance(Duration.ofMillis(millis)));
    }

    private static int compareDesc(EvalCanaryEventEntity a, EvalCanaryEventEntity b) {
        Comparator<LocalDateTime> cmp = Comparator.nullsLast(Comparator.naturalOrder());
        int c = cmp.compare(b.getCreatedAt(), a.getCreatedAt());
        if (c != 0) {
            return c;
        }
        long aid = a.getId() == null ? 0L : a.getId();
        long bid = b.getId() == null ? 0L : b.getId();
        return Long.compare(bid, aid);
    }

    private RunSummary runningSummary(String runId) {
        return CanaryTestSupport.summary(runId, "smoke-compliance",
                "[CANARY] smoke-compliance 2026-01-02T03:04:05Z", "RUNNING",
                null, null, null, null);
    }

    private void stubSingleRun(String runId, RunDetail detail) {
        stubSingleRun(runId, null, detail);
    }

    private void stubSingleRun(String runId, String baselineRunId, RunDetail detail) {
        when(runService.startRun(any(EvalRunRequest.class), eq(42L)))
                .thenReturn(runningSummary(runId));
        when(runService.getRunDetail(runId, baselineRunId)).thenReturn(detail);
    }

    private CanaryAlertPayload capturePayload() {
        ArgumentCaptor<CanaryAlertPayload> captor = ArgumentCaptor.forClass(CanaryAlertPayload.class);
        verify(notifier).send(captor.capture());
        return captor.getValue();
    }

    // ========== scheduled tick ==========

    @Test
    void scheduledTickDoesNothingWhenDisabled() {
        properties.getEval().getCanary().setEnabled(false);

        service.scheduledTick();

        verify(runService, never()).startRun(any(), any());
        verify(runService, never()).listRuns(anyInt(), anyInt());
        verify(eventService, never()).save(any());
        assertThat(service.status().running()).isFalse();
    }

    @Test
    void canaryOutcomeMetricsRecordPassFailErrorAndLocked() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        HarnessObservabilityMetrics metrics = new HarnessObservabilityMetrics(registry);
        service.setObservabilityMetrics(metrics);

        // validation error
        properties.getEval().getCanary().setSuiteId("missing-suite");
        when(suiteRegistry.find("missing-suite")).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.trigger("MANUAL", 7L))
                .isInstanceOf(EvalError.Validation.class);
        assertThat(registry.get("uct8086.eval.canary.runs")
                .tag("outcome", "error").counter().count()).isEqualTo(1.0);

        // passed
        properties.getEval().getCanary().setSuiteId("smoke-compliance");
        stubSingleRun("run-pass", CanaryTestSupport.passDetail("run-pass"));
        service.scheduledTick();
        assertThat(registry.get("uct8086.eval.canary.runs")
                .tag("outcome", "passed").counter().count()).isEqualTo(1.0);

        // failed (gate failure)
        stubSingleRun("run-fail", CanaryTestSupport.gateFailDetail("run-fail", "min_coverage"));
        service.scheduledTick();
        assertThat(registry.get("uct8086.eval.canary.runs")
                .tag("outcome", "failed").counter().count()).isEqualTo(1.0);

        // locked: another canary is still being monitored (non-executing executor)
        EvalCanaryService busy = new EvalCanaryService(properties, runService, suiteRegistry,
                accessService, eventService, notifier, mapper, clock, runnable -> { },
                millis -> { });
        busy.setObservabilityMetrics(metrics);
        stubSingleRun("run-busy", CanaryTestSupport.passDetail("run-busy"));
        assertThat(busy.trigger("MANUAL", 7L).accepted()).isTrue();
        assertThatThrownBy(() -> busy.trigger("MANUAL", 7L))
                .isInstanceOf(EvalError.Conflict.class);
        assertThat(registry.get("uct8086.eval.canary.runs")
                .tag("outcome", "locked").counter().count()).isEqualTo(1.0);
    }

    @Test
    void scheduledTickStartsRunAndRecordsNotNeededEventOnPass() {
        stubSingleRun("run-1", CanaryTestSupport.passDetail("run-1"));

        service.scheduledTick();

        ArgumentCaptor<EvalRunRequest> requestCaptor = ArgumentCaptor.forClass(EvalRunRequest.class);
        verify(runService).startRun(requestCaptor.capture(), eq(42L));
        EvalRunRequest request = requestCaptor.getValue();
        assertThat(request.suiteId()).isEqualTo("smoke-compliance");
        assertThat(request.epochs()).isEqualTo(1);
        assertThat(request.name()).startsWith("[CANARY] smoke-compliance ").contains("2026-01-02T03:04:05Z");
        assertThat(request.note()).isEqualTo("scheduled synthetic canary");
        assertThat(request.baselineRunId()).isNull();
        assertThat(request.caseIds()).isEmpty();

        verify(notifier, never()).send(any());
        assertThat(savedEvents).hasSize(1);
        EvalCanaryEventEntity event = savedEvents.get(0);
        assertThat(event.getRunId()).isEqualTo("run-1");
        assertThat(event.getSuiteId()).isEqualTo("smoke-compliance");
        assertThat(event.getTriggeredBy()).isEqualTo("SCHEDULE");
        assertThat(event.getAlertTriggered()).isFalse();
        assertThat(event.getAlertReasonsJson()).isNull();
        assertThat(event.getWebhookStatus()).isEqualTo("NOT_NEEDED");
        assertThat(event.getWebhookError()).isNull();
        assertThat(event.getPassAt1()).isEqualTo(0.92);
        assertThat(event.getGatePassed()).isTrue();
        assertThat(event.getCreatedAt()).isEqualTo(LocalDateTime.ofInstant(FIXED_NOW, TEST_ZONE));
        assertThat(service.status().running()).isFalse();
        assertThat(service.status().currentRunId()).isNull();
    }

    // ========== alert reasons / payloads ==========

    @Test
    void gateFailureSendsAlertAndRecordsSentEvent() {
        stubSingleRun("run-1", CanaryTestSupport.gateFailDetail("run-1", "min_coverage: 0.5 < 1.0"));

        CanaryTriggerResult result = service.trigger("MANUAL", 7L);

        assertThat(result.accepted()).isTrue();
        assertThat(result.run().id()).isEqualTo("run-1");
        CanaryAlertPayload payload = capturePayload();
        assertThat(payload.suiteId()).isEqualTo("smoke-compliance");
        assertThat(payload.runId()).isEqualTo("run-1");
        assertThat(payload.triggeredBy()).isEqualTo("MANUAL");
        assertThat(payload.gatePassed()).isFalse();
        assertThat(payload.passAt1()).isEqualTo(0.4);
        assertThat(payload.passAtK()).isEqualTo(0.4);
        assertThat(payload.passAtHatK()).isEqualTo(0.3);
        assertThat(payload.coverage()).isEqualTo(0.5);
        assertThat(payload.safetyViolations()).isEqualTo(1);
        assertThat(payload.alertReasons()).containsExactly("min_coverage: 0.5 < 1.0");
        assertThat(payload.timestamp()).isEqualTo("2026-01-02T03:04:05Z");
        assertThat(payload.dashboardUrl()).isEqualTo("https://eval.example.test/#/eval?run=run-1");

        assertThat(savedEvents).hasSize(1);
        EvalCanaryEventEntity event = savedEvents.get(0);
        assertThat(event.getTriggeredBy()).isEqualTo("MANUAL");
        assertThat(event.getAlertTriggered()).isTrue();
        assertThat(event.getAlertReasonsJson()).isEqualTo("[\"min_coverage: 0.5 < 1.0\"]");
        assertThat(event.getWebhookStatus()).isEqualTo("SENT");
        assertThat(event.getWebhookError()).isNull();
        assertThat(event.getPassAt1()).isEqualTo(0.4);
        assertThat(event.getGatePassed()).isFalse();
    }

    @Test
    void baselineRegressionAlertsWhenCompatible() {
        when(runService.listRuns(200, 0)).thenReturn(List.of(
                CanaryTestSupport.summary("base-1", "smoke-compliance", "nightly normal",
                        "COMPLETED", true, 0.95, 1.0, null)));
        RunSummary run = CanaryTestSupport.summary("run-1", "smoke-compliance",
                "[CANARY] run", "COMPLETED", true, 0.9, 1.0, "base-1");
        var metrics = CanaryTestSupport.metrics(0.9, 0.8, 0.7, 1.0, 0);
        BaselineComparison cmp = CanaryTestSupport.comparison("base-1", true, true,
                "pass@1 dropped 0.10");
        RunDetail detail = new RunDetail(run, null, metrics, metrics.slices(),
                CanaryTestSupport.gate(true), cmp);
        stubSingleRun("run-1", "base-1", detail);

        service.trigger("MANUAL", 7L);

        CanaryAlertPayload payload = capturePayload();
        assertThat(payload.baselineRunId()).isEqualTo("base-1");
        assertThat(payload.baselineRegression()).isTrue();
        assertThat(payload.alertReasons()).containsExactly("pass@1 dropped 0.10");
        assertThat(savedEvents.get(0).getWebhookStatus()).isEqualTo("SENT");
    }

    @Test
    void incompatibleRegressionDoesNotAlert() {
        when(runService.listRuns(200, 0)).thenReturn(List.of(
                CanaryTestSupport.summary("base-1", "smoke-compliance", "nightly normal",
                        "COMPLETED", true, 0.95, 1.0, null)));
        RunSummary run = CanaryTestSupport.summary("run-1", "smoke-compliance",
                "[CANARY] run", "COMPLETED", true, 0.9, 1.0, "base-1");
        var metrics = CanaryTestSupport.metrics(0.9, 0.8, 0.7, 1.0, 0);
        BaselineComparison cmp = CanaryTestSupport.comparison("base-1", false, true,
                "pass@1 dropped 0.10");
        RunDetail detail = new RunDetail(run, null, metrics, metrics.slices(),
                CanaryTestSupport.gate(true), cmp);
        stubSingleRun("run-1", "base-1", detail);

        service.trigger("MANUAL", 7L);

        verify(notifier, never()).send(any());
        assertThat(savedEvents.get(0).getAlertTriggered()).isFalse();
        assertThat(savedEvents.get(0).getWebhookStatus()).isEqualTo("NOT_NEEDED");
    }

    @Test
    void regressionAlertCanBeDisabled() {
        properties.getEval().getCanary().setAlertOnRegression(false);
        when(runService.listRuns(200, 0)).thenReturn(List.of(
                CanaryTestSupport.summary("base-1", "smoke-compliance", "nightly normal",
                        "COMPLETED", true, 0.95, 1.0, null)));
        RunSummary run = CanaryTestSupport.summary("run-1", "smoke-compliance",
                "[CANARY] run", "COMPLETED", true, 0.9, 1.0, "base-1");
        var metrics = CanaryTestSupport.metrics(0.9, 0.8, 0.7, 1.0, 0);
        BaselineComparison cmp = CanaryTestSupport.comparison("base-1", true, true,
                "pass@1 dropped 0.10");
        RunDetail detail = new RunDetail(run, null, metrics, metrics.slices(),
                CanaryTestSupport.gate(true), cmp);
        stubSingleRun("run-1", "base-1", detail);

        service.trigger("MANUAL", 7L);

        verify(notifier, never()).send(any());
        assertThat(savedEvents.get(0).getAlertTriggered()).isFalse();
    }

    @Test
    void noSelectedBaselineIgnoresAutoBaselineComparison() {
        // listRuns has no eligible normal baseline -> selected baseline is null; even if
        // the run detail carries an auto-baseline regression, the canary must not alert.
        RunSummary run = CanaryTestSupport.summary("run-1", "smoke-compliance",
                "[CANARY] run", "COMPLETED", true, 0.9, 1.0, "prior-canary");
        var metrics = CanaryTestSupport.metrics(0.9, 0.8, 0.7, 1.0, 0);
        BaselineComparison cmp = CanaryTestSupport.comparison("prior-canary", true, true,
                "pass@1 dropped 0.10");
        RunDetail detail = new RunDetail(run, null, metrics, metrics.slices(),
                CanaryTestSupport.gate(true), cmp);
        stubSingleRun("run-1", detail);

        service.trigger("MANUAL", 7L);

        verify(notifier, never()).send(any());
        assertThat(savedEvents.get(0).getAlertTriggered()).isFalse();
        assertThat(savedEvents.get(0).getWebhookStatus()).isEqualTo("NOT_NEEDED");
    }

    @Test
    void runFailedAndCancelledAlert() {
        stubSingleRun("run-1", CanaryTestSupport.statusDetail("run-1", "FAILED"));

        service.trigger("SCHEDULE", null);

        assertThat(capturePayload().alertReasons()).containsExactly("run_FAILED");
        assertThat(savedEvents.get(0).getWebhookStatus()).isEqualTo("SENT");
    }

    @Test
    void runCancelledAlertsAndRunErrorFlagCanDisableIt() {
        properties.getEval().getCanary().setAlertOnRunError(false);
        stubSingleRun("run-1", CanaryTestSupport.statusDetail("run-1", "CANCELLED"));

        service.trigger("SCHEDULE", null);

        verify(notifier, never()).send(any());
        assertThat(savedEvents.get(0).getAlertTriggered()).isFalse();

        properties.getEval().getCanary().setAlertOnRunError(true);
        savedEvents.clear();
        eventIds.set(0);
        service.trigger("SCHEDULE", null);
        assertThat(savedEvents.get(0).getAlertReasonsJson()).contains("run_CANCELLED");
    }

    @Test
    void timeoutRecordsOriginalStatusInReasonAndAlerts() {
        stubSingleRun("run-1", CanaryTestSupport.statusDetail("run-1", "RUNNING"));

        service.trigger("SCHEDULE", null);

        CanaryAlertPayload payload = capturePayload();
        assertThat(payload.alertReasons()).containsExactly("canary_timeout");
        assertThat(payload.gatePassed()).isNull();
        assertThat(payload.passAt1()).isNull();
        assertThat(savedEvents).hasSize(1);
        EvalCanaryEventEntity event = savedEvents.get(0);
        assertThat(event.getWebhookStatus()).isEqualTo("SENT");
        assertThat(event.getAlertReasonsJson()).isEqualTo("[\"canary_timeout\"]");
        assertThat(event.getPassAt1()).isNull();
        assertThat(event.getGatePassed()).isNull();
        // timeout 5000 / poll 1000 => 6 polls (first + 5 sleeps)
        verify(runService, times(6)).getRunDetail("run-1", null);
        assertThat(service.status().running()).isFalse();
    }

    // ========== P1 phase A: distributed lock / timeout cancellation ==========

    @Test
    void distributedLockAllowsOnlyOneInstanceToTriggerCanary() {
        RedisLockService sharedLock = new RedisLockService((StringRedisTemplate) null);
        List<Runnable> tasksA = new ArrayList<>();
        List<Runnable> tasksB = new ArrayList<>();
        EvalCanaryService instanceA = new EvalCanaryService(properties, runService,
                suiteRegistry, accessService, eventService, notifier, mapper, sharedLock,
                clock, tasksA::add, millis -> clock.advance(Duration.ofMillis(millis)));
        EvalCanaryService instanceB = new EvalCanaryService(properties, runService,
                suiteRegistry, accessService, eventService, notifier, mapper, sharedLock,
                clock, tasksB::add, millis -> clock.advance(Duration.ofMillis(millis)));
        when(runService.startRun(any(EvalRunRequest.class), eq(42L)))
                .thenReturn(runningSummary("run-1"), runningSummary("run-2"));
        when(runService.getRunDetail("run-1", null))
                .thenReturn(CanaryTestSupport.passDetail("run-1"));
        when(runService.getRunDetail("run-2", null))
                .thenReturn(CanaryTestSupport.passDetail("run-2"));

        CanaryTriggerResult first = instanceA.trigger("MANUAL", 7L);
        assertThat(first.accepted()).isTrue();
        assertThat(sharedLock.isLocked(EvalCanaryService.LOCK_KEY)).isTrue();
        assertThat(instanceA.status().running()).isTrue();
        // Another instance observes the shared lock: 409 conflict, no second run.
        assertThat(instanceB.status().running()).isTrue();
        assertThatThrownBy(() -> instanceB.trigger("MANUAL", 7L))
                .isInstanceOf(EvalError.Conflict.class)
                .hasMessageContaining("Canary");
        verify(runService, times(1)).startRun(any(), eq(42L));
        assertThat(tasksA).hasSize(1);
        assertThat(tasksB).isEmpty();

        tasksA.remove(0).run();
        assertThat(sharedLock.isLocked(EvalCanaryService.LOCK_KEY)).isFalse();
        assertThat(instanceA.status().running()).isFalse();

        CanaryTriggerResult second = instanceB.trigger("SCHEDULE", null);
        assertThat(second.accepted()).isTrue();
        tasksB.remove(0).run();
        verify(runService, times(2)).startRun(any(), eq(42L));
        assertThat(savedEvents).hasSize(2);
    }

    @Test
    void timeoutCancelsRunIdempotentlyAndRecordsTimeoutAndCancelledReasons() {
        RedisLockService sharedLock = new RedisLockService((StringRedisTemplate) null);
        EvalCanaryService lockedService = new EvalCanaryService(properties, runService,
                suiteRegistry, accessService, eventService, notifier, mapper, sharedLock,
                clock, Runnable::run, millis -> clock.advance(Duration.ofMillis(millis)));
        RunDetail running = CanaryTestSupport.statusDetail("run-1", "RUNNING");
        RunDetail cancelled = CanaryTestSupport.statusDetail("run-1", "CANCELLED");
        when(runService.startRun(any(EvalRunRequest.class), eq(42L)))
                .thenReturn(runningSummary("run-1"));
        AtomicInteger detailCalls = new AtomicInteger();
        when(runService.getRunDetail("run-1", null)).thenAnswer(inv ->
                detailCalls.getAndIncrement() < 6 ? running : cancelled);
        when(runService.cancelRun(eq("run-1"), anyString(), isNull()))
                .thenReturn(CanaryTestSupport.summary("run-1", "smoke-compliance",
                        "[CANARY] run", "CANCELLED", null, null, null, null));

        CanaryTriggerResult result = lockedService.trigger("MANUAL", 7L);

        assertThat(result.accepted()).isTrue();
        ArgumentCaptor<String> reasonCaptor = ArgumentCaptor.forClass(String.class);
        verify(runService).cancelRun(eq("run-1"), reasonCaptor.capture(), isNull());
        assertThat(reasonCaptor.getValue()).contains("timeout");
        assertThat(savedEvents).hasSize(1);
        EvalCanaryEventEntity event = savedEvents.get(0);
        assertThat(event.getAlertTriggered()).isTrue();
        assertThat(event.getAlertReasonsJson()).contains("canary_timeout")
                .contains("run_CANCELLED");
        assertThat(sharedLock.isLocked(EvalCanaryService.LOCK_KEY)).isFalse();
        assertThat(lockedService.status().running()).isFalse();
    }

    @Test
    void timeoutCancelExceptionIsContainedAndLockIsReleased() {
        RedisLockService sharedLock = new RedisLockService((StringRedisTemplate) null);
        EvalCanaryService lockedService = new EvalCanaryService(properties, runService,
                suiteRegistry, accessService, eventService, notifier, mapper, sharedLock,
                clock, Runnable::run, millis -> clock.advance(Duration.ofMillis(millis)));
        stubSingleRun("run-1", CanaryTestSupport.statusDetail("run-1", "RUNNING"));
        when(runService.cancelRun(eq("run-1"), anyString(), isNull()))
                .thenThrow(new RuntimeException("cancel db down"));

        CanaryTriggerResult result = lockedService.trigger("SCHEDULE", null);

        assertThat(result.accepted()).isTrue();
        assertThat(savedEvents).hasSize(1);
        EvalCanaryEventEntity event = savedEvents.get(0);
        assertThat(event.getAlertReasonsJson()).isEqualTo("[\"canary_timeout\"]");
        assertThat(event.getWebhookStatus()).isEqualTo("SENT");
        assertThat(sharedLock.isLocked(EvalCanaryService.LOCK_KEY)).isFalse();
        assertThat(lockedService.status().running()).isFalse();
        assertThat(lockedService.status().currentRunId()).isNull();
    }

    @Test
    void lockIsReleasedWhenValidationFails() {
        RedisLockService sharedLock = new RedisLockService((StringRedisTemplate) null);
        EvalCanaryService lockedService = new EvalCanaryService(properties, runService,
                suiteRegistry, accessService, eventService, notifier, mapper, sharedLock,
                clock, Runnable::run, millis -> clock.advance(Duration.ofMillis(millis)));
        when(accessService.resolveEvalUserId(null)).thenReturn(null);

        assertThatThrownBy(() -> lockedService.trigger("MANUAL", 7L))
                .isInstanceOf(EvalError.Validation.class);

        assertThat(sharedLock.isLocked(EvalCanaryService.LOCK_KEY)).isFalse();
        assertThat(lockedService.status().running()).isFalse();
        // A subsequent valid trigger can acquire the lock again.
        when(accessService.resolveEvalUserId(null)).thenReturn(42L);
        stubSingleRun("run-1", CanaryTestSupport.passDetail("run-1"));
        assertThat(lockedService.trigger("MANUAL", 7L).accepted()).isTrue();
    }

    // ========== cooldown ==========

    @Test
    void cooldownSuppressesRepeatedWebhookThenResumesAfterWindow() {
        when(runService.startRun(any(EvalRunRequest.class), eq(42L)))
                .thenReturn(runningSummary("run-1"), runningSummary("run-2"), runningSummary("run-3"));
        when(runService.getRunDetail("run-1", null))
                .thenReturn(CanaryTestSupport.gateFailDetail("run-1", "min_coverage"));
        when(runService.getRunDetail("run-2", null))
                .thenReturn(CanaryTestSupport.gateFailDetail("run-2", "min_coverage"));
        when(runService.getRunDetail("run-3", null))
                .thenReturn(CanaryTestSupport.gateFailDetail("run-3", "min_coverage"));

        service.trigger("MANUAL", 7L);
        clock.advance(Duration.ofSeconds(10));
        service.trigger("MANUAL", 7L);
        clock.advance(Duration.ofSeconds(1800));
        service.trigger("MANUAL", 7L);

        verify(notifier, times(2)).send(any(CanaryAlertPayload.class));
        assertThat(savedEvents).hasSize(3);
        assertThat(savedEvents.get(0).getWebhookStatus()).isEqualTo("SENT");
        assertThat(savedEvents.get(1).getWebhookStatus()).isEqualTo("COOLDOWN");
        assertThat(savedEvents.get(1).getWebhookError()).isNull();
        assertThat(savedEvents.get(1).getAlertTriggered()).isTrue();
        assertThat(savedEvents.get(1).getAlertReasonsJson()).contains("min_coverage");
        assertThat(savedEvents.get(2).getWebhookStatus()).isEqualTo("SENT");
    }

    @Test
    void failedWebhookAnchorsCooldownButDisabledDoesNot() {
        when(notifier.send(any(CanaryAlertPayload.class)))
                .thenReturn(AlertSendResult.failed("HTTP 500"));
        stubSingleRun("run-1", CanaryTestSupport.gateFailDetail("run-1", "min_coverage"));
        service.trigger("MANUAL", 7L);
        assertThat(savedEvents.get(0).getWebhookStatus()).isEqualTo("FAILED");
        assertThat(savedEvents.get(0).getWebhookError()).isEqualTo("HTTP 500");

        clock.advance(Duration.ofSeconds(10));
        when(runService.startRun(any(EvalRunRequest.class), eq(42L)))
                .thenReturn(runningSummary("run-2"));
        when(runService.getRunDetail("run-2", null))
                .thenReturn(CanaryTestSupport.gateFailDetail("run-2", "min_coverage"));
        service.trigger("MANUAL", 7L);
        assertThat(savedEvents.get(1).getWebhookStatus()).isEqualTo("COOLDOWN");

        // DISABLED is not a cooldown anchor so the next alert still attempts the notifier
        properties.getEval().getCanary().setAlertCooldownSeconds(0L);
        when(notifier.send(any(CanaryAlertPayload.class))).thenReturn(AlertSendResult.disabled());
        when(runService.startRun(any(EvalRunRequest.class), eq(42L)))
                .thenReturn(runningSummary("run-3"));
        when(runService.getRunDetail("run-3", null))
                .thenReturn(CanaryTestSupport.gateFailDetail("run-3", "min_coverage"));
        service.trigger("MANUAL", 7L);
        assertThat(savedEvents.get(2).getWebhookStatus()).isEqualTo("DISABLED");
        verify(notifier, times(2)).send(any(CanaryAlertPayload.class));
    }

    // ========== concurrency / validation / failure handling ==========

    @Test
    void concurrentTriggerReturnsConflictAndReleasesAfterMonitor() {
        List<Runnable> capturedTasks = new ArrayList<>();
        Executor capturingExecutor = capturedTasks::add;
        EvalCanaryService asyncService = new EvalCanaryService(properties, runService,
                suiteRegistry, accessService, eventService, notifier, mapper, clock,
                capturingExecutor, millis -> clock.advance(Duration.ofMillis(millis)));
        when(runService.startRun(any(EvalRunRequest.class), eq(42L)))
                .thenReturn(runningSummary("run-1"), runningSummary("run-2"));
        when(runService.getRunDetail("run-1", null))
                .thenReturn(CanaryTestSupport.passDetail("run-1"));
        when(runService.getRunDetail("run-2", null))
                .thenReturn(CanaryTestSupport.passDetail("run-2"));

        CanaryTriggerResult first = asyncService.trigger("MANUAL", 7L);
        assertThat(first.accepted()).isTrue();
        CanaryStatus during = asyncService.status();
        assertThat(during.running()).isTrue();
        assertThat(during.currentRunId()).isEqualTo("run-1");

        assertThatThrownBy(() -> asyncService.trigger("MANUAL", 7L))
                .isInstanceOf(EvalError.Conflict.class)
                .hasMessageContaining("Canary");
        verify(runService, times(1)).startRun(any(), eq(42L));

        assertThat(capturedTasks).hasSize(1);
        capturedTasks.remove(0).run();
        assertThat(asyncService.status().running()).isFalse();
        assertThat(asyncService.status().currentRunId()).isNull();
        verify(eventService, times(1)).save(any());

        CanaryTriggerResult second = asyncService.trigger("SCHEDULE", null);
        assertThat(second.accepted()).isTrue();
        assertThat(asyncService.status().currentRunId()).isEqualTo("run-2");
    }

    @Test
    void validationFailuresReleaseRunningGuard() {
        when(accessService.resolveEvalUserId(null)).thenReturn(null);

        assertThatThrownBy(() -> service.trigger("MANUAL", 7L))
                .isInstanceOf(EvalError.Validation.class)
                .hasMessageContaining("eval user");
        verify(runService, never()).startRun(any(), any());
        assertThat(service.status().running()).isFalse();

        properties.getEval().getCanary().setSuiteId("missing-suite");
        assertThatThrownBy(() -> service.trigger("MANUAL", 7L))
                .isInstanceOf(EvalError.Validation.class)
                .hasMessageContaining("suite not found");
        assertThat(service.status().running()).isFalse();

        properties.getEval().getCanary().setSuiteId("smoke-compliance");
        properties.getEval().getCanary().setEpochs(99);
        when(accessService.resolveEvalUserId(null)).thenReturn(42L);
        assertThatThrownBy(() -> service.trigger("MANUAL", 7L))
                .isInstanceOf(EvalError.Validation.class)
                .hasMessageContaining("epochs");
        assertThat(service.status().running()).isFalse();
    }

    @Test
    void baselinePolicySelectsNewestNormalCompletedSameSuiteRun() {
        when(runService.listRuns(200, 0)).thenReturn(List.of(
                CanaryTestSupport.summary("canary-run", "smoke-compliance", "[CANARY] x", "COMPLETED", true, 1.0, 1.0, null),
                CanaryTestSupport.summary("ci-run", "smoke-compliance", "[CI] x", "COMPLETED", true, 1.0, 1.0, null),
                CanaryTestSupport.summary("other-suite", "other-suite", "normal", "COMPLETED", true, 1.0, 1.0, null),
                CanaryTestSupport.summary("failed-run", "smoke-compliance", "failed normal", "FAILED", false, 0.1, 1.0, null),
                CanaryTestSupport.summary("normal-run", "smoke-compliance", "nightly normal", "COMPLETED", true, 1.0, 1.0, null),
                CanaryTestSupport.summary("older-run", "smoke-compliance", "older normal", "COMPLETED", true, 1.0, 1.0, null)));
        RunDetail detail = CanaryTestSupport.passDetail("run-1");
        stubSingleRun("run-1", detail);

        service.trigger("SCHEDULE", null);

        ArgumentCaptor<EvalRunRequest> captor = ArgumentCaptor.forClass(EvalRunRequest.class);
        verify(runService).startRun(captor.capture(), eq(42L));
        assertThat(captor.getValue().baselineRunId()).isEqualTo("normal-run");
    }

    @Test
    void baselineIsNullWhenNoEligibleCompletedRunExists() {
        when(runService.listRuns(200, 0)).thenReturn(List.of(
                CanaryTestSupport.summary("canary-run", "smoke-compliance", "[CANARY] x", "COMPLETED", true, 1.0, 1.0, null),
                CanaryTestSupport.summary("ci-run", "smoke-compliance", "[CI] x", "COMPLETED", true, 1.0, 1.0, null),
                CanaryTestSupport.summary("running-run", "smoke-compliance", "normal", "RUNNING", null, null, null, null)));
        stubSingleRun("run-1", CanaryTestSupport.passDetail("run-1"));

        service.trigger("SCHEDULE", null);

        ArgumentCaptor<EvalRunRequest> captor = ArgumentCaptor.forClass(EvalRunRequest.class);
        verify(runService).startRun(captor.capture(), eq(42L));
        assertThat(captor.getValue().baselineRunId()).isNull();
    }

    @Test
    void monitorExceptionIsCapturedRecordedAndReleasesRunningGuard() {
        when(runService.startRun(any(EvalRunRequest.class), eq(42L)))
                .thenReturn(runningSummary("run-1"));
        when(runService.getRunDetail("run-1", null)).thenThrow(new RuntimeException("db down"));

        CanaryTriggerResult result = service.trigger("MANUAL", 7L);

        assertThat(result.accepted()).isTrue();
        CanaryAlertPayload payload = capturePayload();
        assertThat(payload.suiteId()).isEqualTo("smoke-compliance");
        assertThat(payload.runId()).isEqualTo("run-1");
        assertThat(payload.alertReasons()).containsExactly("monitor_error");
        assertThat(savedEvents).hasSize(1);
        EvalCanaryEventEntity event = savedEvents.get(0);
        assertThat(event.getAlertTriggered()).isTrue();
        assertThat(event.getAlertReasonsJson()).isEqualTo("[\"monitor_error\"]");
        assertThat(event.getWebhookStatus()).isEqualTo("SENT");
        assertThat(service.status().running()).isFalse();
        assertThat(service.status().currentRunId()).isNull();
        // monitor errors must not block a later trigger
        org.mockito.Mockito.doReturn(CanaryTestSupport.passDetail("run-1"))
                .when(runService).getRunDetail("run-1", null);
        assertThat(service.trigger("SCHEDULE", null).accepted()).isTrue();
    }

    @Test
    void notifierExceptionIsContainedAndRecordedAsFailed() {
        when(notifier.send(any(CanaryAlertPayload.class)))
                .thenThrow(new IllegalStateException("hook exploded"));
        stubSingleRun("run-1", CanaryTestSupport.gateFailDetail("run-1", "min_coverage"));

        CanaryTriggerResult result = service.trigger("MANUAL", 7L);

        assertThat(result.accepted()).isTrue();
        EvalCanaryEventEntity event = savedEvents.get(0);
        assertThat(event.getWebhookStatus()).isEqualTo("FAILED");
        assertThat(event.getWebhookError()).contains("notifier threw").contains("IllegalStateException");
        assertThat(service.status().running()).isFalse();
    }

    @Test
    void notifierReturningNullIsTreatedAsFailed() {
        when(notifier.send(any(CanaryAlertPayload.class))).thenReturn(null);
        stubSingleRun("run-1", CanaryTestSupport.gateFailDetail("run-1", "min_coverage"));

        service.trigger("MANUAL", 7L);

        EvalCanaryEventEntity event = savedEvents.get(0);
        assertThat(event.getWebhookStatus()).isEqualTo("FAILED");
        assertThat(event.getWebhookError()).contains("null");
    }

    // ========== status / events ==========

    @Test
    void statusAndEventsExposeConfigurationAndParsedEventViews() {
        properties.getEval().getCanary().setCron("0 30 * * * *");
        properties.getEval().getCanary().setEpochs(2);
        properties.getEval().getCanary().setAlertFormat("slack");
        properties.getEval().getCanary().setAlertCooldownSeconds(900L);
        Instant eventInstant = Instant.parse("2026-01-02T02:00:00Z");
        EvalCanaryEventEntity event = new EvalCanaryEventEntity();
        event.setId(11L);
        event.setRunId("run-old");
        event.setSuiteId("smoke-compliance");
        event.setTriggeredBy("SCHEDULE");
        event.setAlertTriggered(true);
        event.setAlertReasonsJson("[\"gate_failed\",\"run_FAILED\"]");
        event.setWebhookStatus("SENT");
        event.setWebhookError(null);
        event.setPassAt1(0.5);
        event.setGatePassed(false);
        event.setCreatedAt(LocalDateTime.ofInstant(eventInstant, ZoneId.systemDefault()));
        savedEvents.add(event);

        CanaryStatus status = service.status();

        assertThat(status.enabled()).isTrue();
        assertThat(status.cron()).isEqualTo("0 30 * * * *");
        assertThat(status.suiteId()).isEqualTo("smoke-compliance");
        assertThat(status.epochs()).isEqualTo(2);
        assertThat(status.webhookConfigured()).isTrue();
        assertThat(status.alertFormat()).isEqualTo("slack");
        assertThat(status.alertCooldownSeconds()).isEqualTo(900L);
        assertThat(status.running()).isFalse();
        assertThat(status.currentRunId()).isNull();
        assertThat(status.lastEvent()).isNotNull();
        CanaryEventView view = status.lastEvent();
        assertThat(view.id()).isEqualTo(11L);
        assertThat(view.runId()).isEqualTo("run-old");
        assertThat(view.suiteId()).isEqualTo("smoke-compliance");
        assertThat(view.triggeredBy()).isEqualTo("SCHEDULE");
        assertThat(view.alertTriggered()).isTrue();
        assertThat(view.alertReasons()).containsExactly("gate_failed", "run_FAILED");
        assertThat(view.webhookStatus()).isEqualTo("SENT");
        assertThat(view.webhookError()).isNull();
        assertThat(view.passAt1()).isEqualTo(0.5);
        assertThat(view.gatePassed()).isFalse();
        assertThat(view.createdAt()).isEqualTo(eventInstant);
        assertThat(status.recentEvents()).hasSize(1);

        assertThat(service.listEvents(0)).hasSize(1);
        verify(eventService).listRecent(1);
        assertThat(service.listEvents(999)).hasSize(1);
        verify(eventService).listRecent(100);

        properties.getEval().getCanary().setAlertWebhookUrl("");
        assertThat(service.status().webhookConfigured()).isFalse();
    }

    // ========== helpers ==========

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
