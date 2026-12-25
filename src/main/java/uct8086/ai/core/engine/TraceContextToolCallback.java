package uct8086.ai.core.engine;

import java.util.function.Supplier;

import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.metadata.ToolMetadata;
import uct8086.ai.observability.TraceContext;
import uct8086.ai.observability.TraceContextHolder;

/**
 * Decorates a Spring AI {@link ToolCallback} so tool execution always runs under the
 * parent request's {@link TraceContext} (ThreadLocal + SLF4J MDC) and increments the
 * shared {@link AgentLoopStats} tool-call counter.
 *
 * <p>When an {@link AgentLoopGuard} is supplied (production path), the guard's
 * {@code max-tool-calls} gate is evaluated before the delegate runs: over-limit calls
 * are refused with an explicit error string and never reach the underlying tool. This
 * is the single choke point shared by built-in Harness tools, orchestration tools and
 * MCP callbacks.
 *
 * <p>Why this is needed: Spring AI executes tool callbacks on its own threads (the
 * streaming path runs tool execution on Reactor's {@code boundedElastic()} scheduler),
 * where the servlet thread's ThreadLocal/MDC context is absent. Without propagation,
 * tool logs lose {@code [traceId]} and tool-internal trace events (e.g.
 * {@code knowledge_tool.search}, {@code wiki_search}, {@code vector_recall}) are
 * written with a fresh random trace id and NULL user/session.
 *
 * <p>The context is bound before invoking the delegate and restored in a
 * {@code finally} block (including the exception path). When there is no parent
 * context, the thread-local/MDC are cleared before and after execution so pooled
 * threads cannot retain another request's context.
 */
public class TraceContextToolCallback implements ToolCallback {

    private final ToolCallback delegate;
    private final TraceContext traceContext;
    private final AgentLoopStats stats;
    private final AgentLoopGuard guard;

    public TraceContextToolCallback(ToolCallback delegate, TraceContext traceContext, AgentLoopStats stats) {
        this(delegate, traceContext, stats, null);
    }

    public TraceContextToolCallback(ToolCallback delegate, TraceContext traceContext,
                                    AgentLoopStats stats, AgentLoopGuard guard) {
        this.delegate = delegate;
        this.traceContext = traceContext;
        this.stats = stats;
        this.guard = guard;
    }

    @Override
    public ToolDefinition getToolDefinition() {
        return delegate.getToolDefinition();
    }

    @Override
    public ToolMetadata getToolMetadata() {
        return delegate.getToolMetadata();
    }

    @Override
    public String call(String toolInput) {
        return callWithTrace(() -> delegate.call(toolInput));
    }

    @Override
    public String call(String toolInput, ToolContext toolContext) {
        return callWithTrace(() -> delegate.call(toolInput, toolContext));
    }

    /** Visible for tests: the captured request trace context. */
    TraceContext traceContext() {
        return traceContext;
    }

    private String callWithTrace(Supplier<String> action) {
        if (guard != null) {
            if (!guard.tryAcquireToolCall()) {
                return "Error: " + guard.limitMessage();
            }
        } else if (stats != null) {
            stats.incrementToolCalls();
        }
        TraceContext previous = TraceContextHolder.get();
        if (traceContext != null) {
            TraceContextHolder.start(traceContext);
        } else {
            TraceContextHolder.clear();
        }
        try {
            return action.get();
        } finally {
            if (previous != null) {
                TraceContextHolder.start(previous);
            } else {
                TraceContextHolder.clear();
            }
        }
    }
}
