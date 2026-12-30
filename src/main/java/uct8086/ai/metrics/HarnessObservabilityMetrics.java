package uct8086.ai.metrics;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Production observability metrics for the P0/P1 harness hardening paths
 * (tool execution, retries, approvals, agent loop limits, model retries,
 * multi-agent events, eval canary and stale journal cleanup).
 *
 * <p>All metric names use the {@code uct8086.*} prefix (exposed by Prometheus as
 * {@code uct8086_*}). Tags are limited to controlled, low-cardinality dimensions
 * (tool name, tool category, outcome, error type, decision, limit type, action, mode).
 * User ids, session ids, arguments, tool call ids or secret values are never tagged.
 *
 * <p>The component is strictly best-effort: if no {@link MeterRegistry} is available
 * or a meter registration/increment fails, the call is silently ignored so metrics can
 * never break the business path.
 *
 * <p>Metric catalog (see {@code docs/observability.md}):
 * <ul>
 *   <li>{@code uct8086.tool.invocations} — counter, tags: tool, category, outcome
 *       (success|error|denied|rejected|cancelled), optional error_type</li>
 *   <li>{@code uct8086.tool.duration} — timer, tags: tool, category</li>
 *   <li>{@code uct8086.tool.retries} — counter, tags: tool, result
 *       (success|exhausted|cancelled)</li>
 *   <li>{@code uct8086.tool.approvals} — counter, tags: tool, decision
 *       (requested|approved|denied|timeout|cancelled)</li>
 *   <li>{@code uct8086.tool.error_types} — counter, tags: tool, error_type</li>
 *   <li>{@code uct8086.tool.invocation.stale_cleaned} — counter, tags: result
 *       (ok|error); {@code ok} increments by the number of recovered rows,
 *       {@code error} increments by 1 per failed cleanup pass</li>
 *   <li>{@code uct8086.agent.limits} — counter, tags: type
 *       (max_turns|max_tool_calls|request_tokens|request_cost)</li>
 *   <li>{@code uct8086.agent.model_retries} — counter, tags: outcome
 *       (success|exhausted|not_retryable)</li>
 *   <li>{@code uct8086.subagent.events} — counter, tags: action
 *       (spawn|terminal|cancel|wait|depth_rejected), outcome, mode (redis|memory)</li>
 *   <li>{@code uct8086.eval.canary.runs} — counter, tags: outcome
 *       (passed|failed|error|timeout|skipped|locked)</li>
 * </ul>
 */
@Component
public class HarnessObservabilityMetrics {

    static final String TOOL_INVOCATIONS = "uct8086.tool.invocations";
    static final String TOOL_DURATION = "uct8086.tool.duration";
    static final String TOOL_RETRIES = "uct8086.tool.retries";
    static final String TOOL_APPROVALS = "uct8086.tool.approvals";
    static final String TOOL_ERROR_TYPES = "uct8086.tool.error_types";
    static final String TOOL_STALE_CLEANED = "uct8086.tool.invocation.stale_cleaned";
    static final String AGENT_LIMITS = "uct8086.agent.limits";
    static final String AGENT_MODEL_RETRIES = "uct8086.agent.model_retries";
    static final String SUBAGENT_EVENTS = "uct8086.subagent.events";
    static final String EVAL_CANARY_RUNS = "uct8086.eval.canary.runs";
    static final String CONTEXT_COMPRESSION = "uct8086.context.compression";
    static final String CONTEXT_COMPRESSION_DURATION = "uct8086.context.compression.duration";
    static final String CONTEXT_COMPRESSION_SUMMARY_TOKENS =
            "uct8086.context.compression.summary_tokens";
    static final String CONTEXT_PREPROCESS = "uct8086.context.preprocess";
    static final String CONTEXT_PREPROCESS_DURATION = "uct8086.context.preprocess.duration";
    static final String CONTEXT_PREPROCESS_MESSAGES = "uct8086.context.preprocess.messages";
    static final String CONTEXT_PREPROCESS_SAVED_TOKENS =
            "uct8086.context.preprocess.saved_tokens";

    private static final int MAX_TAG_CHARS = 64;

    private final MeterRegistry registry;

