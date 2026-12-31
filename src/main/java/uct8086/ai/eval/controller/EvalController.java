package uct8086.ai.eval.controller;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import uct8086.ai.auth.entity.AuthUserPrincipal;
import uct8086.ai.auth.service.CurrentUser;
import uct8086.ai.eval.api.EvalApiModels.CancelRequest;
import uct8086.ai.eval.api.EvalApiModels.CustomCaseView;
import uct8086.ai.eval.api.EvalApiModels.DeleteCaseResponse;
import uct8086.ai.eval.api.EvalApiModels.EvalCaseDraft;
import uct8086.ai.eval.api.EvalApiModels.EvalCaseDraftRequest;
import uct8086.ai.eval.api.EvalApiModels.ExperimentRequest;
import uct8086.ai.eval.api.EvalApiModels.ExperimentSummary;
import uct8086.ai.eval.api.EvalApiModels.ExperimentView;
import uct8086.ai.eval.api.EvalApiModels.RunDetail;
import uct8086.ai.eval.api.EvalApiModels.RunSummary;
import uct8086.ai.eval.api.EvalApiModels.SaveCustomCaseRequest;
import uct8086.ai.eval.api.EvalApiModels.SuiteDetail;
import uct8086.ai.eval.api.EvalApiModels.SuiteSummary;
import uct8086.ai.eval.api.EvalApiModels.TrialDetail;
import uct8086.ai.eval.api.EvalApiModels.TrialSummary;
import uct8086.ai.eval.api.EvalJudgeReviewModels.CalibrationReport;
import uct8086.ai.eval.api.EvalJudgeReviewModels.DeleteJudgeReviewResponse;
import uct8086.ai.eval.api.EvalJudgeReviewModels.JudgeReviewRequest;
import uct8086.ai.eval.api.EvalJudgeReviewModels.JudgeReviewView;
import uct8086.ai.eval.model.EvalError;
import uct8086.ai.eval.model.EvalRunRequest;
import uct8086.ai.eval.service.EvalCaseDraftService;
import uct8086.ai.eval.service.EvalCustomCaseService;
import uct8086.ai.eval.service.EvalJudgeReviewService;
import uct8086.ai.eval.service.EvalRunService;

import java.util.List;
import uct8086.ai.api.GlobalExceptionHandler;

/**
 * REST API for the Agent Evaluation subsystem (v1 + B1). All endpoints require login and
 * use the existing unified error style from {@link GlobalExceptionHandler}; every path
 * under {@code /api/eval/**} is automatically guarded by {@code EvalAccessInterceptor}.
 */
@RestController
@RequestMapping("/api/eval")
public class EvalController {

    private final EvalRunService evalRunService;
    private final EvalCaseDraftService evalCaseDraftService;
    private final EvalCustomCaseService evalCustomCaseService;
    private final EvalJudgeReviewService evalJudgeReviewService;

    /** Backward-compatible constructor for standalone tests that only cover run endpoints. */
    public EvalController(EvalRunService evalRunService) {
        this(evalRunService, null, null, null);
    }

    /** Backward-compatible constructor (pre P2 phase B judge review endpoints). */
    public EvalController(EvalRunService evalRunService,
                          EvalCaseDraftService evalCaseDraftService,
                          EvalCustomCaseService evalCustomCaseService) {
        this(evalRunService, evalCaseDraftService, evalCustomCaseService, null);
    }

    @Autowired
    public EvalController(EvalRunService evalRunService,
                          EvalCaseDraftService evalCaseDraftService,
                          EvalCustomCaseService evalCustomCaseService,
                          EvalJudgeReviewService evalJudgeReviewService) {
        this.evalRunService = evalRunService;
        this.evalCaseDraftService = evalCaseDraftService;
        this.evalCustomCaseService = evalCustomCaseService;
        this.evalJudgeReviewService = evalJudgeReviewService;
    }

    @GetMapping("/suites")
    public List<SuiteSummary> listSuites() {
        return evalRunService.listSuites();
    }

    @GetMapping("/suites/{id}")
    public SuiteDetail getSuite(@PathVariable String id) {
        return evalRunService.getSuite(id);
    }

    @PostMapping("/runs")
    public ResponseEntity<RunSummary> startRun(@RequestBody EvalRunRequest request) {
        Long userId = CurrentUser.requireId();
        RunSummary summary = evalRunService.startRun(request, userId);
        return ResponseEntity.status(HttpStatus.CREATED).body(summary);
    }

    @GetMapping("/runs")
    public List<RunSummary> listRuns(@RequestParam(defaultValue = "0") int offset,
                                     @RequestParam(defaultValue = "20") int limit) {
        return evalRunService.listRuns(limit, offset);
    }

    @GetMapping("/runs/{id}")
    public RunDetail getRun(@PathVariable String id,
                            @RequestParam(required = false) String baseline) {
        return evalRunService.getRunDetail(id, baseline);
    }

    @GetMapping("/runs/{id}/trials")
    public List<TrialSummary> listTrials(@PathVariable String id,
                                         @RequestParam(defaultValue = "0") int offset,
                                         @RequestParam(defaultValue = "50") int limit,
                                         @RequestParam(required = false) String verdict,
                                         @RequestParam(required = false) String caseId) {
        return evalRunService.listTrials(id, limit, offset, verdict, caseId);
    }

    @GetMapping("/trials/{id}")
    public TrialDetail getTrial(@PathVariable String id) {
        return evalRunService.getTrial(id);
    }

    @PostMapping("/runs/{id}/rescore")
    public RunDetail rescore(@PathVariable String id) {
        return evalRunService.rescoreRun(id);
    }

