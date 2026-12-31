package uct8086.ai.eval.controller;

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
import uct8086.ai.eval.api.EvalAccessInterceptor;
import uct8086.ai.eval.api.EvalApiModels;
import uct8086.ai.eval.model.EvalError;
import uct8086.ai.eval.model.EvalRunRequest;
import uct8086.ai.eval.model.RunCounts;
import uct8086.ai.eval.service.EvalAccessService;
import uct8086.ai.eval.service.EvalRunService;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import uct8086.ai.api.GlobalExceptionHandler;

/** P2-A: /api/eval/experiments and single-run override request fields. */
class EvalExperimentControllerTest {

    private EvalRunService service;
    private MockMvc mockMvc;
    private final Instant now = Instant.parse("2026-01-02T03:04:05Z");

    @BeforeEach
    void setUp() {
        service = mock(EvalRunService.class);
        mockMvc = MockMvcBuilders.standaloneSetup(new EvalController(service))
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

    private EvalApiModels.RunSummary summary(String runId, String variantName) {
        RunCounts counts = new RunCounts(1, 1, 0, 0, 0, 0, 0, 0, 0, 1, 1.0, 1.0, 1.0);
        return new EvalApiModels.RunSummary(runId, "smoke-compliance", 1, "hash", "exp · " + variantName,
                "note", "COMPLETED", 1, 1, 7L, null, null, counts, 1.0, 1.0, true,
                now, now, now, "exp-1", "exp-1", variantName);
    }

    private EvalApiModels.ExperimentView sampleView() {
        EvalApiModels.ExperimentVariant variant = new EvalApiModels.ExperimentVariant(
                "candidate", "model-a", "judge-a", 0.2, "Be brief.", "pe-v2", "note");
        EvalApiModels.ExperimentRun run = new EvalApiModels.ExperimentRun(
                "run-1", "candidate", variant, "COMPLETED", summary("run-1", "candidate"),
                null, List.of(), null, null);
        return new EvalApiModels.ExperimentView("exp-1", "exp-1", "smoke-compliance", 1,
                "note", null, now, "COMPLETED", List.of(run));
    }

    @Test
    void startExperimentEndpointReturns201AndPassesCreatedBy() throws Exception {
        when(service.startExperiment(any(), eq(7L))).thenReturn(sampleView());

        mockMvc.perform(post("/api/eval/experiments")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"exp-1\",\"suiteId\":\"smoke-compliance\",\"epochs\":1,"
                                + "\"variants\":[{\"name\":\"candidate\",\"agentModel\":\"model-a\","
                                + "\"judgeModel\":\"judge-a\",\"temperature\":0.2,"
                                + "\"systemPromptSuffix\":\"Be brief.\",\"promptVariant\":\"pe-v2\"}]}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.experimentId").value("exp-1"))
                .andExpect(jsonPath("$.name").value("exp-1"))
                .andExpect(jsonPath("$.suiteId").value("smoke-compliance"))
                .andExpect(jsonPath("$.runs[0].runId").value("run-1"))
                .andExpect(jsonPath("$.runs[0].variantName").value("candidate"))
                .andExpect(jsonPath("$.runs[0].variant.agentModel").value("model-a"))
                .andExpect(jsonPath("$.runs[0].status").value("COMPLETED"))
                .andExpect(jsonPath("$.runs[0].run.experimentId").value("exp-1"))
                .andExpect(jsonPath("$.runs[0].run.variantName").value("candidate"));

        ArgumentCaptor<EvalApiModels.ExperimentRequest> captor =
                ArgumentCaptor.forClass(EvalApiModels.ExperimentRequest.class);
        verify(service).startExperiment(captor.capture(), eq(7L));
        EvalApiModels.ExperimentRequest request = captor.getValue();
        assertThat(request.name()).isEqualTo("exp-1");
        assertThat(request.variants()).hasSize(1);
        assertThat(request.variants().get(0).agentModel()).isEqualTo("model-a");
        assertThat(request.variants().get(0).temperature()).isEqualTo(0.2);
    }

    @Test
    void getAndListExperimentEndpointsAndErrors() throws Exception {
        when(service.getExperiment("exp-1")).thenReturn(sampleView());
        when(service.getExperiment("missing")).thenThrow(new EvalError.NotFound("experiment not found: missing"));
        when(service.listExperiments("smoke-compliance")).thenReturn(List.of(
                new EvalApiModels.ExperimentSummary("exp-1", "exp-1", "smoke-compliance",
                        "COMPLETED", 2, now)));

        mockMvc.perform(get("/api/eval/experiments/exp-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.experimentId").value("exp-1"))
                .andExpect(jsonPath("$.runs[0].variantName").value("candidate"));
        mockMvc.perform(get("/api/eval/experiments/missing"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("not_found"));
        mockMvc.perform(get("/api/eval/experiments").param("suiteId", "smoke-compliance"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].experimentId").value("exp-1"))
                .andExpect(jsonPath("$[0].runCount").value(2));
    }

    @Test
    void experimentValidationErrorMapsTo400() throws Exception {
        when(service.startExperiment(any(), eq(7L)))
                .thenThrow(new EvalError.Validation("duplicate variant name: v1"));
        mockMvc.perform(post("/api/eval/experiments")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"suiteId\":\"smoke-compliance\",\"variants\":[{\"name\":\"v1\"}]}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("bad_request"))
                .andExpect(jsonPath("$.message").value("duplicate variant name: v1"));
    }

    @Test
    void experimentsAreGuardedByEvalAccessInterceptor() throws Exception {
        EvalAccessService accessService = mock(EvalAccessService.class);
        when(accessService.canEvaluate("Cruise")).thenReturn(false);
        when(accessService.canEvaluate("mofete")).thenReturn(true);
        when(service.listExperiments(null)).thenReturn(List.of());
        MockMvc guarded = MockMvcBuilders.standaloneSetup(new EvalController(service))
                .addInterceptors(new EvalAccessInterceptor(accessService))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();

        setPrincipal(9L, "Cruise");
        guarded.perform(get("/api/eval/experiments"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("forbidden"));
        setPrincipal(7L, "mofete");
        guarded.perform(get("/api/eval/experiments"))
                .andExpect(status().isOk());
        SecurityContextHolder.clearContext();
        guarded.perform(get("/api/eval/experiments"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void startRunRequestAcceptsOverrideFields() throws Exception {
        EvalApiModels.RunSummary summary = summary("run-1", "variant-a");
        when(service.startRun(any(), eq(7L))).thenReturn(summary);
        mockMvc.perform(post("/api/eval/runs")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"suiteId\":\"smoke-compliance\",\"epochs\":1,"
                                + "\"agentModel\":\"model-x\",\"judgeModel\":\"judge-y\","
                                + "\"temperature\":0.15,\"systemPromptSuffix\":\"Cite sources.\","
                                + "\"promptVariant\":\"pe-v1\",\"variantName\":\"variant-a\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.variantName").value("variant-a"));
        ArgumentCaptor<EvalRunRequest> captor = ArgumentCaptor.forClass(EvalRunRequest.class);
        verify(service).startRun(captor.capture(), eq(7L));
        EvalRunRequest request = captor.getValue();
        assertThat(request.agentModel()).isEqualTo("model-x");
        assertThat(request.judgeModel()).isEqualTo("judge-y");
        assertThat(request.temperature()).isEqualTo(0.15);
        assertThat(request.systemPromptSuffix()).isEqualTo("Cite sources.");
        assertThat(request.promptVariant()).isEqualTo("pe-v1");
        assertThat(request.variantName()).isEqualTo("variant-a");
    }
}
