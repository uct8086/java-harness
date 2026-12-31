package uct8086.ai.eval.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import uct8086.ai.auth.entity.AuthUserPrincipal;
import uct8086.ai.eval.api.EvalJudgeReviewModels.CalibrationReport;
import uct8086.ai.eval.api.EvalJudgeReviewModels.CalibrationSlice;
import uct8086.ai.eval.api.EvalJudgeReviewModels.ConfusionMatrix;
import uct8086.ai.eval.api.EvalJudgeReviewModels.DeleteJudgeReviewResponse;
import uct8086.ai.eval.api.EvalJudgeReviewModels.JudgeReviewRequest;
import uct8086.ai.eval.api.EvalJudgeReviewModels.JudgeReviewView;
import uct8086.ai.eval.model.EvalError;
import uct8086.ai.eval.service.EvalJudgeReviewService;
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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import uct8086.ai.api.GlobalExceptionHandler;

/** Controller contract tests for judge review + calibration endpoints (mocked service). */
class EvalJudgeReviewControllerTest {

    private EvalJudgeReviewService reviewService;
    private MockMvc mockMvc;
    private final ObjectMapper mapper = uct8086.ai.eval.EvalTestSupport.mapper();

    @BeforeEach
    void setUp() {
        EvalRunService runService = mock(EvalRunService.class);
        reviewService = mock(EvalJudgeReviewService.class);
        mockMvc = MockMvcBuilders.standaloneSetup(
                        new EvalController(runService, null, null, reviewService))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
        AuthUserPrincipal principal = new AuthUserPrincipal(7L, "mofete", "评测账号", List.of("ROLE_EVAL"));
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(principal, null, List.of()));
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    private static JudgeReviewView view() {
        Instant now = Instant.parse("2026-01-02T03:04:05Z");
        return new JudgeReviewView("rev-1", "t1", "r1", "suite-1", "case-a", 1, 7L, "mofete",
                true, 0.9, "ok", "PASS", true, "llm-judge", true, now, now);
    }

    private static CalibrationReport report() {
        ConfusionMatrix matrix = new ConfusionMatrix(1, 2, 1, 1, 1, 2, 1, 1, 5);
        CalibrationSlice math = new CalibrationSlice("category", "math", 2, 2, 0, 2, 2, 0, 0,
                1.0, 1.0, 2, 0, new ConfusionMatrix(1, 1, 0, 0, 1, 1, 0, 0, 2),
                1.0, 1.0, 0.5, 0.5, Map.of("llm-judge", 2));
        CalibrationSlice lowRisk = new CalibrationSlice("risk", "low", 2, 2, 0, 2, 2, 0, 0,
                1.0, 1.0, 2, 0, new ConfusionMatrix(1, 1, 0, 0, 1, 1, 0, 0, 2),
                1.0, 1.0, 0.5, 0.5, Map.of("llm-judge", 2));
        return new CalibrationReport("suite-1", "r1", 7, 6, 1, 6, 5, 1, 1,
                5.0 / 6.0, 6.0 / 7.0, 5, 1, 1, matrix, 0.6, 0.1666666667, 0.4, 0.4,
                Map.of("llm-judge", 4, "trial-verdict-fallback", 1),
                List.of(math), List.of(lowRisk), Instant.parse("2026-01-02T03:04:05Z"));
    }

