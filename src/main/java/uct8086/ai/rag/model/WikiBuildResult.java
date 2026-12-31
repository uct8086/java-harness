package uct8086.ai.rag.model;

import java.util.List;

/**
 * Outcome of a wiki build/rebuild operation.
 */
public record WikiBuildResult(
        boolean success,
        KnowledgeWikiDetail wiki,
        String error,
        String status,
        List<String> sourceChunkIds,
        long inputTokens,
        long outputTokens,
        double cost) {

    public WikiBuildResult {
        sourceChunkIds = sourceChunkIds == null ? List.of() : List.copyOf(sourceChunkIds);
    }

    public static WikiBuildResult failure(String error, List<String> sourceChunkIds,
                                          long inputTokens, long outputTokens, double cost) {
        return new WikiBuildResult(false, null, error, "failed",
                sourceChunkIds == null ? List.of() : sourceChunkIds,
                inputTokens, outputTokens, cost);
    }

    public static WikiBuildResult failure(String error) {
        return failure(error, List.of(), 0L, 0L, 0.0);
    }
}
