package uct8086.ai.core.engine;

import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import uct8086.ai.common.model.TokenUsage;
import uct8086.ai.core.config.HarnessProperties;

/**
 * Per-request hard-limit and budget state for one agent loop execution.
 *
 * <p>One instance is created per {@code AgentEngine} request and shared between the
 * loop controller ({@link HarnessToolCallingAdvisor}) and the tool-callback wrapper
 * ({@link TraceContextToolCallback}), so every model call and every tool-callback
 * path (built-in tools, MCP tools, orchestration tools) is gated by the same state:
 *
 * <ul>
 *   <li>{@code uct8086.ai.max-turns} — maximum model-call rounds (already counted in
 *       {@link AgentLoopStats#turns()}). {@code <= 0} = unlimited.</li>
 *   <li>{@code uct8086.ai.max-tool-calls} — maximum tool-callback executions
 *       ({@link AgentLoopStats#toolCalls()}). {@code <= 0} = unlimited.</li>
 *   <li>{@code uct8086.ai.request-max-tokens} — accumulated input + output tokens
 *       across all model calls of this request. {@code 0} = unlimited.</li>
 *   <li>{@code uct8086.ai.request-max-cost} — accumulated cost in CNY computed from the
 *       configured per-1M-token prices (same as CostTracker). {@code 0} = unlimited.</li>
 * </ul>
 *
 * <p>Semantics: a limit is reached when a further model call or tool call would
 * *exceed* it (so exactly N allowed turns/tool calls succeed; a response that stays
 * within the limit is not an error). Once a limit is set, no further model or tool
 * calls are made. Missing provider usage is estimated with the same heuristic the
 * engine already used ({@code max(1, chars/2)}), using the request's prompt estimate
 * for input and the round's output text for output.
 */
public final class AgentLoopGuard {

    /** Which hard limit stopped the loop. */
    public enum Limit {
        MAX_TURNS("max-turns"),
        MAX_TOOL_CALLS("max-tool-calls"),
        REQUEST_TOKENS("request-max-tokens"),
        REQUEST_COST("request-max-cost");

        private final String configKey;

        Limit(String configKey) {
            this.configKey = configKey;
        }

        public String configKey() {
            return configKey;
        }
    }

    private final int maxTurns;
    private final int maxToolCalls;
    private final long requestMaxTokens;
    private final double requestMaxCost;
    private final double inputPricePerM;
    private final double outputPricePerM;
    private final AgentLoopStats stats;
    private final BooleanSupplier cancelled;
    private final long estimatedInputTokens;
    private final AtomicLong inputTokens = new AtomicLong();
    private final AtomicLong outputTokens = new AtomicLong();
    private final AtomicReference<Limit> limit = new AtomicReference<>();
    private final StringBuilder partialText = new StringBuilder();

    AgentLoopGuard(int maxTurns, int maxToolCalls, long requestMaxTokens, double requestMaxCost,
                   double inputPricePerM, double outputPricePerM,
                   AgentLoopStats stats, BooleanSupplier cancelled, long estimatedInputTokens) {
        this.maxTurns = maxTurns;
        this.maxToolCalls = maxToolCalls;
        this.requestMaxTokens = requestMaxTokens;
        this.requestMaxCost = requestMaxCost;
        this.inputPricePerM = inputPricePerM;
        this.outputPricePerM = outputPricePerM;
        this.stats = stats != null ? stats : new AgentLoopStats();
        this.cancelled = cancelled != null ? cancelled : () -> false;
        this.estimatedInputTokens = Math.max(0L, estimatedInputTokens);
    }

    /**
     * Build the guard for one request from {@link HarnessProperties}.
     *
     * @param estimatedInputTokens fallback input-token estimate for one model call
     *                             (used only when the provider omits usage metadata)
     */
    public static AgentLoopGuard forRequest(HarnessProperties properties, AgentLoopStats stats,
                                            BooleanSupplier cancelled, long estimatedInputTokens) {
        double inputPrice = properties.getInputPricePerM() != null
                ? properties.getInputPricePerM() : TokenUsage.DEFAULT_INPUT_PRICE_PER_M;
        double outputPrice = properties.getOutputPricePerM() != null
                ? properties.getOutputPricePerM() : TokenUsage.DEFAULT_OUTPUT_PRICE_PER_M;
        return new AgentLoopGuard(
                properties.getMaxTurns(),
                properties.getMaxToolCalls(),
                properties.getRequestMaxTokens(),
                properties.getRequestMaxCost(),
                inputPrice,
                outputPrice,
                stats,
                cancelled,
                estimatedInputTokens);
    }

    /** Guard with no limits, used by legacy/standalone advisor callers. */
    public static AgentLoopGuard unlimited(AgentLoopStats stats) {
        return new AgentLoopGuard(0, 0, 0L, 0.0,
                TokenUsage.DEFAULT_INPUT_PRICE_PER_M,
                TokenUsage.DEFAULT_OUTPUT_PRICE_PER_M,
                stats, () -> false, 0L);
    }

    public AgentLoopStats stats() {
        return stats;
    }

    public boolean isCancelled() {
        return cancelled.getAsBoolean();
    }

    /** @return the limit that stopped the loop, or {@code null} while still within limits. */
    public Limit limit() {
        return limit.get();
    }

    public boolean isLimitReached() {
        return limit.get() != null;
    }