    @PostMapping("/runs/{id}/cancel")
    public RunSummary cancel(@PathVariable String id,
                             @RequestBody(required = false) CancelRequest body) {
        Long userId = CurrentUser.requireId();
        return evalRunService.cancelRun(id, body == null ? null : body.reason(), userId);
    }

    @PostMapping("/runs/{id}/resume")
    public RunSummary resume(@PathVariable String id) {
        Long userId = CurrentUser.requireId();
        return evalRunService.resumeRun(id, userId);
    }

    // ========== P2-A: A/B experiments ==========

    @PostMapping("/experiments")
    public ResponseEntity<ExperimentView> startExperiment(
            @RequestBody(required = false) ExperimentRequest request) {
        Long userId = CurrentUser.requireId();
        ExperimentView view = evalRunService.startExperiment(request, userId);
        return ResponseEntity.status(HttpStatus.CREATED).body(view);
    }

    @GetMapping("/experiments")
    public List<ExperimentSummary> listExperiments(
            @RequestParam(required = false) String suiteId) {
        return evalRunService.listExperiments(suiteId);
    }

    @GetMapping("/experiments/{experimentId}")
    public ExperimentView getExperiment(@PathVariable String experimentId) {
        return evalRunService.getExperiment(experimentId);
    }

    // ========== B1: draft generation & custom case persistence ==========

    @PostMapping("/cases/draft")
    public EvalCaseDraft draftCase(@RequestBody(required = false) EvalCaseDraftRequest request) {
        if (evalCaseDraftService == null) {
            throw new IllegalStateException("eval case draft service unavailable");
        }
        AuthUserPrincipal principal = CurrentUser.principal();
        String operator = principal == null ? null : principal.username();
        return evalCaseDraftService.generate(request, operator);
    }

    @GetMapping("/cases")
    public List<CustomCaseView> listCustomCases(@RequestParam(required = false) String suiteId) {
        requireCustomCaseService();
        return evalCustomCaseService.list(suiteId);
    }

    @PostMapping("/cases")
    public ResponseEntity<CustomCaseView> saveCustomCase(
            @RequestBody(required = false) SaveCustomCaseRequest request) {
        requireCustomCaseService();
        Long userId = CurrentUser.requireId();
        if (request == null) {
            throw new EvalError.Validation("请求体不能为空");
        }
        CustomCaseView view = evalCustomCaseService.save(
                userId,
                request.suiteId(),
                request.caseDef(),
                sourceMeta(request),
                Boolean.TRUE.equals(request.overwrite()));
        return ResponseEntity.status(HttpStatus.CREATED).body(view);
    }

    @PutMapping("/cases/{caseId}")
    public CustomCaseView updateCustomCase(@PathVariable String caseId,
                                           @RequestParam(required = false) String suiteId,
                                           @RequestBody(required = false) SaveCustomCaseRequest request) {
        requireCustomCaseService();
        Long userId = CurrentUser.requireId();
        if (request == null) {
            throw new EvalError.Validation("请求体不能为空");
        }
        String effectiveSuiteId = suiteId != null && !suiteId.isBlank()
                ? suiteId : request.suiteId();
        return evalCustomCaseService.update(
                userId, effectiveSuiteId, caseId, request.caseDef(), sourceMeta(request));
    }

    @DeleteMapping("/cases/{caseId}")
    public DeleteCaseResponse deleteCustomCase(@PathVariable String caseId,
                                               @RequestParam(defaultValue = "custom-cases") String suiteId) {
        requireCustomCaseService();
        boolean deleted = evalCustomCaseService.delete(suiteId, caseId);
        if (!deleted) {
            throw new EvalError.NotFound("自定义用例不存在：suiteId="
                    + EvalCustomCaseService.normalizeAndValidateSuiteId(suiteId)
                    + ", caseId=" + caseId);
        }
        return new DeleteCaseResponse(true);
    }

    private EvalCustomCaseService.SourceMeta sourceMeta(SaveCustomCaseRequest request) {
        return new EvalCustomCaseService.SourceMeta(
                request.sourceTraceId(), request.sourceSessionId(), request.sourceTrialId());
    }

    private void requireCustomCaseService() {
        if (evalCustomCaseService == null) {
            throw new IllegalStateException("eval custom case service unavailable");
        }
    }

    // ========== P2 phase B: LLM judge human review + calibration ==========

    @PostMapping("/trials/{trialId}/judge-review")
    public JudgeReviewView saveJudgeReview(@PathVariable String trialId,
                                           @RequestBody(required = false) JudgeReviewRequest body) {
        requireJudgeReviewService();
        Long userId = CurrentUser.requireId();
        AuthUserPrincipal principal = CurrentUser.principal();
        String username = principal == null ? null : principal.username();
        return evalJudgeReviewService.saveReview(trialId, body, userId, username);
    }

    @GetMapping("/trials/{trialId}/judge-review")
    public JudgeReviewView getJudgeReview(@PathVariable String trialId) {
        requireJudgeReviewService();
        return evalJudgeReviewService.getReview(trialId);
    }

    @DeleteMapping("/trials/{trialId}/judge-review")
    public DeleteJudgeReviewResponse deleteJudgeReview(@PathVariable String trialId) {
        requireJudgeReviewService();
        Long userId = CurrentUser.requireId();
        AuthUserPrincipal principal = CurrentUser.principal();
        String username = principal == null ? null : principal.username();
        return evalJudgeReviewService.deleteReview(trialId, userId, username);
    }

    @GetMapping("/calibration")
    public CalibrationReport getCalibration(@RequestParam(required = false) String suiteId,
                                            @RequestParam(required = false) String runId) {
        requireJudgeReviewService();
        return evalJudgeReviewService.calibration(suiteId, runId);
    }

    private void requireJudgeReviewService() {
        if (evalJudgeReviewService == null) {
            throw new IllegalStateException("eval judge review service unavailable");
        }
    }
}
