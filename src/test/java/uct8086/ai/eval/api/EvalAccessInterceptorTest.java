package uct8086.ai.eval.api;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import uct8086.ai.eval.controller.EvalController;
import uct8086.ai.api.GlobalExceptionHandler;
import uct8086.ai.auth.entity.AuthUserPrincipal;
import uct8086.ai.eval.service.EvalAccessService;
import uct8086.ai.eval.service.EvalRunService;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class EvalAccessInterceptorTest {

    private EvalAccessService accessService;
    private EvalAccessInterceptor interceptor;

    @BeforeEach
    void setUp() {
        accessService = mock(EvalAccessService.class);
        interceptor = new EvalAccessInterceptor(accessService);
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    private static void setPrincipal(String username) {
        AuthUserPrincipal principal = new AuthUserPrincipal(1L, username, username, List.of());
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(principal, null, List.of()));
    }

    @Test
    void allowsWhitelistedUser() throws Exception {
        setPrincipal("mofete");
        when(accessService.canEvaluate("mofete")).thenReturn(true);
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/eval/suites");
        MockHttpServletResponse response = new MockHttpServletResponse();

        assertThat(interceptor.preHandle(request, response, new Object())).isTrue();
        assertThat(response.getStatus()).isEqualTo(200);
    }

    @Test
    void rejectsNonEvaluatorWith403Json() throws Exception {
        setPrincipal("admin");
        when(accessService.canEvaluate("admin")).thenReturn(false);
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/eval/suites");
        MockHttpServletResponse response = new MockHttpServletResponse();

        assertThat(interceptor.preHandle(request, response, new Object())).isFalse();
        assertThat(response.getStatus()).isEqualTo(403);
        assertThat(response.getContentType()).startsWith("application/json");
        assertThat(response.getCharacterEncoding()).isEqualToIgnoringCase(StandardCharsets.UTF_8.name());
        String body = response.getContentAsString(StandardCharsets.UTF_8);
        assertThat(body).contains("\"error\":\"forbidden\"")
                .contains("\"message\":\"仅评测专用用户可使用评测功能\"");
    }

    @Test
    void rejectsUnauthenticatedWith401Json() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/eval/suites");
        MockHttpServletResponse response = new MockHttpServletResponse();

        assertThat(interceptor.preHandle(request, response, new Object())).isFalse();
        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(response.getContentAsString(StandardCharsets.UTF_8))
                .contains("\"error\":\"unauthorized\"");
    }

    @Test
    void mockMvcWithInterceptorReturns403ForNonEvaluatorAnd200ForMofete() throws Exception {
        EvalRunService service = mock(EvalRunService.class);
        when(service.listSuites()).thenReturn(List.of());
        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(new EvalController(service))
                .addInterceptors(interceptor)
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();

        setPrincipal("Cruise");
        when(accessService.canEvaluate("Cruise")).thenReturn(false);
        mockMvc.perform(get("/api/eval/suites"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("forbidden"))
                .andExpect(jsonPath("$.message").value("仅评测专用用户可使用评测功能"));

        setPrincipal("mofete");
        when(accessService.canEvaluate("mofete")).thenReturn(true);
        mockMvc.perform(get("/api/eval/suites"))
                .andExpect(status().isOk());
    }
}
