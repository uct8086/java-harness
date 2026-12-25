package uct8086.ai.eval.api;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Registers {@link EvalAccessInterceptor} for the entire evaluation API surface
 * ({@code /api/eval} and {@code /api/eval/**}) so future B-phase endpoints are
 * protected automatically.
 */
@Configuration
public class EvalWebMvcConfig implements WebMvcConfigurer {

    private final EvalAccessInterceptor evalAccessInterceptor;

    public EvalWebMvcConfig(EvalAccessInterceptor evalAccessInterceptor) {
        this.evalAccessInterceptor = evalAccessInterceptor;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(evalAccessInterceptor)
                .addPathPatterns("/api/eval", "/api/eval/**");
    }
}
