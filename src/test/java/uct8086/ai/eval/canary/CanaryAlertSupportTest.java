package uct8086.ai.eval.canary;

import org.junit.jupiter.api.Test;
import uct8086.ai.eval.api.EvalApiModels.RunDetail;
import uct8086.ai.eval.api.EvalApiModels.RunSummary;
import uct8086.ai.eval.model.BaselineComparison;
import uct8086.ai.eval.model.RunMetrics;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static uct8086.ai.eval.canary.CanaryTestSupport.comparison;
import static uct8086.ai.eval.canary.CanaryTestSupport.counts;
import static uct8086.ai.eval.canary.CanaryTestSupport.gate;
import static uct8086.ai.eval.canary.CanaryTestSupport.gateFailDetail;
import static uct8086.ai.eval.canary.CanaryTestSupport.metrics;
import static uct8086.ai.eval.canary.CanaryTestSupport.statusDetail;
import static uct8086.ai.eval.canary.CanaryTestSupport.summary;

class CanaryAlertSupportTest {

    @Test
    void buildsPayloadFromRunDetail() {
        RunSummary run = summary("run-1", "smoke-compliance", "canary run", "COMPLETED",
                false, 0.55, 0.8, "base-1");
        RunMetrics metrics = metrics(0.55, 0.4, 0.3, 0.8, 2);
        BaselineComparison cmp = comparison("base-1", true, true, "pass@1 dropped 0.10");
        RunDetail detail = new RunDetail(run, null, metrics, metrics.slices(),
                gate(false, "min_pass_at_1"), cmp);

        CanaryAlertPayload payload = CanaryAlertSupport.buildPayload(
                "smoke-compliance", "run-1", detail, "SCHEDULE",
                List.of("min_pass_at_1", "pass@1 dropped 0.10"),
                "https://eval.example.test", "2026-01-02T03:04:05Z");

        assertThat(payload.suiteId()).isEqualTo("smoke-compliance");
        assertThat(payload.runId()).isEqualTo("run-1");
        assertThat(payload.runName()).isEqualTo("canary run");
        assertThat(payload.triggeredBy()).isEqualTo("SCHEDULE");
        assertThat(payload.gatePassed()).isFalse();
        assertThat(payload.passAt1()).isEqualTo(0.55);
        assertThat(payload.passAtK()).isEqualTo(0.4);
        assertThat(payload.passAtHatK()).isEqualTo(0.3);
        assertThat(payload.coverage()).isEqualTo(0.8);
        assertThat(payload.safetyViolations()).isEqualTo(2);
        assertThat(payload.baselineRunId()).isEqualTo("base-1");
        assertThat(payload.baselineRegression()).isTrue();
        assertThat(payload.alertReasons()).containsExactly("min_pass_at_1", "pass@1 dropped 0.10");
        assertThat(payload.timestamp()).isEqualTo("2026-01-02T03:04:05Z");
        assertThat(payload.dashboardUrl()).isEqualTo("https://eval.example.test/#/eval?run=run-1");
    }

    @Test
    void buildsPayloadWithNullsWhenDetailMissing() {
        CanaryAlertPayload payload = CanaryAlertSupport.buildPayload(
                "smoke-compliance", "run-err", null, "MANUAL",
                List.of(CanaryAlertSupport.REASON_MONITOR_ERROR), "", "2026-01-02T03:04:05Z");

        assertThat(payload.suiteId()).isEqualTo("smoke-compliance");
        assertThat(payload.runId()).isEqualTo("run-err");
        assertThat(payload.runName()).isNull();
        assertThat(payload.gatePassed()).isNull();
        assertThat(payload.passAt1()).isNull();
        assertThat(payload.passAtK()).isNull();
        assertThat(payload.passAtHatK()).isNull();
        assertThat(payload.coverage()).isNull();
        assertThat(payload.safetyViolations()).isNull();
        assertThat(payload.baselineRunId()).isNull();
        assertThat(payload.baselineRegression()).isNull();
        assertThat(payload.alertReasons()).containsExactly("monitor_error");
        assertThat(payload.dashboardUrl()).isNull();
    }

    @Test
    void derivesDeduplicatedAlertReasonsAndHonorsFlags() {
        RunDetail detail = gateFailDetail("run-1", "min_coverage", "min_pass_at_1", "min_coverage");

        assertThat(CanaryAlertSupport.evaluateAlertReasons(detail, false, true, true, true))
                .containsExactly("min_coverage", "min_pass_at_1");
        assertThat(CanaryAlertSupport.evaluateAlertReasons(detail, false, false, true, true))
                .isEmpty();
    }