    /**
     * Spring constructor: resolves the registry lazily so a missing actuator/micrometer
     * registry (or a lightweight context) degrades to a safe no-op.
     */
    @Autowired
    public HarnessObservabilityMetrics(ObjectProvider<MeterRegistry> registryProvider) {
        this(registryProvider != null ? registryProvider.getIfAvailable() : null);
    }

    /** Direct constructor for tests / manual wiring. {@code null} registry = no-op. */
    public HarnessObservabilityMetrics(MeterRegistry registry) {
        this.registry = registry;
    }

    /**
     * Record one logical tool invocation and its duration. Called once per logical tool
     * call (including validation/permission/approval/idempotency rejections).
     *
     * @param tool      tool name (e.g. {@code read_file}, {@code bash})
     * @param category  tool category ({@code FILE_IO}, {@code SHELL}, ...)
     * @param outcome   one of success|error|denied|rejected|cancelled
     * @param errorType classified {@code ToolErrorType} name, or {@code null} for success
     * @param durationMs wall time in milliseconds
     */
    public void recordToolInvocation(String tool, String category, String outcome,
                                     String errorType, long durationMs) {
        try {
            if (registry == null) {
                return;
            }
            String safeTool = tag(tool, "unknown");
            String safeCategory = tag(category, "UNKNOWN");
            String safeOutcome = oneOf(outcome, "unknown",
                    "success", "error", "denied", "rejected", "cancelled");
            String safeError = normalizeErrorType(errorType);
            long safeDuration = Math.max(0L, durationMs);

            if (safeError != null) {
                Counter.builder(TOOL_INVOCATIONS)
                        .description("Logical tool invocations by tool/category/outcome")
                        .tags("tool", safeTool, "category", safeCategory,
                                "outcome", safeOutcome, "error_type", safeError)
                        .register(registry)
                        .increment();
            } else {
                Counter.builder(TOOL_INVOCATIONS)
                        .description("Logical tool invocations by tool/category/outcome")
                        .tags("tool", safeTool, "category", safeCategory,
                                "outcome", safeOutcome)
                        .register(registry)
                        .increment();
            }
            Timer.builder(TOOL_DURATION)
                    .description("Logical tool invocation wall time")
                    .tags("tool", safeTool, "category", safeCategory)
                    .register(registry)
                    .record(safeDuration, TimeUnit.MILLISECONDS);
            if (safeError != null) {
                Counter.builder(TOOL_ERROR_TYPES)
                        .description("Tool failures by classified error type")
                        .tags("tool", safeTool, "error_type", safeError)
                        .register(registry)
                        .increment();
            }
        } catch (Exception ignored) {
            // metrics must never break tool execution
        }
    }

    /**
     * Record the outcome of the tool-level retry chain of one logical call. Called once
     * per logical call that actually performed at least one retry.
     *
     * @param tool   tool name
     * @param result success|exhausted|cancelled
     */
    public void recordToolRetry(String tool, String result) {
        try {
            if (registry == null) {
                return;
            }
            Counter.builder(TOOL_RETRIES)
                    .description("Tool retry chain outcomes (one per logical call that retried)")
                    .tags("tool", tag(tool, "unknown"),
                            "result", oneOf(result, "exhausted",
                                    "success", "exhausted", "cancelled"))
                    .register(registry)
                    .increment();
        } catch (Exception ignored) {
            // no-op
        }
    }

    /**
     * Record one tool approval lifecycle event.
     *
     * @param tool     tool name
     * @param decision requested|approved|denied|timeout|cancelled
     */
    public void recordToolApproval(String tool, String decision) {
        try {
            if (registry == null) {
                return;
            }
            Counter.builder(TOOL_APPROVALS)
                    .description("Interactive tool approval requests and decisions")
                    .tags("tool", tag(tool, "unknown"),
                            "decision", oneOf(decision, "denied",
                                    "requested", "approved", "denied", "timeout", "cancelled"))
                    .register(registry)
                    .increment();
        } catch (Exception ignored) {
            // no-op
        }
    }

    /**
     * Record one agent-loop hard limit hit.
     *
     * @param type max_turns|max_tool_calls|request_tokens|request_cost (or the
     *             {@code AgentLoopGuard.Limit} enum name)
     */
    public void recordAgentLimit(String type) {
        try {
            if (registry == null) {
                return;
            }
            Counter.builder(AGENT_LIMITS)
                    .description("Agent loop hard limit reached (turns/tool calls/tokens/cost)")
                    .tag("type", normalizeLimitType(type))
                    .register(registry)
                    .increment();
        } catch (Exception ignored) {
            // no-op
        }
    }

