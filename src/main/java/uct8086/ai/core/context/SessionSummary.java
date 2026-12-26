package uct8086.ai.core.context;

import java.time.LocalDateTime;

/**
 * Domain view of one immutable summary version row in {@code harness_session_summary}.
 * Older versions are kept for replay/rebuild; the latest active version is the row with
 * the largest {@code version} for a session.
 */
public record SessionSummary(
        Long id,
        Long userId,
        String sessionId,
        int version,
        long upToMessageId,
        String summaryText,
        String summaryJson,
        String pinnedFactsJson,
        int tokenCount,
        int sourceMessageCount,
        String model,
        String promptVersion,
        long durationMs,
        LocalDateTime createdAt
) {
}
