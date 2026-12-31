package uct8086.ai.eval.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import uct8086.ai.auth.service.CurrentUser;
import uct8086.ai.eval.api.EvalCanaryModels.CanaryEventView;
import uct8086.ai.eval.api.EvalCanaryModels.CanaryStatus;
import uct8086.ai.eval.api.EvalCanaryModels.CanaryTriggerResult;
import uct8086.ai.eval.canary.EvalCanaryService;

import java.util.List;
import uct8086.ai.api.GlobalExceptionHandler;

/**
 * B2 canary REST API ({@code /api/eval/canary/*}). Every path is automatically guarded by
 * {@code EvalAccessInterceptor} (allow-listed eval users only; 401 unauthenticated /
 * 403 non-eval user); errors use the shared {@code EvalError} + {@code GlobalExceptionHandler}
 * contract (409 conflict when a canary is already running, 400 validation).
 */
@RestController
@RequestMapping("/api/eval/canary")
public class EvalCanaryController {

    private final EvalCanaryService canaryService;

    public EvalCanaryController(EvalCanaryService canaryService) {
        this.canaryService = canaryService;
    }

    @GetMapping("/status")
    public CanaryStatus status() {
        return canaryService.status();
    }

    @PostMapping("/run")
    public CanaryTriggerResult trigger() {
        Long operatorUserId = CurrentUser.requireId();
        return canaryService.trigger(EvalCanaryService.TRIGGER_MANUAL, operatorUserId);
    }

    @GetMapping("/events")
    public List<CanaryEventView> events(@RequestParam(defaultValue = "20") int limit) {
        return canaryService.listEvents(limit);
    }
}
