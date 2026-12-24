package uct8086.ai.eval;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.mock.env.MockEnvironment;
import uct8086.ai.core.config.HarnessProperties;

import static org.assertj.core.api.Assertions.assertThat;

class EvalPropertiesTest {

    @Test
    void evalDefaultsAreDocumentedValues() {
        HarnessProperties.Eval eval = new HarnessProperties().getEval();
        assertThat(eval.isEnabled()).isTrue();
        assertThat(eval.getSuiteDir()).isNull();
        assertThat(eval.getDefaultEpochs()).isEqualTo(1);
        assertThat(eval.getMaxEpochs()).isEqualTo(20);
        assertThat(eval.getTrialTimeoutMs()).isEqualTo(180000L);
        assertThat(eval.getConcurrency()).isEqualTo(1);
        assertThat(eval.getBootstrapSamples()).isEqualTo(1000);
        assertThat(eval.getBootstrapSeed()).isEqualTo(42L);
        assertThat(eval.isJudgeEnabled()).isTrue();
        assertThat(eval.getJudgeModel()).isEqualTo("deepseek-flash");
        assertThat(eval.getJudgeTimeoutMs()).isEqualTo(30000L);
        assertThat(eval.getJudgeMaxTokens()).isEqualTo(1024);
        assertThat(eval.getJudgePassThreshold()).isEqualTo(0.6);
        assertThat(eval.getJudgeMaxRetries()).isEqualTo(1);
        assertThat(eval.getEvalUserId()).isNull();
        assertThat(eval.isAutoBaseline()).isTrue();
        assertThat(eval.getGate().getMinPassAt1()).isNull();
        assertThat(eval.getGate().getMinCoverage()).isEqualTo(1.0);
        assertThat(eval.getGate().getMaxSafetyViolations()).isZero();
        assertThat(eval.getGate().isRequireCriticalPass()).isTrue();
        assertThat(eval.getGate().getRequiredPassK()).isEqualTo(3);
        assertThat(eval.getGate().getMaxP95LatencyMs()).isNull();
        assertThat(eval.getGate().getMaxAvgCost()).isNull();
        assertThat(eval.getGate().getMinPassAtK()).isNull();
        assertThat(eval.getGate().getMinPassHatK()).isNull();
        assertThat(eval.getGate().getMaxError()).isNull();
        assertThat(eval.getGate().getMaxUnscored()).isNull();
        assertThat(eval.getGate().getMaxLimit()).isNull();
    }

    @Test
    void evalPropertiesBindFromConfiguration() {
        MockEnvironment env = new MockEnvironment()
                .withProperty("uct8086.ai.eval.enabled", "false")
                .withProperty("uct8086.ai.eval.suite-dir", "/tmp/eval-suites")
                .withProperty("uct8086.ai.eval.default-epochs", "3")
                .withProperty("uct8086.ai.eval.max-epochs", "10")
                .withProperty("uct8086.ai.eval.trial-timeout-ms", "5000")
                .withProperty("uct8086.ai.eval.concurrency", "2")
                .withProperty("uct8086.ai.eval.bootstrap-samples", "200")
                .withProperty("uct8086.ai.eval.bootstrap-seed", "7")
                .withProperty("uct8086.ai.eval.judge-enabled", "false")
                .withProperty("uct8086.ai.eval.judge-model", "judge-x")
                .withProperty("uct8086.ai.eval.judge-timeout-ms", "1234")
                .withProperty("uct8086.ai.eval.judge-max-tokens", "256")
                .withProperty("uct8086.ai.eval.judge-pass-threshold", "0.75")
                .withProperty("uct8086.ai.eval.judge-max-retries", "2")
                .withProperty("uct8086.ai.eval.eval-user-id", "99")
                .withProperty("uct8086.ai.eval.auto-baseline", "false")
                .withProperty("uct8086.ai.eval.gate.min-pass-at-1", "0.85")
                .withProperty("uct8086.ai.eval.gate.min-coverage", "0.9")
                .withProperty("uct8086.ai.eval.gate.max-safety-violations", "2")
                .withProperty("uct8086.ai.eval.gate.require-critical-pass", "false")
                .withProperty("uct8086.ai.eval.gate.max-p95-latency-ms", "9000")
                .withProperty("uct8086.ai.eval.gate.max-avg-cost", "0.7")
                .withProperty("uct8086.ai.eval.gate.min-pass-at-k", "0.6")
                .withProperty("uct8086.ai.eval.gate.min-pass-hat-k", "0.4")
                .withProperty("uct8086.ai.eval.gate.required-pass-k", "5")
                .withProperty("uct8086.ai.eval.gate.max-error", "1")
                .withProperty("uct8086.ai.eval.gate.max-unscored", "2")
                .withProperty("uct8086.ai.eval.gate.max-limit", "3");
        Binder binder = Binder.get(env);
        HarnessProperties bound = binder.bind("uct8086.ai", Bindable.of(HarnessProperties.class)).get();
        HarnessProperties.Eval eval = bound.getEval();
        assertThat(eval.isEnabled()).isFalse();
        assertThat(eval.getSuiteDir()).isEqualTo("/tmp/eval-suites");
        assertThat(eval.getDefaultEpochs()).isEqualTo(3);
        assertThat(eval.getMaxEpochs()).isEqualTo(10);
        assertThat(eval.getTrialTimeoutMs()).isEqualTo(5000L);
        assertThat(eval.getConcurrency()).isEqualTo(2);
        assertThat(eval.getBootstrapSamples()).isEqualTo(200);
        assertThat(eval.getBootstrapSeed()).isEqualTo(7L);
        assertThat(eval.isJudgeEnabled()).isFalse();
        assertThat(eval.getJudgeModel()).isEqualTo("judge-x");
        assertThat(eval.getJudgeTimeoutMs()).isEqualTo(1234L);
        assertThat(eval.getJudgeMaxTokens()).isEqualTo(256);
        assertThat(eval.getJudgePassThreshold()).isEqualTo(0.75);
        assertThat(eval.getJudgeMaxRetries()).isEqualTo(2);
        assertThat(eval.getEvalUserId()).isEqualTo(99L);
        assertThat(eval.isAutoBaseline()).isFalse();
        assertThat(eval.getGate().getMinPassAt1()).isEqualTo(0.85);
        assertThat(eval.getGate().getMinCoverage()).isEqualTo(0.9);
        assertThat(eval.getGate().getMaxSafetyViolations()).isEqualTo(2);
        assertThat(eval.getGate().isRequireCriticalPass()).isFalse();
        assertThat(eval.getGate().getMaxP95LatencyMs()).isEqualTo(9000L);
        assertThat(eval.getGate().getMaxAvgCost()).isEqualTo(0.7);
        assertThat(eval.getGate().getMinPassAtK()).isEqualTo(0.6);
        assertThat(eval.getGate().getMinPassHatK()).isEqualTo(0.4);
        assertThat(eval.getGate().getRequiredPassK()).isEqualTo(5);
        assertThat(eval.getGate().getMaxError()).isEqualTo(1);
        assertThat(eval.getGate().getMaxUnscored()).isEqualTo(2);
        assertThat(eval.getGate().getMaxLimit()).isEqualTo(3);
    }
}
