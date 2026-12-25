package uct8086.ai.eval.api;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;
import uct8086.ai.auth.entity.AuthUserPrincipal;
import uct8086.ai.auth.service.CurrentUser;
import uct8086.ai.eval.service.EvalAccessService;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * Guards every {@code /api/eval/**} endpoint: only allow-listed evaluation users
 * (default {@code mofete}) may access it. Unauthenticated requests get 401 JSON,
 * authenticated non-evaluators get 403 JSON with the documented error contract.
 *
 * <p>Unauthenticated requests normally never reach this interceptor because the Spring
 * Security chain already rejects them; the explicit 401 branch keeps standalone /
 * MockMvc setups deterministic and never weakens the existing security chain.
 */
@Component
public class EvalAccessInterceptor implements HandlerInterceptor {

    private final EvalAccessService accessService;

    public EvalAccessInterceptor(EvalAccessService accessService) {
        this.accessService = accessService;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
            throws IOException {
        AuthUserPrincipal principal = CurrentUser.principal();
        if (principal == null) {
            writeError(response, HttpServletResponse.SC_UNAUTHORIZED, "unauthorized", "未登录");
            return false;
        }
        if (!accessService.canEvaluate(principal.username())) {
            writeError(response, HttpServletResponse.SC_FORBIDDEN, "forbidden",
                    "仅评测专用用户可使用评测功能");
            return false;
        }
        return true;
    }

    private static void writeError(HttpServletResponse response, int status,
                                   String error, String message) throws IOException {
        response.setStatus(status);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.getWriter().write("{\"error\":\"" + escape(error)
                + "\",\"message\":\"" + escape(message) + "\"}");
    }

    private static String escape(String value) {
        if (value == null) {
            return "";
        }
        return value.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", "\\n").replace("\r", "\\r");
    }
}
