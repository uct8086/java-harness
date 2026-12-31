package uct8086.ai.eval;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/** Static wiring checks for P2-B deploy safety scripts, state dir and documentation (no execution). */
class DeploySafetyScriptsTest {

    private static String read(String path) throws Exception {
        return Files.readString(Path.of(path), StandardCharsets.UTF_8);
    }

    @Test
    void bashDeployScriptExposesApprovalSnapshotRollbackAndDryRun() throws Exception {
        String sh = read("deploy.sh");
        assertThat(sh).contains("set -euo pipefail")
                .contains("SCRIPT_VERSION=\"deploy-v2\"")
                .contains("--require-approval")
                .contains("--approved-by")
                .contains("--approval-id")
                .contains("--no-auto-rollback")
                .contains("--dry-run")
                .contains("--rollback")
                .contains("DEPLOY_APPROVAL_ID")
                .contains("RELEASE_APPROVAL_ID")
                .contains("DEPLOY_STATE_DIR")
                .contains("DEPLOY_FAKE")
                .contains(".deploy-state")
                .contains("state.json")
                .contains("rollback-")
                .contains("docker tag")
                .contains("up -d --no-build --remove-orphans")
                .contains("knownGood")
                .contains("previousKnownGood")
                .contains("lastAttempt")
                .contains("rollbackSnapshot")
                .contains("NOT rolled back")
                .contains("First deployment or previous image not found: skipping rollback snapshot")
                .contains("bash scripts/eval-gate.sh")
                .contains("[deploy] ERROR: eval gate failed")
                .contains("set +e")
                .contains("set -e");
        assertThat(sh.indexOf("All containers are healthy."))
                .isLessThan(sh.indexOf("bash scripts/eval-gate.sh"));
        assertThat(sh.indexOf("bash scripts/eval-gate.sh"))
                .isLessThan(sh.indexOf("Deployment completed successfully."));
        assertThat(sh.indexOf("--require-approval requires a non-empty approver"))
                .isLessThan(sh.indexOf("command -v docker"));
    }

    @Test
    void powershellDeployScriptHasParityForReleaseSafety() throws Exception {
        String ps = read("deploy.ps1");
        assertThat(ps).contains("#requires -Version 5.1")
                .contains("[switch]$RequireApproval")
                .contains("[string]$ApprovedBy")
                .contains("[string]$ApprovalId")
                .contains("[switch]$NoAutoRollback")
                .contains("[switch]$DryRun")
                .contains("[switch]$Rollback")
                .contains("DEPLOY_APPROVAL_ID")
                .contains("RELEASE_APPROVAL_ID")
                .contains("DEPLOY_STATE_DIR")
                .contains("DEPLOY_FAKE")
                .contains(".deploy-state")
                .contains("state.json")
                .contains("rollback-")
                .contains("knownGood")
                .contains("previousKnownGood")
                .contains("lastAttempt")
                .contains("rollbackSnapshot")
                .contains("NOT rolled back")
                .contains("First deployment or previous image not found: skipping rollback snapshot")
                .contains("scripts/eval-gate.ps1")
                .contains("eval gate failed")
                .contains("$LASTEXITCODE");
        assertThat(ps.indexOf("All containers are healthy."))
                .isLessThan(ps.indexOf("6.5 Optional evaluation gate"));
        assertThat(ps.indexOf("6.5 Optional evaluation gate"))
                .isLessThan(ps.indexOf("Deployment completed successfully."));
        assertThat(ps.indexOf("--require-approval requires a non-empty approver"))
                .isLessThan(ps.indexOf("Docker CLI not found"));
    }

    @Test
    void deploySafetyTestScriptUsesFakeDockerTempDirsAndCoversKeyBranches() throws Exception {
        String sh = read("scripts/test-deploy-safety.sh");
        assertThat(sh).contains("FAKE_DOCKER")
                .contains("fake-docker")
                .contains("DEPLOY_FAKE=1")
                .contains("DEPLOY_STATE_DIR")
                .contains("--require-approval")
                .contains("requires a non-empty approver")
                .contains("--dry-run")
                .contains("--rollback")
                .contains("attempting automatic rollback")
                .contains("ROLLED BACK to previous known-good images")
                .contains("rollback-failed")
                .contains("eval gate failed")
                .contains("compose-up")
                .contains("state.json")
                .contains("first deploy")
                .contains("manual --rollback")
                .contains("rollback dry-run")
                .contains("previousKnownGood");
    }

    @Test
    void gitignoreAndDocsDocumentReleaseSafetyAndJudgeReview() throws Exception {
        String gitignore = read(".gitignore");
        assertThat(gitignore).contains("eval-reports/").contains(".deploy-state/");

        String deployment = read("docs/deployment.md");
        assertThat(deployment).contains("## 6.6 发布审批、版本化、自动回滚与 `--rollback`（P2 阶段 B）")
                .contains("--require-approval")
                .contains("--approved-by")
                .contains("--approval-id")
                .contains("--no-auto-rollback")
                .contains("--dry-run")
                .contains("--rollback")
                .contains("DEPLOY_APPROVAL_ID")
                .contains("RELEASE_APPROVAL_ID")
                .contains("knownGood")
                .contains("previousKnownGood")
                .contains("rollbackSnapshot")
                .contains("不回滚数据库数据变更")
                .contains("docker/postgres/init/03-business-schema.sql")
                .contains("scripts/test-deploy-safety.sh")
                .contains("蓝绿");

        String evaluation = read("docs/evaluation.md");
        assertThat(evaluation).contains("## 18. LLM Judge 人工复核与校准（含成本）")
                .contains("eval_judge_review")
                .contains("POST /api/eval/trials/{trialId}/judge-review")
                .contains("GET /api/eval/calibration")
                .contains("Cohen's kappa")
                .contains("cohenKappa")
                .contains("docker/postgres/init/03-business-schema.sql")
                .contains("trial-verdict-fallback")
                .contains("非 PASS/FAIL")
                .contains("单类别退化");

        String frontend = read("docs/web-frontend.md");
        assertThat(frontend).contains("EvalCalibrationPanel.vue")
                .contains("judge-review")
                .contains("人工复核")
                .contains("getEvalJudgeReview")
                .contains("getEvalCalibration")
                .contains("341 条");

        String readme = read("README.md");
        assertThat(readme).contains("eval_judge_review")
                .contains("docker/postgres/init/03-business-schema.sql")
                .contains("--require-approval")
                .contains("--rollback")
                .contains("仅镜像级回滚");

        String summary = read("docs/总结.md");
        assertThat(summary).contains("eval_judge_review")
                .contains("docker/postgres/init/03-business-schema.sql")
                .contains("--require-approval")
                .contains("仅镜像级回滚");
    }
}