    /**
     * Try to start one model-call round. Enforces {@code max-turns}: the N-th allowed
     * call increments the turn counter; the (N+1)-th is refused and marks the limit.
     *
     * @return {@code true} when the model call may proceed
     */
    public boolean beginModelCall() {
        if (limit.get() != null) {
            return false;
        }
        if (maxTurns > 0 && stats.turns() >= maxTurns) {
            markLimit(Limit.MAX_TURNS);
            return false;
        }
        stats.incrementTurns();
        return true;
    }

    /**
     * Observe the model response of the current round after usage has been recorded.
     * Stops the loop when the final allowed turn still requests tool calls (there is no
     * budget left for another model call, so tools must not run either).
     */
    public void afterModelResponse(boolean hasToolCalls) {
        if (limit.get() != null) {
            return;
        }
        if (hasToolCalls && maxTurns > 0 && stats.turns() >= maxTurns) {
            markLimit(Limit.MAX_TURNS);
        }
    }

    /**
     * Record one model round's usage. Missing token counts are filled with the existing
     * estimation heuristic and budgets are evaluated immediately.
     */
    public void recordModelUsage(long input, long output, String roundText) {
        long effectiveInput = input > 0 ? input : estimatedInputTokens;
        long effectiveOutput = output > 0 ? output : estimateTokens(roundText);
        inputTokens.addAndGet(effectiveInput);
        outputTokens.addAndGet(effectiveOutput);
        evaluateBudgets();
    }

    /**
     * Try to execute one tool callback. Enforces {@code max-tool-calls}: the counter is
     * incremented atomically only while within the limit; the call that would exceed it
     * is refused and marks the limit.
     *
     * @return {@code true} when the tool callback may execute
     */
    public boolean tryAcquireToolCall() {
        if (limit.get() != null) {
            return false;
        }
        if (!stats.tryIncrementToolCalls(maxToolCalls)) {
            markLimit(Limit.MAX_TOOL_CALLS);
            return false;
        }
        return true;
    }

    /** Append generated assistant text of one round (used to preserve partial output). */
    public synchronized void appendText(String text) {
        if (text != null && !text.isEmpty()) {
            partialText.append(text);
        }
    }

    public synchronized String partialText() {
        return partialText.toString();
    }

    public boolean hasModelCalls() {
        return stats.turns() > 0;
    }

    public long inputTokens() {
        return inputTokens.get();
    }

    public long outputTokens() {
        return outputTokens.get();
    }

    public long totalTokens() {
        return inputTokens.get() + outputTokens.get();
    }

    public double totalCost() {
        return TokenUsage.of(inputTokens.get(), outputTokens.get(),
                inputPricePerM, outputPricePerM).cost();
    }

    /** Accumulated usage for the whole request (single CostTracker record). */
    public TokenUsage totalUsage() {
        long in = inputTokens.get();
        long out = outputTokens.get();
        if (in == 0 && out == 0) {
            return new TokenUsage();
        }
        return TokenUsage.of(in, out, inputPricePerM, outputPricePerM);
    }

    /** Numeric value of the configured limit that stopped the loop (for logs/trace). */
    public Object limitValue() {
        Limit current = limit.get();
        if (current == null) {
            return null;
        }
        return switch (current) {
            case MAX_TURNS -> maxTurns;
            case MAX_TOOL_CALLS -> maxToolCalls;
            case REQUEST_TOKENS -> requestMaxTokens;
            case REQUEST_COST -> requestMaxCost;
        };
    }

    /** Human-readable explanation of the active limit (empty when no limit reached). */
    public String limitMessage() {
        Limit current = limit.get();
        if (current == null) {
            return "";
        }
        return switch (current) {
            case MAX_TURNS -> String.format(
                    "已达到单次请求最大模型调用轮次上限（uct8086.ai.max-turns=%d），已停止继续调用模型或工具",
                    maxTurns);
            case MAX_TOOL_CALLS -> String.format(
                    "已达到单次请求最大工具调用次数上限（uct8086.ai.max-tool-calls=%d），已停止后续工具调用",
                    maxToolCalls);
            case REQUEST_TOKENS -> String.format(
                    "已超过单次请求 token 预算上限（uct8086.ai.request-max-tokens=%d，已用 %d），已停止后续模型/工具调用",
                    requestMaxTokens, totalTokens());
            case REQUEST_COST -> String.format(
                    "已超过单次请求费用预算上限（uct8086.ai.request-max-cost=%.4f 元，已用 %.4f 元），已停止后续模型/工具调用",
                    requestMaxCost, totalCost());
        };
    }

    /** Same approximation as the engine's historical fallback: ~2 chars per token. */
    public static long estimateTokens(String text) {
        if (text == null || text.isEmpty()) {
            return 0L;
        }
        return Math.max(1L, text.length() / 2L);
    }

    private void evaluateBudgets() {
        if (limit.get() != null) {
            return;
        }
        if (requestMaxTokens > 0 && totalTokens() > requestMaxTokens) {
            markLimit(Limit.REQUEST_TOKENS);
            return;
        }
        if (requestMaxCost > 0 && totalCost() > requestMaxCost) {
            markLimit(Limit.REQUEST_COST);
        }
    }

    private void markLimit(Limit type) {
        limit.compareAndSet(null, type);
    }
}
