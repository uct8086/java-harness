package uct8086.ai.core.engine;

import org.junit.jupiter.api.Test;

import uct8086.ai.common.model.TokenUsage;
import uct8086.ai.core.config.HarnessProperties;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Pure behavior tests for {@link AgentLoopGuard}: turn/tool-call gating, token and cost
 * budgets, fallback usage estimation and single-accumulation usage reporting.
 */
class AgentLoopGuardTest {

    private static AgentLoopGuard guard(int maxTurns, int maxToolCalls, long maxTokens,
                                        double maxCost, AgentLoopStats stats) {
        return new AgentLoopGuard(maxTurns, maxToolCalls, maxTokens, maxCost,
                0.435, 0.28, stats, () -> false, 100L);
    }

    @Test
    void maxTurnsAllowsExactlyConfiguredModelCallsAndStopsOnNext() {
        AgentLoopStats stats = new AgentLoopStats();
        AgentLoopGuard guard = guard(2, 100, 200000, 5.0, stats);

        assertThat(guard.beginModelCall()).isTrue();
        guard.afterModelResponse(true);
        assertThat(guard.isLimitReached()).isFalse();
        assertThat(guard.beginModelCall()).isTrue();
        guard.afterModelResponse(true);

        assertThat(guard.isLimitReached()).isTrue();
        assertThat(guard.limit()).isEqualTo(AgentLoopGuard.Limit.MAX_TURNS);
        assertThat(guard.beginModelCall()).isFalse();
        assertThat(stats.turns()).isEqualTo(2);
        assertThat(guard.limitValue()).isEqualTo(2);
        assertThat(guard.limitMessage()).contains("max-turns=2");
    }

    @Test
    void finalAllowedTurnWithoutToolCallsDoesNotTriggerLimit() {
        AgentLoopStats stats = new AgentLoopStats();
        AgentLoopGuard guard = guard(2, 100, 200000, 5.0, stats);
        guard.beginModelCall();
        guard.afterModelResponse(true);
        guard.beginModelCall();
        guard.afterModelResponse(false);

        assertThat(guard.isLimitReached()).isFalse();
        assertThat(guard.beginModelCall()).isFalse();
        assertThat(guard.limit()).isEqualTo(AgentLoopGuard.Limit.MAX_TURNS);
    }

    @Test
    void zeroLimitsMeanUnlimited() {
        AgentLoopStats stats = new AgentLoopStats();
        AgentLoopGuard guard = guard(0, 0, 0, 0.0, stats);
        for (int i = 0; i < 5; i++) {
            assertThat(guard.beginModelCall()).isTrue();
            guard.afterModelResponse(true);
            assertThat(guard.tryAcquireToolCall()).isTrue();
        }
        guard.recordModelUsage(10_000_000, 10_000_000, "x");
        assertThat(guard.isLimitReached()).isFalse();
        assertThat(stats.turns()).isEqualTo(5);
        assertThat(stats.toolCalls()).isEqualTo(5);
    }

    @Test
    void maxToolCallsAllowsOnlyConfiguredExecutionsThenStops() {
        AgentLoopStats stats = new AgentLoopStats();
        AgentLoopGuard guard = guard(10, 2, 0, 0.0, stats);

        assertThat(guard.tryAcquireToolCall()).isTrue();
        assertThat(guard.tryAcquireToolCall()).isTrue();
        assertThat(guard.tryAcquireToolCall()).isFalse();

        assertThat(guard.limit()).isEqualTo(AgentLoopGuard.Limit.MAX_TOOL_CALLS);
        assertThat(stats.toolCalls()).isEqualTo(2);
        assertThat(guard.limitValue()).isEqualTo(2);
        assertThat(guard.limitMessage()).contains("max-tool-calls=2");
    }

