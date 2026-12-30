package uct8086.ai.vector;

import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

import java.util.concurrent.TimeUnit;

/**
 * Micrometer metrics for the derived pgvector index.
 *
 * <p>Tags carry only non-sensitive metadata: source type, operation, result/reason.
 * Never embeds content, secrets, query text or embedding values.
 */
@Component
public class VectorIndexMetrics {

    private final MeterRegistry registry;

    public VectorIndexMetrics(MeterRegistry registry) {
        this.registry = registry;
    }

    public void recordIndex(String sourceType, int indexed, int skipped, int failed, long durationMs) {
        String source = safe(sourceType);
        if (indexed > 0) {
            registry.counter("harness.vector.index", "source_type", source, "result", "indexed")
                    .increment(indexed);
        }
        if (skipped > 0) {
            registry.counter("harness.vector.index", "source_type", source, "result", "skipped")
                    .increment(skipped);
        }
        if (failed > 0) {
            registry.counter("harness.vector.index", "source_type", source, "result", "failed")
                    .increment(failed);
        }
        registry.timer("harness.vector.index.duration", "source_type", source)
                .record(Math.max(0L, durationMs), TimeUnit.MILLISECONDS);
    }

    public void recordSearch(String sourceType, String result, long durationMs) {
        String source = safe(sourceType);
        String outcome = result == null || result.isBlank() ? "unknown" : result;
        registry.counter("harness.vector.search", "source_type", source, "result", outcome).increment();
        registry.timer("harness.vector.search.duration", "source_type", source)
                .record(Math.max(0L, durationMs), TimeUnit.MILLISECONDS);
    }

    public void recordDelete(String sourceType, String result, int count) {
        registry.counter("harness.vector.delete", "source_type", safe(sourceType),
                "result", result == null || result.isBlank() ? "unknown" : result)
                .increment(Math.max(1, count));
    }

    public void recordFallback(String operation, String reason) {
        registry.counter("harness.vector.fallback",
                "operation", operation == null || operation.isBlank() ? "unknown" : operation,
                "reason", reason == null || reason.isBlank() ? "unknown" : reason).increment();
    }

    public void recordRebuild(String sourceType, String result, int count, long durationMs) {
        String source = safe(sourceType);
        registry.counter("harness.vector.rebuild", "source_type", source,
                "result", result == null || result.isBlank() ? "unknown" : result)
                .increment(Math.max(1, count));
        registry.timer("harness.vector.rebuild.duration", "source_type", source)
                .record(Math.max(0L, durationMs), TimeUnit.MILLISECONDS);
    }

    private static String safe(String value) {
        return value == null || value.isBlank() ? "unknown" : value;
    }
}