    @Test
    void saveGetAndDeleteJudgeReviewUseCurrentUser() throws Exception {
        when(reviewService.saveReview(eq("t1"), any(JudgeReviewRequest.class), eq(7L), eq("mofete")))
                .thenReturn(view());
        when(reviewService.getReview("t1")).thenReturn(view());
        when(reviewService.deleteReview("t1", 7L, "mofete"))
                .thenReturn(new DeleteJudgeReviewResponse(true));

        mockMvc.perform(post("/api/eval/trials/t1/judge-review")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"humanPass\":true,\"humanScore\":0.9,\"note\":\"ok\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value("rev-1"))
                .andExpect(jsonPath("$.trialId").value("t1"))
                .andExpect(jsonPath("$.humanPass").value(true))
                .andExpect(jsonPath("$.judgePass").value(true))
                .andExpect(jsonPath("$.judgeSource").value("llm-judge"))
                .andExpect(jsonPath("$.agreesWithJudge").value(true));
        verify(reviewService).saveReview(eq("t1"), any(JudgeReviewRequest.class), eq(7L), eq("mofete"));

        mockMvc.perform(get("/api/eval/trials/t1/judge-review"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.reviewerUsername").value("mofete"))
                .andExpect(jsonPath("$.judgeVerdict").value("PASS"));

        mockMvc.perform(delete("/api/eval/trials/t1/judge-review"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.deleted").value(true));
        verify(reviewService).deleteReview("t1", 7L, "mofete");
    }

    @Test
    void reviewEndpointsMapValidationNotFoundAndBodyErrors() throws Exception {
        when(reviewService.saveReview(eq("bad"), any(), eq(7L), eq("mofete")))
                .thenThrow(new EvalError.Validation("humanPass is required (true/false)"));
        when(reviewService.getReview("missing")).thenThrow(new EvalError.NotFound("trial not found: missing"));
        when(reviewService.deleteReview("missing", 7L, "mofete"))
                .thenThrow(new EvalError.NotFound("trial judge review not found: missing"));

        mockMvc.perform(post("/api/eval/trials/bad/judge-review")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"humanPass\":null}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("bad_request"))
                .andExpect(jsonPath("$.message").value("humanPass is required (true/false)"));
        mockMvc.perform(post("/api/eval/trials/bad/judge-review")
                        .contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isBadRequest());
        mockMvc.perform(get("/api/eval/trials/missing/judge-review"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("not_found"));
        mockMvc.perform(delete("/api/eval/trials/missing/judge-review"))
                .andExpect(status().isNotFound());
    }

    @Test
    void calibrationEndpointPassesFiltersAndSerializesMetrics() throws Exception {
        when(reviewService.calibration(null, "r1")).thenReturn(report());
        when(reviewService.calibration("suite-1", null)).thenReturn(report());
        when(reviewService.calibration(null, null))
                .thenThrow(new EvalError.Validation("suiteId 或 runId 必填（至少提供一个筛选条件）"));

        mockMvc.perform(get("/api/eval/calibration").param("runId", "r1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.suiteId").value("suite-1"))
                .andExpect(jsonPath("$.runId").value("r1"))
                .andExpect(jsonPath("$.reviewedCount").value(6))
                .andExpect(jsonPath("$.coverage").value(5.0 / 6.0))
                .andExpect(jsonPath("$.agreementRate").value(0.6))
                .andExpect(jsonPath("$.cohenKappa").value(0.1666666667))
                .andExpect(jsonPath("$.confusionMatrix.truePositive").value(1))
                .andExpect(jsonPath("$.confusionMatrix.falsePositive").value(1))
                .andExpect(jsonPath("$.judgeSourceCounts.llm-judge").value(4))
                .andExpect(jsonPath("$.byCategory[0].value").value("math"))
                .andExpect(jsonPath("$.byRisk[0].dimension").value("risk"))
                .andExpect(jsonPath("$.byRisk[0].value").value("low"));
        verify(reviewService).calibration(null, "r1");

        mockMvc.perform(get("/api/eval/calibration").param("suiteId", "suite-1"))
                .andExpect(status().isOk());
        verify(reviewService).calibration("suite-1", null);

        mockMvc.perform(get("/api/eval/calibration"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("bad_request"));
    }

    @Test
    void dtoSerializationIsJacksonFriendly() throws Exception {
        String json = mapper.writeValueAsString(report());
        assertThat(json).contains("\"cohenKappa\":0.1666666667")
                .contains("\"confusionMatrix\"")
                .contains("\"humanPassJudgePass\"")
                .contains("\"judgeSourceCounts\"");
        String reviewJson = mapper.writeValueAsString(view());
        assertThat(reviewJson).contains("\"reviewerUsername\":\"mofete\"")
                .contains("\"judgeSource\":\"llm-judge\"")
                .contains("\"agreesWithJudge\":true");
    }
}
