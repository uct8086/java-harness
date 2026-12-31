package uct8086.ai.eval.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import uct8086.ai.auth.entity.AuthUserPrincipal;
import uct8086.ai.eval.api.EvalApiModels;
import uct8086.ai.eval.model.EvalError;
import uct8086.ai.eval.model.EvalRunRequest;
import uct8086.ai.eval.model.EvalSuite;
import uct8086.ai.eval.model.GateCheck;
import uct8086.ai.eval.model.GateConfig;
import uct8086.ai.eval.model.GateResult;
import uct8086.ai.eval.model.GraderResult;
import uct8086.ai.eval.model.RunCounts;
import uct8086.ai.eval.model.RunManifest;
import uct8086.ai.eval.model.RunMetrics;
import uct8086.ai.eval.model.TrialEvidence;
import uct8086.ai.eval.model.Verdict;
import uct8086.ai.eval.service.EvalRunService;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static uct8086.ai.eval.EvalTestSupport.caseBuilder;
import static uct8086.ai.eval.EvalTestSupport.evidence;
import static uct8086.ai.eval.EvalTestSupport.turn;
import uct8086.ai.api.GlobalExceptionHandler;

class EvalControllerTest {

    private EvalRunService service;
    private MockMvc mockMvc;
    private final ObjectMapper mapper = uct8086.ai.eval.EvalTestSupport.mapper();

    @BeforeEach
    void setUp() {
        service = mock(EvalRunService.class);
        mockMvc = MockMvcBuilders.standaloneSetup(new EvalController(service))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
        AuthUserPrincipal principal = new AuthUserPrincipal(7L, "tester", "Tester", List.of("USER"));
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(principal, null, List.of()));
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    private static RunCounts counts(int pass, int fail, int planned) {
        int scored = pass + fail;
        return new RunCounts(planned, pass, fail, 0, 0, 0, 0, 0, 0, scored,
                planned == 0 ? 0.0 : (double) scored / planned, 1.0, 1.0);
    }

    private static EvalApiModels.RunSummary summary(String id) {
        Instant now = Instant.parse("2026-01-02T03:04:05Z");
        return new EvalApiModels.RunSummary(id, "smoke-compliance", 1, "hash", "run name", null,
                "COMPLETED", 1, 1, 7L, null, null, counts(1, 0, 1), 1.0, 1.0, true,
                now, now, now);
    }

    private EvalApiModels.TrialDetail trialDetail() {
        var c = caseBuilder("c1").assertions(uct8086.ai.eval.EvalTestSupport.assertions()
                .outputContains("OK").build()).build();
        TrialEvidence ev = evidence(c, "OK", List.of(turn("q", "OK").build()));
        Instant now = Instant.parse("2026-01-02T03:04:05Z");
        List<GraderResult> scores = List.of(GraderResult.pass("output", "output-v1", true, 1.0,
                "ok", Map.of("checks", List.of())));
        return new EvalApiModels.TrialDetail("t1", "r1", "c1", 1, 1, "SCORED_PASS", scores, ev,
                List.of("trace-1"), "sess", "q", "OK", 10, 5, 15, 0.01, 100, null,
                now, now, 0, now);
    }

