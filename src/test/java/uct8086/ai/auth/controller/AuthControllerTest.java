package uct8086.ai.auth.controller;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import uct8086.ai.auth.entity.AuthUserPrincipal;
import uct8086.ai.auth.service.AuthService;
import uct8086.ai.auth.service.AuthTokenService;
import uct8086.ai.eval.service.EvalAccessService;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AuthControllerTest {

    private AuthService authService;
    private AuthTokenService tokenService;
    private EvalAccessService evalAccessService;
    private AuthController controller;

    @BeforeEach
    void setUp() {
        authService = mock(AuthService.class);
        tokenService = mock(AuthTokenService.class);
        evalAccessService = mock(EvalAccessService.class);
        controller = new AuthController(authService, tokenService, evalAccessService);
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void loginReturnsCanEvaluateTrueForEvalUserAndExistingFields() {
        AuthUserPrincipal mofete = new AuthUserPrincipal(5L, "mofete", "评测专用账号",
                List.of("ROLE_EVAL"));
        when(authService.authenticate("mofete", "mofete123")).thenReturn(Optional.of(mofete));
        when(tokenService.issueToken(mofete)).thenReturn("token-1");
        when(evalAccessService.canEvaluate("mofete")).thenReturn(true);
        MockHttpServletResponse response = new MockHttpServletResponse();

        ResponseEntity<?> entity = controller.login(
                new AuthController.LoginRequest("mofete", "mofete123"), response);

        assertThat(entity.getStatusCode().value()).isEqualTo(200);
        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) entity.getBody();
        assertThat(body).containsEntry("id", 5L)
                .containsEntry("username", "mofete")
                .containsEntry("displayName", "评测专用账号")
                .containsEntry("canEvaluate", true);
        assertThat(body.get("roles")).isEqualTo(List.of("ROLE_EVAL"));
        assertThat(response.getCookie(AuthController.AUTH_COOKIE)).isNotNull();
    }

    @Test
    void loginReturnsCanEvaluateFalseForAdminAndCruise() {
        for (String username : List.of("admin", "Cruise")) {
            AuthUserPrincipal principal = new AuthUserPrincipal(2L, username, username,
                    List.of("ROLE_USER"));
            when(authService.authenticate(username, "pw")).thenReturn(Optional.of(principal));
            when(tokenService.issueToken(principal)).thenReturn("t");
            when(evalAccessService.canEvaluate(username)).thenReturn(false);

            ResponseEntity<?> entity = controller.login(
                    new AuthController.LoginRequest(username, "pw"), new MockHttpServletResponse());
            assertThat(entity.getStatusCode().value()).isEqualTo(200);
            @SuppressWarnings("unchecked")
            Map<String, Object> body = (Map<String, Object>) entity.getBody();
            assertThat(body).containsEntry("canEvaluate", false);
        }
    }

    @Test
    void loginBadCredentialsReturns401() {
        when(authService.authenticate("mofete", "wrong")).thenReturn(Optional.empty());
        ResponseEntity<?> entity = controller.login(
                new AuthController.LoginRequest("mofete", "wrong"), new MockHttpServletResponse());
        assertThat(entity.getStatusCode().value()).isEqualTo(401);
    }

    @Test
    void meReturnsCanEvaluateBasedOnPrincipal() {
        AuthUserPrincipal mofete = new AuthUserPrincipal(5L, "mofete", "评测专用账号",
                List.of("ROLE_EVAL"));
        when(evalAccessService.canEvaluate("mofete")).thenReturn(true);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(mofete, null, List.of()));

        ResponseEntity<?> entity = controller.me();
        assertThat(entity.getStatusCode().value()).isEqualTo(200);
        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) entity.getBody();
        assertThat(body).containsEntry("username", "mofete")
                .containsEntry("canEvaluate", true);

        AuthUserPrincipal admin = new AuthUserPrincipal(1L, "admin", "系统管理员",
                List.of("ROLE_ADMIN"));
        when(evalAccessService.canEvaluate("admin")).thenReturn(false);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(admin, null, List.of()));
        @SuppressWarnings("unchecked")
        Map<String, Object> adminBody = (Map<String, Object>) controller.me().getBody();
        assertThat(adminBody).containsEntry("canEvaluate", false);
    }

    @Test
    void meWithoutAuthenticationReturns401() {
        assertThat(controller.me().getStatusCode().value()).isEqualTo(401);
    }
}
