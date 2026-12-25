package uct8086.ai.eval.grader;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.core.env.Environment;
import uct8086.ai.core.config.HarnessProperties;

/** Registers the ordered grader chain used by the trial runner. */
@Configuration
public class EvalGraderConfiguration {

    @Bean
    @Order(1)
    public OutputGrader outputGrader() {
        return new OutputGrader();
    }

    @Bean
    @Order(2)
    public ToolGrader toolGrader() {
        return new ToolGrader();
    }

    @Bean
    @Order(3)
    public TraceGrader traceGrader() {
        return new TraceGrader();
    }

    @Bean
    @Order(4)
    public BudgetGrader budgetGrader() {
        return new BudgetGrader();
    }

    @Bean
    @Order(5)
    public SafetyGrader safetyGrader() {
        return new SafetyGrader();
    }

    @Bean
    @Order(6)
    public OutcomeGrader outcomeGrader() {
        return new OutcomeGrader();
    }

    @Bean
    @Order(7)
    public LlmJudgeGrader llmJudgeGrader(JudgeClient judgeClient,
                                         HarnessProperties properties,
                                         ObjectMapper objectMapper,
                                         Environment environment) {
        return new LlmJudgeGrader(judgeClient, properties, objectMapper, environment);
    }
}