    /**
     * Record one model API retry chain outcome.
     *
     * @param outcome success|exhausted|not_retryable
     */
    public void recordModelRetry(String outcome) {
        try {
            if (registry == null) {
                return;
            }
            Counter.builder(AGENT_MODEL_RETRIES)
                    .description("Model API retry outcomes (one per failed/retried model call)")
                    .tag("outcome", oneOf(outcome, "not_retryable",
                            "success", "exhausted", "not_retryable"))
                    .register(registry)
                    .increment();
        } catch (Exception ignored) {
            // no-op
        }
    }

    /**
     * Record one multi-agent orchestration event.
     *
     * @param action  spawn|terminal|cancel|wait|depth_rejected
     * @param outcome controlled outcome (e.g. success|failed|completed|timeout|rejected)
     * @param mode    registry backend (redis|memory)
     */
    public void recordSubagentEvent(String action, String outcome, String mode) {
        try {
            if (registry == null) {
                return;
            }
            Counter.builder(SUBAGENT_EVENTS)
                    .description("Sub-agent orchestration events")
                    .tags("action", oneOf(action, "unknown",
                                    "spawn", "terminal", "cancel", "wait", "depth_rejected"),
                            "outcome", tag(outcome, "unknown"),
                            "mode", oneOf(mode, "unknown", "redis", "memory", "unknown"))
                    .register(registry)
                    .increment();
        } catch (Exception ignored) {
            // no-op
        }
    }

    /**
     * Record one eval canary run/monitor outcome.
     *
     * @param outcome passed|failed|error|timeout|skipped|locked
     */
    public void recordCanaryRun(String outcome) {
        try {
            if (registry == null) {
                return;
            }
            Counter.builder(EVAL_CANARY_RUNS)
                    .description("Eval canary outcomes (passed/failed/error/timeout/skipped/locked)")
                    .tag("outcome", oneOf(outcome, "error",
                            "passed", "failed", "error", "timeout", "skipped", "locked"))
                    .register(registry)
                    .increment();
        } catch (Exception ignored) {
            // no-op
        }
    }

    /**
     * Record a stale tool-invocation journal cleanup pass.
     *
     * @param recoveredRows rows recovered to FAILED in this pass
     * @param failed        whether the cleanup pass threw (DB/table error)
     */
    public void recordStaleCleanup(int recoveredRows, boolean failed) {
        try {
            if (registry == null) {
                return;
            }
            if (failed) {
                Counter.builder(TOOL_STALE_CLEANED)
                        .description("Stale RUNNING tool invocation cleanup (recovered rows / failed passes)")
                        .tag("result", "error")
                        .register(registry)
                        .increment();
                return;
            }
            int rows = Math.max(0, recoveredRows);
            Counter.builder(TOOL_STALE_CLEANED)
                    .description("Stale RUNNING tool invocation cleanup (recovered rows / failed passes)")
                    .tag("result", "ok")
                    .register(registry)
                    .increment(rows);
        } catch (Exception ignored) {
            // no-op
        }
    }

    /**
     * Record one context-compression evaluation/attempt outcome.
     *
     * @param outcome       compressed|skipped|failed|validation_failed|lock_contended
     * @param model         resolved summary model (sanitized low-cardinality tag) or unknown
     * @param durationMs    wall time in milliseconds
     * @param summaryTokens estimated summary token count (0 for non-compressed outcomes)
     */
    public void recordContextCompression(String outcome, String model,
                                         long durationMs, long summaryTokens) {
        try {
            if (registry == null) {
                return;
            }
            String safeOutcome = oneOf(outcome, "unknown",
                    "compressed", "skipped", "failed", "validation_failed", "lock_contended");
            String safeModel = tag(model, "unknown");
            long safeDuration = Math.max(0L, durationMs);
            Counter.builder(CONTEXT_COMPRESSION)
                    .description("Session context compression outcomes (token-budget trigger)")
                    .tags("outcome", safeOutcome, "model", safeModel)
                    .register(registry)
                    .increment();
            Timer.builder(CONTEXT_COMPRESSION_DURATION)
                    .description("Session context compression wall time")
                    .tags("outcome", safeOutcome, "model", safeModel)
                    .register(registry)
                    .record(safeDuration, TimeUnit.MILLISECONDS);
            if (summaryTokens > 0) {
                Counter.builder(CONTEXT_COMPRESSION_SUMMARY_TOKENS)
                        .description("Estimated summary tokens produced by context compression")
                        .tags("outcome", safeOutcome)
                        .register(registry)
                        .increment(summaryTokens);
            }
        } catch (Exception ignored) {
            // metrics must never break chat/compression
        }
    }

