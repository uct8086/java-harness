package uct8086.ai.metrics;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.stereotype.Component;

import java.util.concurrent.TimeUnit;

/**
 * Micrometer metrics for chat/agent-loop observability.
 *
 * <p>Exposes Prometheus metrics (via {@code /actuator/prometheus}):
 * <ul>
 *   <li>{@code uct8086_chat_requests_total} — total chat requests (by outcome)</li>
 *   <li>{@code uct8086_chat_duration_seconds} — agent-loop wall time</li>
 *   <li>{@code uct8086_chat_tokens_total} — token consumption (by type)</li>
 *   <li>{@code uct8086_chat_tool_calls_total} — tool invocation count</li>
 *   <li>{@code uct8086_chat_turns_total} — agent loop turns</li>
 *   <li>{@code harness_rag_search_total} / {@code harness_rag_empty_total} — RAG search count / empty results</li>
 *   <li>{@code harness_rag_rerank_fallback_total} — LLM rerank fallbacks</li>
 *   <li>{@code harness_knowledge_tool_total} — knowledge tool calls (tag: tool, status)</li>
 *   <li>{@code harness_wiki_build_total} — wiki build calls (tag: status; phase B)</li>
 * </ul>
 */
@Component
public class ChatMetrics {

    private final Counter requests;
    private final Counter errors;
    private final Timer duration;
    private final DistributionSummary inputTokens;
    private final DistributionSummary outputTokens;
    private final Counter toolCalls;
    private final Counter turns;
    private final Counter ragSearch;
    private final Counter ragEmpty;
    private final Counter ragRerankFallback;
    private final Timer ragSearchDuration;
    private final MeterRegistry registry;

    public ChatMetrics(MeterRegistry registry) {
        this.registry = registry;
        this.requests = Counter.builder("uct8086.chat.requests")
                .description("Total chat requests")
                .register(registry);
        this.errors = Counter.builder("uct8086.chat.errors")
                .description("Total chat request failures")
                .register(registry);
        this.duration = Timer.builder("uct8086.chat.duration")
                .description("Agent loop wall time")
                .register(registry);
        this.inputTokens = DistributionSummary.builder("uct8086.chat.tokens.input")
                .description("Input (prompt) tokens per request")
                .register(registry);
        this.outputTokens = DistributionSummary.builder("uct8086.chat.tokens.output")
                .description("Output (completion) tokens per request")
                .register(registry);
        this.toolCalls = Counter.builder("uct8086.chat.tool_calls")
                .description("Total tool invocations")
                .register(registry);
        this.turns = Counter.builder("uct8086.chat.turns")
                .description("Total agent loop turns")
                .register(registry);
        this.ragSearch = Counter.builder("harness.rag.search")
                .description("Total RAG knowledge searches")
                .register(registry);
        this.ragEmpty = Counter.builder("harness.rag.empty")
                .description("RAG knowledge searches returning no hits")
                .register(registry);
        this.ragRerankFallback = Counter.builder("harness.rag.rerank.fallback")
                .description("LLM rerank degraded/failed and fell back to fused order")
                .register(registry);
        this.ragSearchDuration = Timer.builder("harness.rag.search.duration")
                .description("RAG knowledge search wall time")
                .register(registry);
    }

    /** Record a successful chat request. */
    public void recordSuccess(long elapsedMs, long inputTokens, long outputTokens, int turns, int toolCalls) {
        requests.increment();
        duration.record(elapsedMs, TimeUnit.MILLISECONDS);
        this.inputTokens.record(inputTokens);
        this.outputTokens.record(outputTokens);
        this.turns.increment(turns);
        this.toolCalls.increment(toolCalls);
    }

    /** Record a failed chat request. */
    public void recordFailure(long elapsedMs) {
        requests.increment();
        errors.increment();
        duration.record(elapsedMs, TimeUnit.MILLISECONDS);
    }

    /** Record one RAG search (and whether it returned no hits). */
    public void recordRagSearch(boolean empty, long durationMs) {
        ragSearch.increment();
        if (empty) {
            ragEmpty.increment();
        }
        ragSearchDuration.record(Math.max(0, durationMs), TimeUnit.MILLISECONDS);
    }

    /** Record a RAG rerank fallback (timeout/invalid output/error/disabled-by-degrade). */
    public void recordRagRerankFallback() {
        ragRerankFallback.increment();
    }

    /** Record one knowledge tool call (tag: tool=search|read, status=ok|error) with duration. */
    public void recordKnowledgeTool(String tool, boolean success, long durationMs) {
        String name = tool == null || tool.isBlank() ? "unknown" : tool;
        String status = success ? "ok" : "error";
        registry.counter("harness.knowledge.tool", "tool", name, "status", status).increment();
        registry.timer("harness.knowledge.tool.duration", "tool", name)
                .record(Math.max(0, durationMs), TimeUnit.MILLISECONDS);
    }

    /** Record one wiki build call (phase B; tag: status=ok|error) with duration. */
    public void recordWikiBuild(boolean success, long durationMs) {
        String status = success ? "ok" : "error";
        registry.counter("harness.wiki.build", "status", status).increment();
        registry.timer("harness.wiki.build.duration", "status", status)
                .record(Math.max(0, durationMs), TimeUnit.MILLISECONDS);
    }

    /**
     * Record one logical tool invocation (P0 batch 2B). Tags intentionally carry only
     * non-sensitive metadata: tool name, final status and error type (never arguments).
     */
    public void recordToolInvocation(String tool, String status, String errorType,
                                     int attempts, boolean retryable, long durationMs) {
        String safeTool = tool == null || tool.isBlank() ? "unknown" : tool;
        String safeStatus = status == null || status.isBlank() ? "unknown" : status;
        String safeErrorType = errorType == null || errorType.isBlank() ? "NONE" : errorType;
        registry.counter("harness.tool.invocations",
                        "tool", safeTool, "status", safeStatus, "error_type", safeErrorType)
                .increment();
        registry.timer("harness.tool.duration", "tool", safeTool)
                .record(Math.max(0, durationMs), TimeUnit.MILLISECONDS);
        registry.summary("harness.tool.attempts", "tool", safeTool,
                        "retryable", String.valueOf(retryable))
                .record(Math.max(0, attempts));
    }
}