    @Test
    void tokenBudgetAccumulatesAcrossRoundsAndStopsWhenExceeded() {
        AgentLoopStats stats = new AgentLoopStats();
        AgentLoopGuard guard = guard(10, 10, 100, 0.0, stats);

        guard.recordModelUsage(40, 20, "answer");
        assertThat(guard.isLimitReached()).isFalse();
        assertThat(guard.totalTokens()).isEqualTo(60);

        guard.recordModelUsage(30, 20, "more");
        assertThat(guard.isLimitReached()).isTrue();
        assertThat(guard.limit()).isEqualTo(AgentLoopGuard.Limit.REQUEST_TOKENS);
        assertThat(guard.totalTokens()).isEqualTo(110);
        assertThat(guard.limitMessage()).contains("request-max-tokens=100").contains("110");
    }

    @Test
    void exactBudgetIsAllowedAndStrictlyOverBudgetStops() {
        AgentLoopGuard guard = guard(10, 10, 100, 0.0, new AgentLoopStats());
        guard.recordModelUsage(60, 40, "x");
        assertThat(guard.isLimitReached()).isFalse();
        guard.recordModelUsage(1, 0, "y");
        assertThat(guard.limit()).isEqualTo(AgentLoopGuard.Limit.REQUEST_TOKENS);
    }

    @Test
    void costBudgetUsesPricingAndAccumulatesCost() {
        AgentLoopStats stats = new AgentLoopStats();
        AgentLoopGuard guard = guard(10, 10, 0, 0.000001, stats);

        guard.recordModelUsage(1000, 1000, "x");

        assertThat(guard.limit()).isEqualTo(AgentLoopGuard.Limit.REQUEST_COST);
        assertThat(guard.totalCost()).isPositive();
        assertThat(guard.limitMessage()).contains("request-max-cost");
    }

    @Test
    void missingUsageFallsBackToEstimationHeuristic() {
        AgentLoopStats stats = new AgentLoopStats();
        AgentLoopGuard guard = guard(10, 10, 200000, 5.0, stats);

        guard.recordModelUsage(0, 0, "abcd");

        assertThat(guard.inputTokens()).isEqualTo(100L);
        assertThat(guard.outputTokens()).isEqualTo(2L);
        assertThat(guard.totalUsage().inputTokens()).isEqualTo(100L);
        assertThat(guard.totalUsage().outputTokens()).isEqualTo(2L);
    }

    @Test
    void totalUsageIsReportedOnceAsAccumulatedTokensWithConfiguredCost() {
        AgentLoopGuard guard = guard(10, 10, 0, 0.0, new AgentLoopStats());
        guard.recordModelUsage(100, 50, "a");
        guard.recordModelUsage(200, 60, "b");

        TokenUsage usage = guard.totalUsage();

        assertThat(usage.inputTokens()).isEqualTo(300);
        assertThat(usage.outputTokens()).isEqualTo(110);
        assertThat(usage.totalTokens()).isEqualTo(410);
        assertThat(usage.cost()).isEqualTo(TokenUsage.of(300, 110, 0.435, 0.28).cost());
    }

    @Test
    void forRequestReadsAllLimitsAndDefaultsFromProperties() {
        HarnessProperties properties = new HarnessProperties();
        assertThat(properties.getMaxTurns()).isEqualTo(50);
        assertThat(properties.getMaxToolCalls()).isEqualTo(100);
        assertThat(properties.getRequestMaxTokens()).isEqualTo(200000L);
        assertThat(properties.getRequestMaxCost()).isEqualTo(5.0);
        assertThat(properties.isRetryEnabled()).isTrue();
        assertThat(properties.getMaxRetries()).isEqualTo(3);
        assertThat(properties.getRetryDelayMs()).isEqualTo(1000L);

        properties.setMaxTurns(7);
        properties.setMaxToolCalls(9);
        properties.setRequestMaxTokens(1234);
        properties.setRequestMaxCost(0.5);
        AgentLoopGuard guard = AgentLoopGuard.forRequest(properties, new AgentLoopStats(), () -> false, 10L);

        assertThat(guard.beginModelCall()).isTrue();
        guard.recordModelUsage(1000, 300, "x");
        assertThat(guard.totalTokens()).isEqualTo(1300);
        assertThat(guard.isLimitReached()).isTrue();
        assertThat(guard.limit()).isEqualTo(AgentLoopGuard.Limit.REQUEST_TOKENS);
    }
}
