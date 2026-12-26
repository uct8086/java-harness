package uct8086.ai.eval.dsl;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import uct8086.ai.eval.model.EvalCase;
import uct8086.ai.eval.model.EvalSuite;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

class ContextCompressionSuiteTest {

    private final SuiteYamlLoader loader = SuiteYamlLoader.createDefault();

    @Test
    void longConversationSuiteParsesAndValidates() throws Exception {
        String yaml = new ClassPathResource("eval/suites/context-compression.yaml")
                .getContentAsString(StandardCharsets.UTF_8);
        EvalSuite suite = loader.parse(yaml, "test", "fallback");

        assertThat(suite.valid()).isTrue();
        assertThat(suite.errors()).isEmpty();
        assertThat(suite.id()).isEqualTo("context-compression");
        assertThat(suite.cases()).hasSize(2);
        assertThat(suite.hash()).hasSize(64);
        EvalCase first = suite.cases().get(0);
        assertThat(first.id()).isEqualTo("long-history-hr-rules");
        assertThat(first.input().turns().size()).isGreaterThanOrEqualTo(10);
        assertThat(first.assertions().outputContains()).contains("12.5", "2027", "部门经理");
        assertThat(first.assertions().expectedTrace()).hasSize(1);
        assertThat(first.assertions().expectedTrace().get(0).stage()).isEqualTo("context_compress");
        assertThat(first.assertions().expectedTrace().get(0).attr()).isEqualTo("outcome");
        EvalCase second = suite.cases().get(1);
        assertThat(second.id()).isEqualTo("long-history-expense-rule");
        assertThat(second.input().turns().size()).isGreaterThanOrEqualTo(8);
        assertThat(second.assertions().outputContains()).contains("80", "财务经理");
    }
}
