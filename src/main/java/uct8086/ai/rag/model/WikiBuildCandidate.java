package uct8086.ai.rag.model;

import uct8086.ai.rag.wiki.WikiBuildService;

/**
 * One source chunk candidate selected for wiki compilation (internal to
 * {@link WikiBuildService}).
 */
public record WikiBuildCandidate(
        String chunkId,
        String documentId,
        String title,
        String sectionPath,
        String content,
        String contentHash,
        String collection) {
}
