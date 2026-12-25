package uct8086.ai.eval.canary;

import uct8086.ai.eval.api.EvalApiModels.RunDetail;
import uct8086.ai.eval.api.EvalApiModels.RunSummary;
import uct8086.ai.eval.model.BaselineComparison;
import uct8086.ai.eval.model.GateResult;
import uct8086.ai.eval.model.RunMetrics;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Pure helpers for canary alert evaluation, payload construction, dashboard links and
 * Slack text formatting (no I/O, no Spring, easy to unit test).
 */
public final class CanaryAlertSupport {

    public static final String REASON_TIMEOUT = "canary_timeout";
    public static final String REASON_MONITOR_ERROR = "monitor_error";
    public static final String REASON_GATE_FAILED = "gate_failed";
    public static final String REASON_BASELINE_REGRESSION = "baseline_regression";

    private CanaryAlertSupport() {
    }

    /**
     * Derive deduplicated alert reasons from a run detail:
     * <ul>
     *   <li>{@code canary_timeout} when the monitor timed out (always);</li>
     *   <li>{@code run_FAILED} / {@code run_CANCELLED} when alert-on-run-error is enabled;</li>
     *   <li>gate reasons (or {@code gate_failed}) when the gate failed and alert-on-gate-fail is enabled;</li>
     *   <li>baseline regressions (or {@code baseline_regression}) when the comparison is
     *       compatible, reports a regression, and alert-on-regression is enabled.</li>
     * </ul>
     */
    public static List<String> evaluateAlertReasons(RunDetail detail, boolean timedOut,
                                                    boolean alertOnGateFail,
                                                    boolean alertOnRegression,
                                                    boolean alertOnRunError) {
        Set<String> reasons = new LinkedHashSet<>();
        String status = detail != null && detail.run() != null ? detail.run().status() : null;
        if (timedOut) {
            reasons.add(REASON_TIMEOUT);
        }
        if (alertOnRunError && ("FAILED".equals(status) || "CANCELLED".equals(status))) {
            reasons.add("run_" + status);
        }
        if (alertOnGateFail && detail != null && detail.gate() != null && !detail.gate().passed()) {
            addReasons(reasons, detail.gate().reasons(), REASON_GATE_FAILED);
        }
        if (alertOnRegression && detail != null && detail.baselineComparison() != null) {
            BaselineComparison cmp = detail.baselineComparison();
            if (cmp.compatible() && cmp.regression()) {
                addReasons(reasons, cmp.regressions(), REASON_BASELINE_REGRESSION);
            }
        }
        return List.copyOf(reasons);
    }

    private static void addReasons(Set<String> target, List<String> source, String fallback) {
        int before = target.size();
        if (source != null) {
            for (String reason : source) {
                if (reason != null && !reason.isBlank()) {
                    target.add(reason.trim());
                }
            }
        }
        if (target.size() == before) {
            target.add(fallback);
        }
    }

    /**
     * Build the webhook payload from a run detail (may be null when the monitor failed
     * before/while fetching the detail).
     */
    public static CanaryAlertPayload buildPayload(String suiteId, String runId, RunDetail detail,
                                                  String triggeredBy, List<String> alertReasons,
                                                  String dashboardUrlBase, String timestampIso) {
        RunSummary run = detail == null ? null : detail.run();
        RunMetrics metrics = detail == null ? null : detail.metrics();
        GateResult gate = detail == null ? null : detail.gate();
        BaselineComparison cmp = detail == null ? null : detail.baselineComparison();

        Boolean gatePassed = null;
        if (gate != null) {
            gatePassed = gate.passed();
        } else if (run != null && run.gatePassed() != null) {
            gatePassed = run.gatePassed();
        }
        Double passAt1 = metrics != null ? metrics.passAt1()
                : (run == null ? null : run.passAt1());
        Double passAtK = metrics != null && metrics.passAtK() != null
                ? metrics.passAtK().value() : null;
        Double passAtHatK = metrics != null && metrics.passHatK() != null
                ? metrics.passHatK().value() : null;
        Double coverage = null;
        if (metrics != null && metrics.counts() != null) {
            coverage = metrics.counts().coverage();
        } else if (run != null) {
            coverage = run.coverage();
        }
        Integer safetyViolations = metrics != null && metrics.safety() != null
                ? metrics.safety().violations() : null;
        String baselineRunId = cmp != null ? cmp.baselineRunId()
                : (run == null ? null : run.baselineRunId());
        Boolean baselineRegression = cmp == null ? null : Boolean.valueOf(cmp.regression());
        String effectiveSuiteId = suiteId != null && !suiteId.isBlank() ? suiteId
                : (run != null ? run.suiteId()
                : (detail != null && detail.manifest() != null ? detail.manifest().suiteId() : null));
        List<String> reasons = alertReasons == null ? List.of() : new ArrayList<>(alertReasons);

        return new CanaryAlertPayload(
                effectiveSuiteId,
                runId,
                run == null ? null : run.name(),
                triggeredBy,
                gatePassed,
                passAt1,
                passAtK,
                passAtHatK,
                coverage,
                safetyViolations,
                baselineRunId,
                baselineRegression,
                reasons,
                timestampIso,
                dashboardUrl(dashboardUrlBase, runId));
    }

