package uct8086.ai.eval.canary;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.core.lock.RedisLockService;
import uct8086.ai.eval.api.EvalApiModels.RunDetail;
import uct8086.ai.eval.api.EvalApiModels.RunSummary;
import uct8086.ai.eval.api.EvalCanaryModels.CanaryEventView;
import uct8086.ai.eval.api.EvalCanaryModels.CanaryStatus;
import uct8086.ai.eval.api.EvalCanaryModels.CanaryTriggerResult;
import uct8086.ai.eval.dsl.SuiteRegistry;
import uct8086.ai.eval.model.EvalError;
import uct8086.ai.eval.model.EvalRunRequest;
import uct8086.ai.eval.model.GateResult;
import uct8086.ai.eval.model.RunMetrics;
import uct8086.ai.eval.model.RunStatus;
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
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Scheduled synthetic canary (B2): starts a normal evaluation run on a cron schedule or via
 * the manual API, monitors it to a terminal state (or timeout), derives alert reasons
 * (gate failure / baseline regression / run error / timeout), applies a per-suite webhook
 * cooldown, sends the configured webhook and records one {@code eval_canary_event} row.
 *
 * <p>Concurrency is guarded by a distributed lock ({@code harness:eval:canary:lock} via
 * {@link RedisLockService}, TTL = timeout + 60s, owner-token safe release, best-effort
 * renewal while polling) plus a local {@link AtomicBoolean}: only one instance may run
 * the canary; a second trigger gets {@link EvalError.Conflict} (HTTP 409 via the manual
 * API, skipped tick in the scheduler). When Redis is unavailable the lock degrades to an
 * in-memory lock with a warning (multi-instance exclusion is then disabled). On timeout
 * the monitor calls the idempotent {@link EvalRunService#cancelRun(String, String, Long)},
 * refreshes the run detail (a CANCELLED run contributes the usual {@code run_CANCELLED}
 * reason) and records exactly one event.
 */
@Service
public class EvalCanaryService {

    private static final Logger log = LoggerFactory.getLogger(EvalCanaryService.class);
    private static final TypeReference<List<String>> REASONS_TYPE = new TypeReference<>() {};

    public static final String TRIGGER_SCHEDULE = "SCHEDULE";
    public static final String TRIGGER_MANUAL = "MANUAL";
    public static final String WEBHOOK_NOT_NEEDED = "NOT_NEEDED";
    public static final String WEBHOOK_COOLDOWN = "COOLDOWN";
    public static final int STATUS_RECENT_EVENTS = 10;
    public static final int EVENTS_MAX_LIMIT = 100;
    /** Distributed lock key guarding one canary execution across instances. */
    public static final String LOCK_KEY = "harness:eval:canary:lock";
    /** Lock TTL = monitor timeout + this margin. */
    private static final long LOCK_MARGIN_MS = 60_000L;
    private static final String CANARY_NAME_PREFIX_MARKER = "[CANARY]";
    private static final String CI_NAME_PREFIX_MARKER = "[CI]";

    /** Injectable sleep abstraction so tests never actually sleep. */
    @FunctionalInterface
    public interface Sleeper {
        void sleep(long millis) throws InterruptedException;
    }

    private final HarnessProperties properties;
    private final EvalRunService evalRunService;
    private final SuiteRegistry suiteRegistry;
    private final EvalAccessService evalAccessService;
    private final EvalCanaryEventService eventService;
    private final EvalAlertNotifier notifier;
    private final ObjectMapper objectMapper;
    private final RedisLockService lockService;
    private final CanaryRuntimeStore runtimeStore;
    private final String instanceId = UUID.randomUUID().toString();
    private final Clock clock;
    private final Executor monitorExecutor;
    private final ExecutorService ownedExecutor;
    private final Sleeper sleeper;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile String currentRunId;
    private volatile Instant currentStartedAt;
    private volatile String currentTrigger;

    @Autowired(required = false)
    private HarnessObservabilityMetrics observabilityMetrics;

    @Autowired
    public EvalCanaryService(HarnessProperties properties,
                             EvalRunService evalRunService,
                             SuiteRegistry suiteRegistry,
                             EvalAccessService evalAccessService,
                             EvalCanaryEventService eventService,
                             EvalAlertNotifier notifier,
                             ObjectMapper objectMapper,
                             RedisLockService lockService,
                             CanaryRuntimeStore runtimeStore) {
        this(properties, evalRunService, suiteRegistry, evalAccessService, eventService, notifier,
                objectMapper, lockService, runtimeStore, Clock.systemDefaultZone(),
                Executors.newVirtualThreadPerTaskExecutor(), true, Thread::sleep);
    }

    /** Backward-compatible constructor (uses an in-memory runtime store). */
    public EvalCanaryService(HarnessProperties properties,
                             EvalRunService evalRunService,
                             SuiteRegistry suiteRegistry,
                             EvalAccessService evalAccessService,
                             EvalCanaryEventService eventService,
                             EvalAlertNotifier notifier,
                             ObjectMapper objectMapper,
                             RedisLockService lockService) {
        this(properties, evalRunService, suiteRegistry, evalAccessService, eventService, notifier,
                objectMapper, lockService, null, Clock.systemDefaultZone(),
                Executors.newVirtualThreadPerTaskExecutor(), true, Thread::sleep);
    }

    /** Backward-compatible constructor (uses an in-memory lock service). */
    public EvalCanaryService(HarnessProperties properties,
                             EvalRunService evalRunService,
                             SuiteRegistry suiteRegistry,
                             EvalAccessService evalAccessService,
                             EvalCanaryEventService eventService,
                             EvalAlertNotifier notifier,
                             ObjectMapper objectMapper) {
        this(properties, evalRunService, suiteRegistry, evalAccessService, eventService, notifier,
                objectMapper, memoryLockService(), null, Clock.systemDefaultZone(),
                Executors.newVirtualThreadPerTaskExecutor(), true, Thread::sleep);
    }

    /** Constructor for tests (inject Clock, monitor executor and a no-op/clock-advancing sleeper). */
    public EvalCanaryService(HarnessProperties properties,
                             EvalRunService evalRunService,
                             SuiteRegistry suiteRegistry,
                             EvalAccessService evalAccessService,
                             EvalCanaryEventService eventService,
                             EvalAlertNotifier notifier,
                             ObjectMapper objectMapper,
                             Clock clock,
                             Executor monitorExecutor,
                             Sleeper sleeper) {
        this(properties, evalRunService, suiteRegistry, evalAccessService, eventService, notifier,
                objectMapper, memoryLockService(), null, clock, monitorExecutor, false, sleeper);
    }

    /** Constructor for tests that inject a shared/distributed lock service. */
    public EvalCanaryService(HarnessProperties properties,
                             EvalRunService evalRunService,
                             SuiteRegistry suiteRegistry,
                             EvalAccessService evalAccessService,
                             EvalCanaryEventService eventService,
                             EvalAlertNotifier notifier,
                             ObjectMapper objectMapper,
                             RedisLockService lockService,
                             Clock clock,
                             Executor monitorExecutor,
                             Sleeper sleeper) {
        this(properties, evalRunService, suiteRegistry, evalAccessService, eventService, notifier,
                objectMapper, lockService, null, clock, monitorExecutor, false, sleeper);
    }

    /** Constructor for tests that inject a shared runtime store (Redis or memory). */
    public EvalCanaryService(HarnessProperties properties,
                             EvalRunService evalRunService,
                             SuiteRegistry suiteRegistry,
                             EvalAccessService evalAccessService,
                             EvalCanaryEventService eventService,
                             EvalAlertNotifier notifier,
                             ObjectMapper objectMapper,
                             RedisLockService lockService,
                             CanaryRuntimeStore runtimeStore,
                             Clock clock,
                             Executor monitorExecutor,
                             Sleeper sleeper) {
        this(properties, evalRunService, suiteRegistry, evalAccessService, eventService, notifier,
                objectMapper, lockService, runtimeStore, clock, monitorExecutor, false, sleeper);
    }

    private EvalCanaryService(HarnessProperties properties, EvalRunService evalRunService,
                              SuiteRegistry suiteRegistry, EvalAccessService evalAccessService,
                              EvalCanaryEventService eventService, EvalAlertNotifier notifier,
                              ObjectMapper objectMapper, RedisLockService lockService,
                              CanaryRuntimeStore runtimeStore,
                              Clock clock, Executor monitorExecutor,
                              boolean owned, Sleeper sleeper) {
        this.properties = properties;
        this.evalRunService = evalRunService;
        this.suiteRegistry = suiteRegistry;
        this.evalAccessService = evalAccessService;
        this.eventService = eventService;
        this.notifier = notifier;
        this.objectMapper = objectMapper;
        this.lockService = lockService != null ? lockService : memoryLockService();
        this.runtimeStore = runtimeStore != null ? runtimeStore
                : new CanaryRuntimeStore((StringRedisTemplate) null, objectMapper);
        this.clock = clock == null ? Clock.systemDefaultZone() : clock;
        this.monitorExecutor = monitorExecutor;
        this.ownedExecutor = owned && monitorExecutor instanceof ExecutorService es ? es : null;
        this.sleeper = sleeper == null ? Thread::sleep : sleeper;
    }

    private static RedisLockService memoryLockService() {
        return new RedisLockService(
                (org.springframework.data.redis.core.StringRedisTemplate) null);
    }

    @PreDestroy
    public void shutdown() {
        if (ownedExecutor != null) {
            ownedExecutor.shutdownNow();
        }
    }

    /** Test/diagnostic hook to attach observability metrics manually. */
    public void setObservabilityMetrics(HarnessObservabilityMetrics observabilityMetrics) {
        this.observabilityMetrics = observabilityMetrics;
    }

    // ========== Trigger ==========

    /** Scheduled tick: only runs when {@code canary.enabled=true}; scheduler ignores results. */
    @Scheduled(cron = "${uct8086.ai.eval.canary.cron:0 0 */6 * * *}")
    public void scheduledTick() {
        HarnessProperties.Eval.Canary canary = canaryConfig();
        if (!canary.isEnabled()) {
            return;
        }
        try {
            trigger(TRIGGER_SCHEDULE, null);
        } catch (EvalError.Conflict e) {
            log.info("[EVAL-CANARY] scheduled tick skipped: {}", safeMessage(e));
        } catch (Exception e) {
            log.warn("[EVAL-CANARY] scheduled tick failed: {}", safeMessage(e));
        }
    }

    /**
     * Start one canary run and monitor it asynchronously.
     *
     * @param triggeredBy {@code SCHEDULE} or {@code MANUAL}
     * @param operatorUserId authenticated operator id for manual triggers (may be null)
     * @throws EvalError.Conflict when another canary is already running
     * @throws EvalError.Validation for missing suite, bad epochs or unresolvable eval user
     */
    public CanaryTriggerResult trigger(String triggeredBy, Long operatorUserId) {
        String trigger = normalizeTrigger(triggeredBy);
        if (!running.compareAndSet(false, true)) {
            recordCanary("locked");
            throw new EvalError.Conflict("Canary 正在运行");
        }
        RedisLockService.LockHandle lock = null;
        CanaryRuntimeState runtimeState = null;
        boolean submitted = false;
        try {
            HarnessProperties.Eval.Canary canary = canaryConfig();
            long timeoutMs = Math.max(1L, canary.getTimeoutMs());
            try {
                lock = lockService.tryLock(LOCK_KEY,
                        Duration.ofMillis(timeoutMs + LOCK_MARGIN_MS));
            } catch (RuntimeException e) {
                recordCanary("error");
                throw e;
            }
            if (lock == null) {
                recordCanary("locked");
                throw new EvalError.Conflict("Canary 正在运行");
            }
            try {
                String suiteId = canary.getSuiteId() == null ? "" : canary.getSuiteId().trim();
                if (suiteId.isEmpty()) {
                    throw new EvalError.Validation("canary suiteId is required");
                }
                if (suiteRegistry.find(suiteId).isEmpty()) {
                    throw new EvalError.Validation("canary suite not found: " + suiteId);
                }
                int epochs = resolveEpochs(canary);
                Long evalUserId = evalAccessService.resolveEvalUserId(null);
                if (evalUserId == null) {
                    String username = properties.getEval().getEvalUsername();
                    throw new EvalError.Validation("cannot resolve eval user for canary"
                            + (username == null || username.isBlank() ? "" : ": " + username));
                }
                String baselineRunId = selectBaseline(suiteId);
                String name = buildRunName(canary, suiteId);
                EvalRunRequest request = new EvalRunRequest(suiteId, epochs, name,
                        "scheduled synthetic canary", null, baselineRunId, List.of());
                RunSummary run = evalRunService.startRun(request, evalUserId);
                if (run == null || run.id() == null || run.id().isBlank()) {
                    throw new IllegalStateException("eval run service returned no run for canary");
                }
                String runId = run.id();
                String ownerToken = instanceId + ":" + UUID.randomUUID();
                runtimeState = new CanaryRuntimeState(runId, Instant.now(clock), trigger,
                        ownerToken, instanceId, RunStatus.RUNNING.name());
                currentRunId = runId;
                currentStartedAt = runtimeState.startedAt();
                currentTrigger = trigger;
                try {
                    runtimeStore.set(runtimeState, Duration.ofMillis(timeoutMs + LOCK_MARGIN_MS));
                } catch (Exception e) {
                    log.warn("[EVAL-CANARY] failed to publish shared runtime state runId={}: {}",
                            runId, safeMessage(e));
                }
                log.info("[EVAL-CANARY] triggered runId={} suite={} trigger={} operator={} baseline={} epochs={}",
                        runId, suiteId, trigger, operatorUserId, baselineRunId, epochs);
                final RedisLockService.LockHandle monitorLock = lock;
                final CanaryRuntimeState monitorState = runtimeState;
                monitorExecutor.execute(() -> monitor(runId, suiteId, trigger, baselineRunId,
                        operatorUserId, monitorLock, monitorState));
                submitted = true;
                lock = null; // ownership transferred to the monitor task
                return new CanaryTriggerResult(true, run);
            } catch (RuntimeException e) {
                recordCanary("error");
                throw e;
            }
        } finally {
            if (!submitted) {
                if (lock != null) {
                    try {
                        lockService.unlock(lock);
                    } catch (Exception e) {
                        log.warn("[EVAL-CANARY] failed to release lock after trigger failure: {}",
                                safeMessage(e));
                    }
                }
                currentRunId = null;
                currentStartedAt = null;
                currentTrigger = null;
                if (runtimeState != null) {
                    try {
                        runtimeStore.clear(runtimeState.owner());
                    } catch (Exception e) {
                        log.warn("[EVAL-CANARY] failed to clear shared runtime state after trigger "
                                + "failure: {}", safeMessage(e));
                    }
                }
                running.set(false);
            }
        }
    }

    private int resolveEpochs(HarnessProperties.Eval.Canary canary) {
        int maxEpochs = Math.max(1, properties.getEval().getMaxEpochs());
        int epochs = canary.getEpochs();
        if (epochs < 1 || epochs > maxEpochs) {
            throw new EvalError.Validation("canary epochs must be between 1 and " + maxEpochs);
        }
        return epochs;
    }

    private String buildRunName(HarnessProperties.Eval.Canary canary, String suiteId) {
        String prefix = canary.getNamePrefix() == null ? "" : canary.getNamePrefix().trim();
        String timestamp = Instant.now(clock).toString();
        return (prefix.isBlank() ? "" : prefix + " ") + suiteId + " " + timestamp;
    }

    /**
     * Baseline policy: newest COMPLETED run of the same suite whose name does not start
     * with {@code [CANARY]} or {@code [CI]}; canary/CI runs are never used as baselines,
     * and when no such run exists the canary starts without a baseline (null).
     */
    String selectBaseline(String suiteId) {
        try {
            List<RunSummary> runs = evalRunService.listRuns(200, 0);
            if (runs == null) {
                return null;
            }
            for (RunSummary run : runs) {
                if (run == null || run.id() == null || run.id().isBlank()) {
                    continue;
                }
                if (!suiteId.equals(run.suiteId())) {
                    continue;
                }
                if (!RunStatus.COMPLETED.name().equals(run.status())) {
                    continue;
                }
                String name = run.name() == null ? "" : run.name().trim();
                if (name.startsWith(CANARY_NAME_PREFIX_MARKER)
                        || name.startsWith(CI_NAME_PREFIX_MARKER)) {
                    continue;
                }
                return run.id();
            }
        } catch (Exception e) {
            log.warn("[EVAL-CANARY] baseline lookup failed for suite {}: {}",
                    suiteId, safeMessage(e));
        }
        return null;
    }

    private static String normalizeTrigger(String triggeredBy) {
        if (triggeredBy == null || triggeredBy.isBlank()) {
            return TRIGGER_SCHEDULE;
        }
        String value = triggeredBy.trim().toUpperCase(java.util.Locale.ROOT);
        return TRIGGER_MANUAL.equals(value) ? TRIGGER_MANUAL : TRIGGER_SCHEDULE;
    }

    // ========== Monitor ==========

    private void monitor(String runId, String suiteId, String triggeredBy, String baselineRunId,
                         Long operatorUserId, RedisLockService.LockHandle lock,
                         CanaryRuntimeState runtimeState) {
        boolean outcomeRecorded = false;
        try {
            HarnessProperties.Eval.Canary canary = canaryConfig();
            long timeoutMs = Math.max(1L, canary.getTimeoutMs());
            long pollMs = Math.max(1L, canary.getPollIntervalMs());
            long deadline = clock.millis() + timeoutMs;
            long renewIntervalMs = Math.max(1000L, (timeoutMs + LOCK_MARGIN_MS) / 3);
            long nextRenewAt = clock.millis() + renewIntervalMs;
            RunDetail detail = null;
            boolean timedOut = false;
            String status;
            while (true) {
                detail = evalRunService.getRunDetail(runId, baselineRunId);
                status = detail == null || detail.run() == null ? null : detail.run().status();
                if (isTerminal(status)) {
                    break;
                }
                if (clock.millis() >= deadline) {
                    timedOut = true;
                    break;
                }
                if (lock != null && clock.millis() >= nextRenewAt) {
                    try {
                        lockService.renew(lock);
                    } catch (Exception e) {
                        log.warn("[EVAL-CANARY] lock renew failed runId={}: {}",
                                runId, safeMessage(e));
                    }
                    if (runtimeState != null) {
                        try {
                            runtimeStore.renew(runtimeState,
                                    Duration.ofMillis(timeoutMs + LOCK_MARGIN_MS));
                        } catch (Exception e) {
                            log.warn("[EVAL-CANARY] runtime state renew failed runId={}: {}",
                                    runId, safeMessage(e));
                        }
                    }
                    nextRenewAt = clock.millis() + renewIntervalMs;
                }
                try {
                    sleeper.sleep(pollMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    timedOut = true;
                    break;
                }
            }
            // Timeout: cancel the run (idempotent: an already-terminal run is returned
            // unchanged). Cancellation failures are contained so the timeout event/alert
            // is still recorded and the lock is always released in finally.
            if (timedOut) {
                try {
                    RunSummary cancelResult = evalRunService.cancelRun(runId,
                            "canary timeout after " + timeoutMs + "ms", null);
                    if (cancelResult != null) {
                        log.warn("[EVAL-CANARY] timeout cancelled runId={} suite={} cancelStatus={}",
                                runId, suiteId, cancelResult.status());
                        try {
                            RunDetail refreshed = evalRunService.getRunDetail(runId, baselineRunId);
                            if (refreshed != null) {
                                detail = refreshed;
                                status = detail.run() == null ? status : detail.run().status();
                            }
                        } catch (Throwable t) {
                            log.warn("[EVAL-CANARY] timeout detail refresh failed runId={} type={} "
                                    + "message={}", runId, t.getClass().getSimpleName(), safeMessage(t));
                        }
                    } else {
                        log.warn("[EVAL-CANARY] timeout cancel returned no summary runId={} suite={}",
                                runId, suiteId);
                    }
                } catch (EvalError.NotFound e) {
                    log.warn("[EVAL-CANARY] timeout cancel skipped (run not found) runId={}",
                            runId);
                } catch (Throwable t) {
                    log.warn("[EVAL-CANARY] timeout cancel failed runId={} suite={} type={} message={}",
                            runId, suiteId, t.getClass().getSimpleName(), safeMessage(t));
                }
            }
            // Baseline policy: only evaluate regression against an explicitly selected
            // normal baseline. When none exists, ignore any backend auto-baseline
            // comparison (it may point at a previous [CANARY] or [CI] run).
            RunDetail evaluated = baselineRunId == null || baselineRunId.isBlank()
                    ? CanaryAlertSupport.withoutBaselineComparison(detail) : detail;
            List<String> reasons = CanaryAlertSupport.evaluateAlertReasons(evaluated, timedOut,
                    canary.isAlertOnGateFail(), canary.isAlertOnRegression(),
                    canary.isAlertOnRunError());
            handleOutcome(runId, suiteId, triggeredBy, baselineRunId, evaluated, reasons,
                    timedOut, status, operatorUserId);
            outcomeRecorded = true;
        } catch (Throwable t) {
            log.error("[EVAL-CANARY] monitor error runId={} suite={} type={} message={}",
                    runId, suiteId, t.getClass().getSimpleName(), safeMessage(t));
            if (!outcomeRecorded) {
                try {
                    handleOutcome(runId, suiteId, triggeredBy, baselineRunId, null,
                            List.of(CanaryAlertSupport.REASON_MONITOR_ERROR), false, null,
                            operatorUserId);
                } catch (Throwable inner) {
                    log.error("[EVAL-CANARY] failed to record monitor error runId={} type={} message={}",
                            runId, inner.getClass().getSimpleName(), safeMessage(inner));
                }
            }
        } finally {
            if (lock != null) {
                try {
                    lockService.unlock(lock);
                } catch (Throwable t) {
                    log.warn("[EVAL-CANARY] lock release failed key={} runId={}: {}",
                            LOCK_KEY, runId, safeMessage(t));
                }
            }
            if (runtimeState != null) {
                try {
                    runtimeStore.clear(runtimeState.owner());
                } catch (Throwable t) {
                    log.warn("[EVAL-CANARY] runtime state clear failed key={} runId={}: {}",
                            CanaryRuntimeStore.CURRENT_KEY, runId, safeMessage(t));
                }
            }
            currentRunId = null;
            currentStartedAt = null;
            currentTrigger = null;
            running.set(false);
        }
    }

    private void handleOutcome(String runId, String suiteId, String triggeredBy,
                               String baselineRunId, RunDetail detail, List<String> reasons,
                               boolean timedOut, String runStatus, Long operatorUserId) {
        HarnessProperties.Eval.Canary canary = canaryConfig();
        recordCanaryOutcome(timedOut, detail, runStatus);
        LocalDateTime now = LocalDateTime.now(clock);
        boolean alertTriggered = reasons != null && !reasons.isEmpty();
        String webhookStatus;
        String webhookError = null;

        if (!alertTriggered) {
            webhookStatus = WEBHOOK_NOT_NEEDED;
        } else {
            long cooldownSeconds = Math.max(0L, canary.getAlertCooldownSeconds());
            boolean inCooldown = false;
            if (cooldownSeconds > 0) {
                Optional<EvalCanaryEventEntity> anchor = eventService.findCooldownAnchor(suiteId);
                if (anchor != null && anchor.isPresent()
                        && EvalCanaryEventService.isWithinCooldown(
                        anchor.get().getCreatedAt(), now, cooldownSeconds)) {
                    inCooldown = true;
                }
            }
            if (inCooldown) {
                webhookStatus = WEBHOOK_COOLDOWN;
            } else {
                CanaryAlertPayload payload = CanaryAlertSupport.buildPayload(
                        suiteId, runId, detail, triggeredBy, reasons,
                        canary.getDashboardUrl(), Instant.now(clock).toString());
                AlertSendResult result;
                try {
                    result = notifier == null ? null : notifier.send(payload);
                } catch (Throwable t) {
                    result = AlertSendResult.failed("notifier threw "
                            + t.getClass().getSimpleName());
                }
                if (result == null) {
                    result = AlertSendResult.failed("notifier returned null");
                }
                webhookStatus = result.status();
                if (AlertSendResult.FAILED.equals(webhookStatus)) {
                    webhookError = AlertSendResult.truncate(result.error(),
                            AlertSendResult.MAX_ERROR_CHARS);
                }
            }
        }

        Double passAt1 = extractPassAt1(detail);
        Boolean gatePassed = extractGatePassed(detail);
        EvalCanaryEventEntity event = new EvalCanaryEventEntity();
        event.setRunId(runId);
        event.setSuiteId(suiteId);
        event.setTriggeredBy(triggeredBy);
        event.setAlertTriggered(alertTriggered);
        event.setAlertReasonsJson(alertTriggered ? writeJson(reasons) : null);
        event.setWebhookStatus(webhookStatus);
        event.setWebhookError(webhookError);
        event.setPassAt1(passAt1);
        event.setGatePassed(gatePassed);
        event.setCreatedAt(now);
        eventService.save(event);

        log.info("[EVAL-CANARY] runId={} suite={} trigger={} status={} timedOut={} gatePassed={} "
                        + "passAt1={} alertTriggered={} reasons={} webhookStatus={} operator={}",
                runId, suiteId, triggeredBy, runStatus, timedOut, gatePassed, passAt1,
                alertTriggered, reasons == null ? List.of() : reasons, webhookStatus,
                operatorUserId);
    }

    private static boolean isTerminal(String status) {
        return RunStatus.COMPLETED.name().equals(status)
                || RunStatus.FAILED.name().equals(status)
                || RunStatus.CANCELLED.name().equals(status);
    }

    private static Double extractPassAt1(RunDetail detail) {
        if (detail == null) {
            return null;
        }
        RunMetrics metrics = detail.metrics();
        if (metrics != null) {
            return metrics.passAt1();
        }
        return detail.run() == null ? null : detail.run().passAt1();
    }

    private static Boolean extractGatePassed(RunDetail detail) {
        if (detail == null) {
            return null;
        }
        GateResult gate = detail.gate();
        if (gate != null) {
            return gate.passed();
        }
        return detail.run() == null ? null : detail.run().gatePassed();
    }

    private void recordCanaryOutcome(boolean timedOut, RunDetail detail, String runStatus) {
        String outcome;
        if (timedOut) {
            outcome = "timeout";
        } else if (detail == null || runStatus == null) {
            outcome = "error";
        } else {
            Boolean gatePassed = extractGatePassed(detail);
            outcome = RunStatus.COMPLETED.name().equals(runStatus)
                    && Boolean.TRUE.equals(gatePassed) ? "passed" : "failed";
        }
        recordCanary(outcome);
    }

    private void recordCanary(String outcome) {
        try {
            if (observabilityMetrics != null) {
                observabilityMetrics.recordCanaryRun(outcome);
            }
        } catch (Exception ignored) {
            // metrics must never affect canary execution
        }
    }

    // ========== Read model ==========

    /** Current configuration, running state and recent events for GET /canary/status. */
    public CanaryStatus status() {
        HarnessProperties.Eval.Canary canary = canaryConfig();
        List<EvalCanaryEventEntity> recent = safeRecent();
        EvalCanaryEventEntity last;
        try {
            Optional<EvalCanaryEventEntity> latest = eventService.latest();
            last = latest == null ? null : latest.orElse(null);
        } catch (Exception e) {
            log.warn("[EVAL-CANARY] failed to load latest event: {}", safeMessage(e));
            last = recent.isEmpty() ? null : recent.get(0);
        }
        String webhookUrl = canary.getAlertWebhookUrl();
        CanaryRuntimeState sharedState = null;
        try {
            sharedState = runtimeStore.read().orElse(null);
        } catch (Exception e) {
            log.warn("[EVAL-CANARY] failed to read shared runtime state: {}", safeMessage(e));
        }
        boolean localRunning = running.get();
        boolean lockHeld = false;
        try {
            lockHeld = lockService.isLocked(LOCK_KEY);
        } catch (Exception ignored) {
            // status must stay available even when lock backend is temporarily failing
        }
        boolean effectiveRunning = sharedState != null || localRunning || lockHeld;
        String effectiveRunId = sharedState != null ? sharedState.runId() : currentRunId;
        Instant startedAt = sharedState != null ? sharedState.startedAt() : currentStartedAt;
        String trigger = sharedState != null ? sharedState.trigger() : currentTrigger;
        String ownerInstance = sharedState != null ? sharedState.ownerInstance()
                : (localRunning ? instanceId : null);
        String runStatus = sharedState != null ? sharedState.status()
                : (localRunning ? RunStatus.RUNNING.name() : null);
        return new CanaryStatus(
                canary.isEnabled(),
                canary.getCron(),
                canary.getSuiteId(),
                canary.getEpochs(),
                webhookUrl != null && !webhookUrl.isBlank(),
                canary.getAlertFormat(),
                canary.getAlertCooldownSeconds(),
                effectiveRunning,
                effectiveRunId,
                last == null ? null : toView(last),
                recent.stream().map(this::toView).toList(),
                startedAt,
                trigger,
                ownerInstance,
                runStatus);
    }

    /** Recent events newest first; limit clamped to 1..100. */
    public List<CanaryEventView> listEvents(int limit) {
        int safeLimit = Math.max(1, Math.min(limit, EVENTS_MAX_LIMIT));
        List<EvalCanaryEventEntity> rows = eventService.listRecent(safeLimit);
        if (rows == null) {
            return List.of();
        }
        return rows.stream().map(this::toView).toList();
    }

    private List<EvalCanaryEventEntity> safeRecent() {
        try {
            List<EvalCanaryEventEntity> rows = eventService.listRecent(STATUS_RECENT_EVENTS);
            return rows == null ? List.of() : rows;
        } catch (Exception e) {
            log.warn("[EVAL-CANARY] failed to load recent events: {}", safeMessage(e));
            return List.of();
        }
    }

    private CanaryEventView toView(EvalCanaryEventEntity e) {
        Instant createdAt = e.getCreatedAt() == null ? null
                : e.getCreatedAt().atZone(ZoneId.systemDefault()).toInstant();
        return new CanaryEventView(
                e.getId(),
                e.getRunId(),
                e.getSuiteId(),
                e.getTriggeredBy(),
                Boolean.TRUE.equals(e.getAlertTriggered()),
                parseReasons(e.getAlertReasonsJson()),
                e.getWebhookStatus(),
                e.getWebhookError(),
                e.getPassAt1(),
                e.getGatePassed(),
                createdAt);
    }

    private List<String> parseReasons(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            List<String> parsed = objectMapper.readValue(json, REASONS_TYPE);
            return parsed == null ? List.of() : List.copyOf(parsed);
        } catch (Exception e) {
            log.warn("[EVAL-CANARY] failed to parse alert_reasons_json: {}", safeMessage(e));
            return List.of();
        }
    }

    private String writeJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalStateException("failed to serialize canary payload: "
                    + safeMessage(e), e);
        }
    }

    private HarnessProperties.Eval.Canary canaryConfig() {
        return properties.getEval().getCanary();
    }

    /** Local monitor running, or the distributed canary lock held by any instance. */
    private boolean isRunning() {
        if (running.get()) {
            return true;
        }
        try {
            return lockService.isLocked(LOCK_KEY);
        } catch (Exception e) {
            return false;
        }
    }

    private static String safeMessage(Throwable e) {
        if (e == null) {
            return "";
        }
        String message = e.getMessage();
        return message == null || message.isBlank() ? e.getClass().getSimpleName() : message;
    }
}
