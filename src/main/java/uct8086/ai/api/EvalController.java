package uct8086.ai.api;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import uct8086.ai.auth.service.CurrentUser;
import uct8086.ai.eval.api.EvalApiModels;
import uct8086.ai.eval.api.EvalApiModels.CancelRequest;
import uct8086.ai.eval.api.EvalApiModels.RunDetail;
import uct8086.ai.eval.api.EvalApiModels.RunSummary;
import uct8086.ai.eval.api.EvalApiModels.SuiteDetail;
import uct8086.ai.eval.api.EvalApiModels.SuiteSummary;
import uct8086.ai.eval.api.EvalApiModels.TrialDetail;
import uct8086.ai.eval.api.EvalApiModels.TrialSummary;
import uct8086.ai.eval.model.EvalRunRequest;
import uct8086.ai.eval.service.EvalRunService;

import java.util.List;

/**
 * REST API for the Agent Evaluation subsystem (v1). All endpoints require login and
 * use the existing unified error style from {@link GlobalExceptionHandler}.
 */
@RestController
@RequestMapping("/api/eval")
public class EvalController {

    private final EvalRunService evalRunService;

    public EvalController(EvalRunService evalRunService) {
        this.evalRunService = evalRunService;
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
}