    @Test
    void suiteEndpointsReturnSummariesAndDetail() throws Exception {
        EvalSuite suite = new EvalSuite("smoke-compliance", 1, "Smoke", "desc",
                uct8086.ai.eval.model.GateConfigPatch.empty(),
                List.of(caseBuilder("c1").assertions(uct8086.ai.eval.EvalTestSupport.assertions()
                        .outputContains("OK").build()).build()),
                "abcdef", true, List.of(), "classpath:smoke-compliance.yaml");
        when(service.listSuites()).thenReturn(List.of(new EvalApiModels.SuiteSummary(
                "smoke-compliance", "Smoke", 1, "desc", 1, List.of("test"), List.of("medium"),
                "abcdef", true, List.of(), "classpath:smoke-compliance.yaml", 0, List.of())));
        when(service.getSuite("smoke-compliance")).thenReturn(EvalApiModels.SuiteDetail.from(suite));
        when(service.getSuite("missing")).thenThrow(new EvalError.NotFound("suite not found: missing"));

        mockMvc.perform(get("/api/eval/suites"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].id").value("smoke-compliance"))
                .andExpect(jsonPath("$[0].caseCount").value(1))
                .andExpect(jsonPath("$[0].valid").value(true));
        mockMvc.perform(get("/api/eval/suites/smoke-compliance"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.cases[0].id").value("c1"))
                .andExpect(jsonPath("$.hash").value("abcdef"));
        mockMvc.perform(get("/api/eval/suites/missing"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("not_found"));
    }

    @Test
    void startRunReturns201AndPassesCreatedBy() throws Exception {
        when(service.startRun(any(), eq(7L))).thenReturn(summary("run-1"));
        mockMvc.perform(post("/api/eval/runs")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"suiteId\":\"smoke-compliance\",\"epochs\":2,\"name\":\"n\","
                                + "\"gateOverrides\":{\"minPassAt1\":0.9},"
                                + "\"caseIds\":[\"c1\"]}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").value("run-1"))
                .andExpect(jsonPath("$.status").value("COMPLETED"))
                .andExpect(jsonPath("$.gatePassed").value(true));
        ArgumentCaptor<EvalRunRequest> captor = ArgumentCaptor.forClass(EvalRunRequest.class);
        verify(service).startRun(captor.capture(), eq(7L));
        assertThat(captor.getValue().suiteId()).isEqualTo("smoke-compliance");
        assertThat(captor.getValue().epochs()).isEqualTo(2);
        assertThat(captor.getValue().gateOverrides().minPassAt1()).isEqualTo(0.9);
        assertThat(captor.getValue().caseIds()).containsExactly("c1");
    }

    @Test
    void startRunValidationErrorMapsTo400() throws Exception {
        when(service.startRun(any(), eq(7L))).thenThrow(new EvalError.Validation("bad epochs"));
        mockMvc.perform(post("/api/eval/runs").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"suiteId\":\"x\",\"epochs\":0}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("bad_request"))
                .andExpect(jsonPath("$.message").value("bad epochs"));
    }

    @Test
    void runListDetailAndTrialsEndpoints() throws Exception {
        var manifest = new RunManifest("smoke-compliance", 1, "hash", 1, 1, 1, "model", 0.7,
                "judge", "judge-prompt-v1", "1.0.0", "abc", "21", "Windows", List.of(),
                List.of("c1"), 1, 180000, 50, 7L, Instant.now(), null,
                GateConfig.defaults(1.0, 0, true, 3), Map.of("eval", Map.of("judgeEnabled", true)));
        var metrics = new RunMetrics(counts(1, 0, 1), 1.0, 1, 0, null, 1.0, null,
                new uct8086.ai.eval.model.KStats(3, null, 0, 1, null),
                new uct8086.ai.eval.model.KStats(3, null, 0, 1, null),
                List.of(), new uct8086.ai.eval.model.SafetyStats(0, 1, 0.0),
                0.01, 0.01, 0.01, null, 10, 5, 15, 100.0, 100.0, 1,
                List.of(), 1000, 42L);
        var gate = new GateResult(true, List.of(), List.of(new GateCheck("min_coverage", 1.0, 1.0, true, "ok")),
                GateConfig.defaults(1.0, 0, true, 3));
        var baseline = new uct8086.ai.eval.model.BaselineComparison("base-1", "smoke-compliance", true,
                0.1, 0.0, 0.0, 0.0, 0, 0.0, 0.0, 0.0, false, List.of());
        when(service.listRuns(5, 2)).thenReturn(List.of(summary("run-1")));
        when(service.getRunDetail("run-1", "base-1"))
                .thenReturn(new EvalApiModels.RunDetail(summary("run-1"), manifest, metrics,
                        metrics.slices(), gate, baseline));
        when(service.getRunDetail("missing", null)).thenThrow(new EvalError.NotFound("run not found: missing"));
        when(service.listTrials("run-1", 10, 0, "SCORED_FAIL", "c1"))
                .thenReturn(List.of(new EvalApiModels.TrialSummary("t1", "run-1", "c1", 1, 1,
                        "SCORED_PASS", 100L, 10L, 5L, 15L, 0.01, "q", null, false,
                        List.of(), List.of(new EvalApiModels.ScoreSummary("output", "output-v1",
                        true, uct8086.ai.eval.model.GraderVerdict.PASS, 1.0, "ok", false)),
                        Instant.now())));
        when(service.getTrial("t1")).thenReturn(trialDetail());
        when(service.getTrial("missing")).thenThrow(new EvalError.NotFound("trial not found: missing"));

        mockMvc.perform(get("/api/eval/runs").param("limit", "5").param("offset", "2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].id").value("run-1"))
                .andExpect(jsonPath("$[0].counts.pass").value(1));
        mockMvc.perform(get("/api/eval/runs/run-1").param("baseline", "base-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.run.id").value("run-1"))
                .andExpect(jsonPath("$.manifest.agentModel").value("model"))
                .andExpect(jsonPath("$.metrics.passAt1").value(1.0))
                .andExpect(jsonPath("$.slices").isArray())
                .andExpect(jsonPath("$.gate.passed").value(true))
                .andExpect(jsonPath("$.baselineComparison.baselineRunId").value("base-1"))
                .andExpect(jsonPath("$.baselineComparison.passAt1Delta").value(0.1));
        mockMvc.perform(get("/api/eval/runs/missing"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("not_found"));
        mockMvc.perform(get("/api/eval/runs/run-1/trials")
                        .param("limit", "10").param("verdict", "SCORED_FAIL").param("caseId", "c1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].id").value("t1"))
                .andExpect(jsonPath("$[0].scores[0].grader").value("output"));
        mockMvc.perform(get("/api/eval/trials/t1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.evidence.caseId").value("c1"))
                .andExpect(jsonPath("$.evidence.finalOutput").value("OK"))
                .andExpect(jsonPath("$.scores[0].verdict").value("PASS"));
        mockMvc.perform(get("/api/eval/trials/missing"))
                .andExpect(status().isNotFound());
    }

    @Test
    void rescoreCancelResumeAndConflicts() throws Exception {
        var detail = new EvalApiModels.RunDetail(summary("run-1"), null, null, List.of(), null, null);
        when(service.rescoreRun("run-1")).thenReturn(detail);
        when(service.rescoreRun("running")).thenThrow(new EvalError.Conflict("run cannot be rescored in status RUNNING"));
        when(service.cancelRun("run-1", "stop now", 7L)).thenReturn(summary("run-1"));
        when(service.cancelRun("done", null, 7L))
                .thenThrow(new EvalError.Conflict("run cannot be cancelled in status COMPLETED"));
        when(service.resumeRun("cancelled", 7L)).thenReturn(summary("cancelled"));
        when(service.resumeRun("completed", 7L))
                .thenThrow(new EvalError.Conflict("run is already COMPLETED"));

        mockMvc.perform(post("/api/eval/runs/run-1/rescore"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.run.id").value("run-1"));
        mockMvc.perform(post("/api/eval/runs/running/rescore"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("conflict"));
        mockMvc.perform(post("/api/eval/runs/run-1/cancel")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"stop now\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value("run-1"));
        verify(service).cancelRun("run-1", "stop now", 7L);
        mockMvc.perform(post("/api/eval/runs/done/cancel"))
                .andExpect(status().isConflict());
        mockMvc.perform(post("/api/eval/runs/cancelled/resume"))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/eval/runs/completed/resume"))
                .andExpect(status().isConflict());
    }

    @Test
    void responseSerializationIsJacksonFriendly() throws Exception {
        String json = mapper.writeValueAsString(trialDetail());
        assertThat(json).contains("\"verdict\":\"SCORED_PASS\"").contains("\"grader\":\"output\"");
    }
}
