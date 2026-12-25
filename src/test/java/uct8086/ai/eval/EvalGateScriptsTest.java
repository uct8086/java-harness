package uct8086.ai.eval;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/** Static wiring checks for the B2 CI/release gate scripts, workflow and deploy hooks (no execution). */
class EvalGateScriptsTest {

    private static String read(String path) throws Exception {
        return Files.readString(Path.of(path), StandardCharsets.UTF_8);
    }

    @Test
    void bashGateScriptExposesDocumentedOptionsExitCodesAndReportContract() throws Exception {
        String sh = read("scripts/eval-gate.sh");
        assertThat(sh).contains("set -euo pipefail")
                .contains("--base-url")
                .contains("--username")
                .contains("--password")
                .contains("--suite")
                .contains("--epochs")
                .contains("--baseline-run-id")
                .contains("--fail-on-regression")
                .contains("--ignore-regression")
                .contains("--timeout-seconds")
                .contains("--poll-seconds")
                .contains("--report-dir")
                .contains("--name")
                .contains("python3")
                .contains("mktemp -d")
                .contains("trap cleanup EXIT")
                .contains("/auth/login")
                .contains("/eval/runs?limit=50")
                .contains("baselineComparison")
                .contains("runDetail")
                .contains("generatedAt")
                .contains("reportPath")
                .contains("baselineRegression")
                .contains("passAtHatK")
                .contains("exit 2")
                .contains("[CANARY]")
                .contains("[CI]");
    }

    @Test
    void powershellGateScriptExposesDocumentedParametersAndFlow() throws Exception {
        String ps = read("scripts/eval-gate.ps1");
        assertThat(ps).contains("#requires -Version 5.1")
                .contains("$BaseUrl")
                .contains("$Username")
                .contains("$Password")
                .contains("$Suite")
                .contains("$Epochs")
                .contains("$BaselineRunId")
                .contains("$FailOnRegression")
                .contains("$IgnoreRegression")
                .contains("$TimeoutSeconds")
                .contains("$PollSeconds")
                .contains("$ReportDir")
                .contains("$Name")
                .contains("Invoke-WebRequest")
                .contains("WebRequestSession")
                .contains("/auth/login")
                .contains("eval/runs?limit=50")
                .contains("runDetail")
                .contains("generatedAt")
                .contains("baselineRegression")
                .contains("passAtHatK")
                .contains("exit 2")
                .contains("EVAL_USERNAME")
                .contains("EVAL_PASSWORD")
                .contains("EVAL_BASE_URL");
    }

    @Test
    void githubWorkflowRunsGateAndUploadsReports() throws Exception {
        String yml = read(".github/workflows/eval-gate.yml");
        assertThat(yml).contains("workflow_dispatch")
                .contains("workflow_call")
                .contains("inputs:")
                .contains("suite:")
                .contains("epochs:")
                .contains("base_url:")
                .contains("EVAL_PASSWORD")
                .contains("EVAL_USERNAME")
                .contains("EVAL_BASE_URL")
                .contains("actions/checkout@v4")
                .contains("bash scripts/eval-gate.sh")
                .contains("actions/upload-artifact@v4")
                .contains("path: eval-reports/")
                .contains("if: always()");
    }

    @Test
    void deployScriptsIntegrateOptionalEvalGateAfterHealthChecks() throws Exception {
        String sh = read("deploy.sh");
        assertThat(sh).contains("--eval-gate")
                .contains("--eval-suite")
                .contains("--eval-epochs")
                .contains("--eval-base-url")
                .contains("--eval-ignore-regression")
                .contains("--eval-timeout")
                .contains("--eval-report-dir")
                .contains("bash scripts/eval-gate.sh")
                .contains("[deploy] ERROR: eval gate failed")
                .contains("set +e")
                .contains("set -e")
                .contains("EVAL_USERNAME")
                .contains("EVAL_PASSWORD");
        assertThat(sh.indexOf("bash scripts/eval-gate.sh"))
                .isGreaterThan(sh.indexOf("All containers are healthy."));
        assertThat(sh.indexOf("bash scripts/eval-gate.sh"))
                .isLessThan(sh.indexOf("Deployment completed successfully."));

        String ps = read("deploy.ps1");
        assertThat(ps).contains("[switch]$EvalGate")
                .contains("$EvalSuite")
                .contains("$EvalEpochs")
                .contains("$EvalBaseUrl")
                .contains("$EvalIgnoreRegression")
                .contains("$EvalTimeoutSeconds")
                .contains("$EvalReportDir")
                .contains("scripts/eval-gate.ps1")
                .contains("eval gate failed")
                .contains("$LASTEXITCODE");
        assertThat(ps.indexOf("6.5 Optional evaluation gate"))
                .isGreaterThan(ps.indexOf("All containers are healthy."));
        assertThat(ps.indexOf("6.5 Optional evaluation gate"))
                .isLessThan(ps.indexOf("Deployment completed successfully."));
    }

    @Test
    void ignoreEnvExampleDocumentsEvalAndCanaryVariables() throws Exception {
        String gitignore = read(".gitignore");
        assertThat(gitignore).contains("eval-reports/");
        String env = read(".env.example");
        assertThat(env).contains("EVAL_ALLOWED_USERS")
                .contains("EVAL_USERNAME")
                .contains("EVAL_PASSWORD")
                .contains("EVAL_BASE_URL")
                .contains("EVAL_CANARY_ENABLED")
                .contains("EVAL_CANARY_CRON")
                .contains("EVAL_CANARY_SUITE")
                .contains("EVAL_CANARY_EPOCHS")
                .contains("EVAL_CANARY_WEBHOOK_URL")
                .contains("EVAL_CANARY_ALERT_FORMAT")
                .contains("EVAL_CANARY_ALERT_COOLDOWN_SECONDS")
                .contains("EVAL_CANARY_DASHBOARD_URL");
    }
}