    @Test
    void fallbackReasonsWhenGateOrRegressionHasNoDetails() {
        RunSummary run = summary("run-1", "smoke-compliance", "canary", "COMPLETED", false, 0.1, 1.0, null);
        RunDetail detail = new RunDetail(run, null, null, List.of(), gate(false), null);
        assertThat(CanaryAlertSupport.evaluateAlertReasons(detail, false, true, true, true))
                .containsExactly(CanaryAlertSupport.REASON_GATE_FAILED);

        BaselineComparison cmp = comparison("base-1", true, true);
        RunDetail regressionDetail = new RunDetail(run, null, null, List.of(), gate(true), cmp);
        assertThat(CanaryAlertSupport.evaluateAlertReasons(regressionDetail, false, true, true, true))
                .containsExactly(CanaryAlertSupport.REASON_BASELINE_REGRESSION);
    }

    @Test
    void regressionOnlyAlertsWhenCompatibleAndEnabled() {
        RunSummary run = summary("run-1", "smoke-compliance", "canary", "COMPLETED", true, 0.9, 1.0, "base-1");
        BaselineComparison compatibleRegression = comparison("base-1", true, true, "pass@1 dropped");
        BaselineComparison incompatibleRegression = comparison("base-1", false, true, "pass@1 dropped");
        BaselineComparison compatibleNoRegression = comparison("base-1", true, false);

        RunDetail compatible = new RunDetail(run, null, null, List.of(), gate(true), compatibleRegression);
        RunDetail incompatible = new RunDetail(run, null, null, List.of(), gate(true), incompatibleRegression);
        RunDetail noRegression = new RunDetail(run, null, null, List.of(), gate(true), compatibleNoRegression);

        assertThat(CanaryAlertSupport.evaluateAlertReasons(compatible, false, true, true, true))
                .containsExactly("pass@1 dropped");
        assertThat(CanaryAlertSupport.evaluateAlertReasons(incompatible, false, true, true, true))
                .isEmpty();
        assertThat(CanaryAlertSupport.evaluateAlertReasons(noRegression, false, true, true, true))
                .isEmpty();
        assertThat(CanaryAlertSupport.evaluateAlertReasons(compatible, false, true, false, true))
                .isEmpty();
    }

    @Test
    void runStatusAndTimeoutReasons() {
        assertThat(CanaryAlertSupport.evaluateAlertReasons(
                statusDetail("r1", "FAILED"), false, true, true, true))
                .containsExactly("run_FAILED");
        assertThat(CanaryAlertSupport.evaluateAlertReasons(
                statusDetail("r2", "CANCELLED"), false, true, true, true))
                .containsExactly("run_CANCELLED");
        assertThat(CanaryAlertSupport.evaluateAlertReasons(
                statusDetail("r3", "RUNNING"), true, true, true, true))
                .containsExactly("canary_timeout");
        assertThat(CanaryAlertSupport.evaluateAlertReasons(
                statusDetail("r4", "FAILED"), false, true, true, false))
                .isEmpty();
    }

    @Test
    void dashboardUrlNormalization() {
        assertThat(CanaryAlertSupport.dashboardUrl("", "r1")).isNull();
        assertThat(CanaryAlertSupport.dashboardUrl("   ", "r1")).isNull();
        assertThat(CanaryAlertSupport.dashboardUrl("https://eval.example.test", "r1"))
                .isEqualTo("https://eval.example.test/#/eval?run=r1");
        assertThat(CanaryAlertSupport.dashboardUrl("https://eval.example.test/", "r1"))
                .isEqualTo("https://eval.example.test/#/eval?run=r1");
        assertThat(CanaryAlertSupport.dashboardUrl("https://eval.example.test/#/eval", "r1"))
                .isEqualTo("https://eval.example.test/#/eval?run=r1");
        assertThat(CanaryAlertSupport.dashboardUrl("https://eval.example.test/sub/", "r/1"))
                .isEqualTo("https://eval.example.test/sub/#/eval?run=r%2F1");
    }

    @Test
    void slackTextIsHumanReadableAndIncludesReasonsAndDashboard() {
        CanaryAlertPayload payload = new CanaryAlertPayload(
                "smoke-compliance", "run-1", "canary run", "SCHEDULE", false,
                0.25, 0.2, 0.1, 0.5, 1, "base-1", true,
                List.of("min_coverage", "pass@1 dropped"), "2026-01-02T03:04:05Z",
                "https://eval.example.test/#/eval?run=run-1");

        String text = CanaryAlertSupport.slackText(payload);

        assertThat(text).contains("[EVAL-CANARY] smoke-compliance")
                .contains("run=run-1")
                .contains("name=canary run")
                .contains("trigger=SCHEDULE")
                .contains("gate=FAIL")
                .contains("pass@1=0.2500")
                .contains("baselineRegression=true")
                .contains("reasons: min_coverage, pass@1 dropped")
                .contains("dashboard: https://eval.example.test/#/eval?run=run-1");
        assertThat(CanaryAlertSupport.slackText(null)).contains("EVAL-CANARY");
    }

    @Test
    void testSupportCoverageHelperIsStable() {
        // sanity for helper counts used across canary fixtures
        assertThat(counts(1.0, 2, 0).coverage()).isEqualTo(1.0);
    }
}
