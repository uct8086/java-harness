package uct8086.ai.eval.canary;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import uct8086.ai.core.config.HarnessProperties;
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

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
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
 * <p>Concurrency is guarded by an in-memory {@link AtomicBoolean} (single instance): only
 * one canary may run at a time; a second trigger gets {@link EvalError.Conflict} (HTTP 409
 * via the manual API, skipped tick in the scheduler).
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
    private final Clock clock;
    private final Executor monitorExecutor;
    private final ExecutorService ownedExecutor;
    private final Sleeper sleeper;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile String currentRunId;

    @Autowired
    public EvalCanaryService(HarnessProperties properties,
                             EvalRunService evalRunService,
                             SuiteRegistry suiteRegistry,
                             EvalAccessService evalAccessService,
                             EvalCanaryEventService eventService,
                             EvalAlertNotifier notifier,
                             ObjectMapper objectMapper) {
        this(properties, evalRunService, suiteRegistry, evalAccessService, eventService, notifier,
                objectMapper, Clock.systemDefaultZone(),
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
                objectMapper, clock, monitorExecutor, false, sleeper);
    }

    private EvalCanaryService(HarnessProperties properties, EvalRunService evalRunService,
                              SuiteRegistry suiteRegistry, EvalAccessService evalAccessService,
                              EvalCanaryEventService eventService, EvalAlertNotifier notifier,
                              ObjectMapper objectMapper, Clock clock, Executor monitorExecutor,
                              boolean owned, Sleeper sleeper) {
        this.properties = properties;
        this.evalRunService = evalRunService;
        this.suiteRegistry = suiteRegistry;
        this.evalAccessService = evalAccessService;
        this.eventService = eventService;
        this.notifier = notifier;
        this.objectMapper = objectMapper;
        this.clock = clock == null ? Clock.systemDefaultZone() : clock;
        this.monitorExecutor = monitorExecutor;
        this.ownedExecutor = owned && monitorExecutor instanceof ExecutorService es ? es : null;
        this.sleeper = sleeper == null ? Thread::sleep : sleeper;
    }

    @PreDestroy
    public void shutdown() {
        if (ownedExecutor != null) {
            ownedExecutor.shutdownNow();
        }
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
            throw new EvalError.Conflict("Canary 正在运行");
        }
        boolean submitted = false;
        try {
            HarnessProperties.Eval.Canary canary = canaryConfig();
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
            currentRunId = runId;
            log.info("[EVAL-CANARY] triggered runId={} suite={} trigger={} operator={} baseline={} epochs={}",
                    runId, suiteId, trigger, operatorUserId, baselineRunId, epochs);
            monitorExecutor.execute(() -> monitor(runId, suiteId, trigger, baselineRunId,
                    operatorUserId));
            submitted = true;
            return new CanaryTriggerResult(true, run);
        } finally {
            if (!submitted) {
                currentRunId = null;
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
                         Long operatorUserId) {
        try {
            HarnessProperties.Eval.Canary canary = canaryConfig();
            long timeoutMs = Math.max(1L, canary.getTimeoutMs());
            long pollMs = Math.max(1L, canary.getPollIntervalMs());
            long deadline = clock.millis() + timeoutMs;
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
                try {
                    sleeper.sleep(pollMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    timedOut = true;
                    break;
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
        } catch (Throwable t) {
            log.error("[EVAL-CANARY] monitor error runId={} suite={} type={} message={}",
                    runId, suiteId, t.getClass().getSimpleName(), safeMessage(t));
            try {
                handleOutcome(runId, suiteId, triggeredBy, baselineRunId, null,
                        List.of(CanaryAlertSupport.REASON_MONITOR_ERROR), false, null,
                        operatorUserId);
            } catch (Throwable inner) {
                log.error("[EVAL-CANARY] failed to record monitor error runId={} type={} message={}",
                        runId, inner.getClass().getSimpleName(), safeMessage(inner));
            }
        } finally {
            currentRunId = null;
            running.set(false);
        }
    }

    private void handleOutcome(String runId, String suiteId, String triggeredBy,
                               String baselineRunId, RunDetail detail, List<String> reasons,
                               boolean timedOut, String runStatus, Long operatorUserId) {
        HarnessProperties.Eval.Canary canary = canaryConfig();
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
        return new CanaryStatus(
                canary.isEnabled(),
                canary.getCron(),
                canary.getSuiteId(),
                canary.getEpochs(),
                webhookUrl != null && !webhookUrl.isBlank(),
                canary.getAlertFormat(),
                canary.getAlertCooldownSeconds(),
                running.get(),
                currentRunId,
                last == null ? null : toView(last),
                recent.stream().map(this::toView).toList());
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

    private static String safeMessage(Throwable e) {
        if (e == null) {
            return "";
        }
        String message = e.getMessage();
        return message == null || message.isBlank() ? e.getClass().getSimpleName() : message;
    }
}