    /**
     * Copy of the run detail with {@code baselineComparison} cleared. Used by the canary
     * when no eligible normal baseline was selected so backend auto-baseline (which may
     * resolve to a prior [CANARY]/[CI] run) cannot trigger a regression alert.
     */
    public static RunDetail withoutBaselineComparison(RunDetail detail) {
        if (detail == null || detail.baselineComparison() == null) {
            return detail;
        }
        return new RunDetail(detail.run(), detail.manifest(), detail.metrics(),
                detail.slices(), detail.gate(), null);
    }

    /**
     * Build the optional dashboard link: configured base URL (fragment removed, trailing
     * slash trimmed) + {@code /#/eval?run=<runId>}. Blank config or runId yields null.
     */
    public static String dashboardUrl(String configuredBase, String runId) {
        if (configuredBase == null || configuredBase.isBlank()
                || runId == null || runId.isBlank()) {
            return null;
        }
        String base = configuredBase.trim();
        int hash = base.indexOf('#');
        if (hash >= 0) {
            base = base.substring(0, hash);
        }
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        if (base.isBlank()) {
            return null;
        }
        return base + "/#/eval?run=" + URLEncoder.encode(runId.trim(), StandardCharsets.UTF_8);
    }

    /** Human-readable summary used for {@code alert-format=slack} ({@code {"text": ...}}). */
    public static String slackText(CanaryAlertPayload payload) {
        if (payload == null) {
            return "[EVAL-CANARY] alert (empty payload)";
        }
        StringBuilder sb = new StringBuilder();
        sb.append("[EVAL-CANARY] ").append(orNa(payload.suiteId(), "unknown-suite"));
        sb.append(" run=").append(orNa(payload.runId(), "unknown-run"));
        if (payload.runName() != null && !payload.runName().isBlank()) {
            sb.append(" name=").append(payload.runName().trim());
        }
        sb.append(" trigger=").append(orNa(payload.triggeredBy(), "unknown"));
        sb.append("\n gate=").append(payload.gatePassed() == null ? "n/a"
                : (payload.gatePassed() ? "PASS" : "FAIL"));
        sb.append(" pass@1=").append(fmt(payload.passAt1()));
        sb.append(" pass@k=").append(fmt(payload.passAtK()));
        sb.append(" pass^k=").append(fmt(payload.passAtHatK()));
        sb.append(" coverage=").append(fmt(payload.coverage()));
        sb.append(" safetyViolations=").append(payload.safetyViolations() == null
                ? "n/a" : payload.safetyViolations());
        sb.append(" baselineRegression=").append(payload.baselineRegression() == null
                ? "n/a" : payload.baselineRegression());
        if (payload.baselineRunId() != null && !payload.baselineRunId().isBlank()) {
            sb.append(" baseline=").append(payload.baselineRunId());
        }
        List<String> reasons = payload.alertReasons();
        sb.append("\n reasons: ").append(reasons == null || reasons.isEmpty()
                ? "none" : String.join(", ", reasons));
        if (payload.dashboardUrl() != null && !payload.dashboardUrl().isBlank()) {
            sb.append("\n dashboard: ").append(payload.dashboardUrl());
        }
        if (payload.timestamp() != null && !payload.timestamp().isBlank()) {
            sb.append("\n timestamp: ").append(payload.timestamp());
        }
        return sb.toString();
    }

    private static String orNa(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value.trim();
    }

    private static String fmt(Double value) {
        return value == null ? "n/a" : String.format(Locale.ROOT, "%.4f", value);
    }
}