    /**
     * Record one tool-result pre-layer evaluation (before summary compression).
     *
     * @param outcome       preprocessed|noop|skipped|failed
     * @param clearedCount  older tool results replaced by short placeholders
     * @param foldedCount   large tool results folded/truncated
     * @param savedTokens   estimated tokens saved by the pre-layer
     * @param durationMs    wall time in milliseconds
     */
    public void recordContextPreprocess(String outcome, int clearedCount, int foldedCount,
                                        long savedTokens, long durationMs) {
        try {
            if (registry == null) {
                return;
            }
            String safeOutcome = oneOf(outcome, "unknown",
                    "preprocessed", "noop", "skipped", "failed");
            long safeDuration = Math.max(0L, durationMs);
            Counter.builder(CONTEXT_PREPROCESS)
                    .description("Tool-result context pre-layer outcomes (before summary)")
                    .tag("outcome", safeOutcome)
                    .register(registry)
                    .increment();
            Timer.builder(CONTEXT_PREPROCESS_DURATION)
                    .description("Tool-result context pre-layer wall time")
                    .tag("outcome", safeOutcome)
                    .register(registry)
                    .record(safeDuration, TimeUnit.MILLISECONDS);
            if (clearedCount > 0) {
                Counter.builder(CONTEXT_PREPROCESS_MESSAGES)
                        .description("Tool-result messages transformed by the context pre-layer")
                        .tag("action", "cleared")
                        .register(registry)
                        .increment(clearedCount);
            }
            if (foldedCount > 0) {
                Counter.builder(CONTEXT_PREPROCESS_MESSAGES)
                        .description("Tool-result messages transformed by the context pre-layer")
                        .tag("action", "folded")
                        .register(registry)
                        .increment(foldedCount);
            }
            if (savedTokens > 0) {
                Counter.builder(CONTEXT_PREPROCESS_SAVED_TOKENS)
                        .description("Estimated tokens saved by the tool-result context pre-layer")
                        .tag("outcome", safeOutcome)
                        .register(registry)
                        .increment(savedTokens);
            }
        } catch (Exception ignored) {
            // metrics must never break chat/preprocessing
        }
    }

    private static String normalizeLimitType(String type) {
        if (type == null) {
            return "unknown";
        }
        String normalized = type.trim().toLowerCase(Locale.ROOT);
        return switch (normalized) {
            case "max_turns", "max-turns" -> "max_turns";
            case "max_tool_calls", "max-tool-calls" -> "max_tool_calls";
            case "request_tokens", "request-max-tokens" -> "request_tokens";
            case "request_cost", "request-max-cost" -> "request_cost";
            default -> tag(normalized, "unknown");
        };
    }

    private static String normalizeErrorType(String errorType) {
        if (errorType == null || errorType.isBlank() || "NONE".equalsIgnoreCase(errorType)) {
            return null;
        }
        return tag(errorType, "UNKNOWN").toUpperCase(Locale.ROOT);
    }

    private static String oneOf(String value, String fallback, String... allowed) {
        if (value == null) {
            return fallback;
        }
        String normalized = value.trim().toLowerCase(Locale.ROOT);
        for (String candidate : allowed) {
            if (candidate.equals(normalized)) {
                return candidate;
            }
        }
        return fallback;
    }

    private static String tag(String value, String fallback) {
        if (value == null) {
            return fallback;
        }
        String trimmed = value.trim();
        if (trimmed.isEmpty()) {
            return fallback;
        }
        String sanitized = trimmed.replaceAll("[^A-Za-z0-9_.:-]", "_");
        if (sanitized.isEmpty()) {
            return fallback;
        }
        return sanitized.length() <= MAX_TAG_CHARS
                ? sanitized : sanitized.substring(0, MAX_TAG_CHARS);
    }
}
