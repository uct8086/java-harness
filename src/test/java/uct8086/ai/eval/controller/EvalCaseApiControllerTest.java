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
import uct8086.ai.eval.EvalTestSupport;
import uct8086.ai.eval.api.EvalApiModels;
import uct8086.ai.eval.api.EvalApiModels.CustomCaseView;
import uct8086.ai.eval.api.EvalApiModels.DraftRedaction;
import uct8086.ai.eval.api.EvalApiModels.DraftSource;
import uct8086.ai.eval.api.EvalApiModels.EvalCaseDraft;
import uct8086.ai.eval.api.EvalApiModels.EvalCaseDraftRequest;
import uct8086.ai.eval.api.EvalApiModels.SaveCustomCaseRequest;
import uct8086.ai.eval.model.EvalCase;
import uct8086.ai.eval.model.EvalError;
import uct8086.ai.eval.model.EvalSuite;
import uct8086.ai.eval.model.GateConfigPatch;
import uct8086.ai.eval.service.EvalCaseDraftService;
import uct8086.ai.eval.service.EvalCustomCaseService;
import uct8086.ai.eval.service.EvalCustomCaseService.SourceMeta;
import uct8086.ai.eval.service.EvalRunService;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static uct8086.ai.eval.EvalTestSupport.caseBuilder;
import uct8086.ai.api.GlobalExceptionHandler;

class EvalCaseApiControllerTest {

    private EvalRunService runService;
    private EvalCaseDraftService draftService;
    private EvalCustomCaseService customCaseService;
    private MockMvc mockMvc;
    private final ObjectMapper mapper = EvalTestSupport.mapper();

    @BeforeEach
    void setUp() {
        runService = mock(EvalRunService.class);
        draftService = mock(EvalCaseDraftService.class);
        customCaseService = mock(EvalCustomCaseService.class);
        mockMvc = MockMvcBuilders.standaloneSetup(
                        new EvalController(runService, draftService, customCaseService))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
        AuthUserPrincipal principal = new AuthUserPrincipal(9L, "mofete", "评测专用账号",
                List.of("ROLE_EVAL"));
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(principal, null, List.of()));
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    private EvalCase draftCase() {
        return caseBuilder("regression-abc12345")
                .category("regression")
                .assertions(EvalTestSupport.assertions()
                        .noClarification(true)
                        .outputNotContains("哪家公司", "指的是哪一项")
                        .build())
                .rubric("准确回答用户问题，不反问已有明确上下文的追问")
                .build();
    }

    private EvalCaseDraft sampleDraft() {
        return new EvalCaseDraft("custom-cases", draftCase(),
                new DraftRedaction(Map.of("EMAIL", 1, "PHONE", 0), 1),
                new DraftSource("trial", "trial-1", "trace-1", "sess-1", "SCORED_FAIL",
                        true, List.of("memory_search"), "resolved", false));
    }

    private CustomCaseView sampleView() {
        Instant now = Instant.parse("2026-01-02T03:04:05Z");
        return new CustomCaseView("custom-cases", "regression-abc12345", 1, true,
                "trace-1", "sess-1", "trial-1", 9L, now, now, draftCase());
    }

    private String caseJson() throws Exception {
        return mapper.writeValueAsString(draftCase());
    }

    // ========== draft ==========

    @Test
    void draftEndpointReturnsDraftAndPassesOperator() throws Exception {
        when(draftService.generate(any(EvalCaseDraftRequest.class), eq("mofete")))
                .thenReturn(sampleDraft());

        mockMvc.perform(post("/api/eval/cases/draft")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"trialId\":\"trial-1\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.suggestedSuiteId").value("custom-cases"))
                .andExpect(jsonPath("$.case.id").value("regression-abc12345"))
                .andExpect(jsonPath("$.case.assertions.noClarification").value(true))
                .andExpect(jsonPath("$.redaction.total").value(1))
                .andExpect(jsonPath("$.redaction.counts.EMAIL").value(1))
                .andExpect(jsonPath("$.source.type").value("trial"))
                .andExpect(jsonPath("$.source.trialId").value("trial-1"))
                .andExpect(jsonPath("$.source.observedClarification").value(true))
                .andExpect(jsonPath("$.source.observedTools[0]").value("memory_search"));

