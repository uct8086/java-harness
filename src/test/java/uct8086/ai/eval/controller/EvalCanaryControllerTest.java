package uct8086.ai.eval.controller;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import uct8086.ai.auth.entity.AuthUserPrincipal;
import uct8086.ai.eval.api.EvalCanaryModels.CanaryEventView;
import uct8086.ai.eval.api.EvalCanaryModels.CanaryStatus;
import uct8086.ai.eval.api.EvalCanaryModels.CanaryTriggerResult;
import uct8086.ai.eval.api.EvalApiModels.RunSummary;
import uct8086.ai.eval.api.EvalAccessInterceptor;
import uct8086.ai.eval.canary.EvalCanaryService;
import uct8086.ai.eval.model.EvalError;
import uct8086.ai.eval.model.RunCounts;
import uct8086.ai.eval.service.EvalAccessService;

import java.time.Instant;
import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import uct8086.ai.api.GlobalExceptionHandler;

class EvalCanaryControllerTest {

    private EvalCanaryService canaryService;
    private MockMvc mockMvc;
    private final Instant now = Instant.parse("2026-01-02T03:04:05Z");

    @BeforeEach
    void setUp() {
        canaryService = mock(EvalCanaryService.class);
        mockMvc = MockMvcBuilders.standaloneSetup(new EvalCanaryController(canaryService))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
        setPrincipal(7L, "mofete");
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    private static void setPrincipal(long id, String username) {
        AuthUserPrincipal principal = new AuthUserPrincipal(id, username, username, List.of("ROLE_EVAL"));
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(principal, null, List.of()));
    }

    private CanaryEventView eventView(long id, String runId) {
        return new CanaryEventView(id, runId, "smoke-compliance", "SCHEDULE", true,
                List.of("gate_failed"), "SENT", null, 0.5, false, now);
    }

    private CanaryStatus sampleStatus() {
        CanaryEventView event = eventView(3L, "run-3");
        return new CanaryStatus(true, "0 0 */6 * * *", "smoke-compliance", 1, true, "json",
                1800L, false, null, event, List.of(event));
    }

    private RunSummary runSummary(String runId) {
        RunCounts counts = new RunCounts(2, 2, 0, 0, 0, 0, 0, 0, 0, 2, 1.0, 1.0, 1.0);
        return new RunSummary(runId, "smoke-compliance", 1, "hash",
                "[CANARY] smoke-compliance 2026-01-02T03:04:05Z", "scheduled synthetic canary",
                "RUNNING", 1, 2, 42L, null, null, counts, null, 1.0, null, now, now, null);
    }

    @Test
    void statusEndpointReturnsConfigurationAndRecentEvents() throws Exception {
        when(canaryService.status()).thenReturn(sampleStatus());

        mockMvc.perform(get("/api/eval/canary/status"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").value(true))
                .andExpect(jsonPath("$.cron").value("0 0 */6 * * *"))
                .andExpect(jsonPath("$.suiteId").value("smoke-compliance"))
                .andExpect(jsonPath("$.epochs").value(1))
                .andExpect(jsonPath("$.webhookConfigured").value(true))
                .andExpect(jsonPath("$.alertFormat").value("json"))
                .andExpect(jsonPath("$.alertCooldownSeconds").value(1800))
                .andExpect(jsonPath("$.running").value(false))
                .andExpect(jsonPath("$.currentRunId").doesNotExist())
                .andExpect(jsonPath("$.lastEvent.id").value(3))
                .andExpect(jsonPath("$.lastEvent.alertTriggered").value(true))
                .andExpect(jsonPath("$.lastEvent.alertReasons[0]").value("gate_failed"))
                .andExpect(jsonPath("$.lastEvent.webhookStatus").value("SENT"))
                .andExpect(jsonPath("$.recentEvents[0].runId").value("run-3"));
    }

    @Test
    void manualTriggerReturnsAcceptedResultAndPassesOperator() throws Exception {
        when(canaryService.trigger("MANUAL", 7L))
                .thenReturn(new CanaryTriggerResult(true, runSummary("run-9")));

        mockMvc.perform(post("/api/eval/canary/run"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accepted").value(true))
                .andExpect(jsonPath("$.run.id").value("run-9"))
                .andExpect(jsonPath("$.run.status").value("RUNNING"))
                .andExpect(jsonPath("$.run.suiteId").value("smoke-compliance"));

        verify(canaryService).trigger("MANUAL", 7L);
    }

    @Test
    void conflictAndValidationErrorsMapTo409And400() throws Exception {
        doThrow(new EvalError.Conflict("Canary 正在运行"))
                .when(canaryService).trigger(any(), any());
        mockMvc.perform(post("/api/eval/canary/run"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("conflict"))
                .andExpect(jsonPath("$.message").value("Canary 正在运行"));

        doThrow(new EvalError.Validation("canary suite not found: missing"))
                .when(canaryService).trigger(any(), any());
        mockMvc.perform(post("/api/eval/canary/run"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("bad_request"))
                .andExpect(jsonPath("$.message").value("canary suite not found: missing"));
    }

    @Test
    void eventsEndpointUsesLimitAndPassesThrough() throws Exception {
        when(canaryService.listEvents(5)).thenReturn(List.of(eventView(1L, "run-1")));
        when(canaryService.listEvents(20)).thenReturn(List.of(eventView(2L, "run-2")));

        mockMvc.perform(get("/api/eval/canary/events").param("limit", "5"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].id").value(1))
                .andExpect(jsonPath("$[0].runId").value("run-1"))
                .andExpect(jsonPath("$[0].suiteId").value("smoke-compliance"))
                .andExpect(jsonPath("$[0].triggeredBy").value("SCHEDULE"))
                .andExpect(jsonPath("$[0].alertTriggered").value(true))
                .andExpect(jsonPath("$[0].alertReasons[0]").value("gate_failed"))
                .andExpect(jsonPath("$[0].webhookStatus").value("SENT"))
                .andExpect(jsonPath("$[0].passAt1").value(0.5))
                .andExpect(jsonPath("$[0].gatePassed").value(false))
                .andExpect(jsonPath("$[0].createdAt").value("2026-01-02T03:04:05Z"));
        verify(canaryService).listEvents(5);

        mockMvc.perform(get("/api/eval/canary/events"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].runId").value("run-2"));
        verify(canaryService).listEvents(20);
    }

    @Test
    void canaryPathsAreGuardedByEvalAccessInterceptor() throws Exception {
        EvalAccessService accessService = mock(EvalAccessService.class);
        when(accessService.canEvaluate("Cruise")).thenReturn(false);
        when(accessService.canEvaluate("mofete")).thenReturn(true);
        when(canaryService.status()).thenReturn(sampleStatus());
        MockMvc guarded = MockMvcBuilders.standaloneSetup(new EvalCanaryController(canaryService))
                .addInterceptors(new EvalAccessInterceptor(accessService))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();

        setPrincipal(9L, "Cruise");
        guarded.perform(get("/api/eval/canary/status"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("forbidden"))
                .andExpect(jsonPath("$.message").value("仅评测专用用户可使用评测功能"));

        setPrincipal(1L, "mofete");
        guarded.perform(get("/api/eval/canary/status"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.suiteId").value("smoke-compliance"));

        SecurityContextHolder.clearContext();
        guarded.perform(get("/api/eval/canary/status"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error").value("unauthorized"));
    }
}