        ArgumentCaptor<EvalCaseDraftRequest> captor = ArgumentCaptor.forClass(EvalCaseDraftRequest.class);
        verify(draftService).generate(captor.capture(), eq("mofete"));
        assertThat(captor.getValue().trialId()).isEqualTo("trial-1");
    }

    @Test
    void draftEndpointMapsValidationAndNotFoundErrors() throws Exception {
        when(draftService.generate(isNull(), eq("mofete")))
                .thenThrow(new EvalError.Validation("trialId、traceId、sessionId 至少提供一个"));
        mockMvc.perform(post("/api/eval/cases/draft"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("bad_request"))
                .andExpect(jsonPath("$.message").value("trialId、traceId、sessionId 至少提供一个"));

        when(draftService.generate(any(EvalCaseDraftRequest.class), eq("mofete")))
                .thenThrow(new EvalError.NotFound("trace not found: t-x"));
        mockMvc.perform(post("/api/eval/cases/draft")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"traceId\":\"t-x\"}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("not_found"))
                .andExpect(jsonPath("$.message").value("trace not found: t-x"));
    }

    // ========== custom cases ==========

    @Test
    void saveCustomCaseEndpointReturns201AndPassesSourceMeta() throws Exception {
        when(customCaseService.save(eq(9L), eq("custom-cases"), any(EvalCase.class),
                any(SourceMeta.class), eq(true))).thenReturn(sampleView());

        mockMvc.perform(post("/api/eval/cases")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"suiteId\":\"custom-cases\",\"case\":" + caseJson()
                                + ",\"sourceTraceId\":\"trace-1\",\"sourceSessionId\":\"sess-1\","
                                + "\"sourceTrialId\":\"trial-1\",\"overwrite\":true}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.suiteId").value("custom-cases"))
                .andExpect(jsonPath("$.caseId").value("regression-abc12345"))
                .andExpect(jsonPath("$.version").value(1))
                .andExpect(jsonPath("$.enabled").value(true))
                .andExpect(jsonPath("$.case.id").value("regression-abc12345"))
                .andExpect(jsonPath("$.sourceTraceId").value("trace-1"))
                .andExpect(jsonPath("$.sourceTrialId").value("trial-1"));

        ArgumentCaptor<EvalCase> caseCaptor = ArgumentCaptor.forClass(EvalCase.class);
        ArgumentCaptor<SourceMeta> sourceCaptor = ArgumentCaptor.forClass(SourceMeta.class);
        verify(customCaseService).save(eq(9L), eq("custom-cases"), caseCaptor.capture(),
                sourceCaptor.capture(), eq(true));
        assertThat(caseCaptor.getValue().id()).isEqualTo("regression-abc12345");
        assertThat(sourceCaptor.getValue().traceId()).isEqualTo("trace-1");
        assertThat(sourceCaptor.getValue().sessionId()).isEqualTo("sess-1");
        assertThat(sourceCaptor.getValue().trialId()).isEqualTo("trial-1");
    }

    @Test
    void saveCustomCaseEndpointMapsConflictAndValidation() throws Exception {
        when(customCaseService.save(eq(9L), any(), any(), any(), eq(false)))
                .thenThrow(new EvalError.Conflict("自定义用例已存在"));
        mockMvc.perform(post("/api/eval/cases")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"case\":" + caseJson() + "}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("conflict"));

        when(customCaseService.save(eq(9L), any(), any(), any(), eq(false)))
                .thenThrow(new EvalError.Validation("用例校验失败"));
        mockMvc.perform(post("/api/eval/cases")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"case\":" + caseJson() + "}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("bad_request"));

        mockMvc.perform(post("/api/eval/cases").contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("请求体不能为空"));
    }

    @Test
    void updateCustomCaseEndpointUsesPathIdAndQuerySuite() throws Exception {
        when(customCaseService.update(eq(9L), eq("custom-cases"), eq("regression-abc12345"),
                any(EvalCase.class), any(SourceMeta.class))).thenReturn(sampleView());

        mockMvc.perform(put("/api/eval/cases/regression-abc12345")
                        .param("suiteId", "custom-cases")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"case\":" + caseJson() + ",\"sourceTraceId\":\"trace-1\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.caseId").value("regression-abc12345"))
                .andExpect(jsonPath("$.case.id").value("regression-abc12345"));
        verify(customCaseService).update(eq(9L), eq("custom-cases"), eq("regression-abc12345"),
                any(EvalCase.class), eq(new SourceMeta("trace-1", null, null)));

        when(customCaseService.update(eq(9L), isNull(), eq("missing"),
                any(EvalCase.class), any(SourceMeta.class)))
                .thenThrow(new EvalError.NotFound("自定义用例不存在"));
        mockMvc.perform(put("/api/eval/cases/missing")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"case\":" + caseJson() + "}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("not_found"));
    }

    @Test
    void deleteCustomCaseEndpointReturnsDeletedOr404() throws Exception {
        when(customCaseService.delete("custom-cases", "regression-abc12345")).thenReturn(true);
        mockMvc.perform(delete("/api/eval/cases/regression-abc12345")
                        .param("suiteId", "custom-cases"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.deleted").value(true));

        when(customCaseService.delete("custom-cases", "missing")).thenReturn(false);
        mockMvc.perform(delete("/api/eval/cases/missing"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("not_found"))
                .andExpect(jsonPath("$.message").value("自定义用例不存在：suiteId=custom-cases, caseId=missing"));
    }

    @Test
    void listCustomCasesEndpointReturnsViews() throws Exception {
        when(customCaseService.list("custom-cases")).thenReturn(List.of(sampleView()));
        when(customCaseService.list(isNull())).thenReturn(List.of(sampleView()));

        mockMvc.perform(get("/api/eval/cases").param("suiteId", "custom-cases"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].suiteId").value("custom-cases"))
                .andExpect(jsonPath("$[0].caseId").value("regression-abc12345"))
                .andExpect(jsonPath("$[0].version").value(1))
                .andExpect(jsonPath("$[0].createdBy").value(9))
                .andExpect(jsonPath("$[0].case.id").value("regression-abc12345"));
        verify(customCaseService).list("custom-cases");

        mockMvc.perform(get("/api/eval/cases"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].caseId").value("regression-abc12345"));
        verify(customCaseService).list(isNull());
    }

    @Test
    void suiteSummaryAndDetailExposeCustomCaseFields() throws Exception {
        EvalCase c1 = draftCase();
        EvalSuite suite = new EvalSuite("custom-cases", 1, "自定义回归用例", "desc",
                GateConfigPatch.empty(), List.of(c1), "hash123", true, List.of(), "custom",
                uct8086.ai.eval.model.EvalFixture.empty(), 1, List.of(c1.id()));
        when(runService.listSuites()).thenReturn(List.of(new EvalApiModels.SuiteSummary(
                "custom-cases", "自定义回归用例", 1, "desc", 1, List.of("regression"),
                List.of("medium"), "hash123", true, List.of(), "custom", 1, List.of(c1.id()))));
        when(runService.getSuite("custom-cases")).thenReturn(EvalApiModels.SuiteDetail.from(suite));

        mockMvc.perform(get("/api/eval/suites"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].customCaseCount").value(1))
                .andExpect(jsonPath("$[0].customCaseIds[0]").value("regression-abc12345"))
                .andExpect(jsonPath("$[0].source").value("custom"));
        mockMvc.perform(get("/api/eval/suites/custom-cases"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.customCaseCount").value(1))
                .andExpect(jsonPath("$.customCaseIds[0]").value("regression-abc12345"))
                .andExpect(jsonPath("$.cases[0].id").value("regression-abc12345"));

        // request DTO binding sanity for the documented JSON contract
        SaveCustomCaseRequest parsed = mapper.readValue(
                "{\"suiteId\":\"smoke\",\"case\":" + caseJson()
                        + ",\"sourceTraceId\":\"tr\",\"overwrite\":true}",
                SaveCustomCaseRequest.class);
        assertThat(parsed.suiteId()).isEqualTo("smoke");
        assertThat(parsed.caseDef().id()).isEqualTo("regression-abc12345");
        assertThat(parsed.sourceTraceId()).isEqualTo("tr");
        assertThat(parsed.overwrite()).isTrue();
    }
}
