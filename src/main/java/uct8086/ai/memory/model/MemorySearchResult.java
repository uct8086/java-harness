package uct8086.ai.memory.model;

import java.util.List;

/**
 * Result of a memory search.
 *
 * @param entries         matched active memories after filtering, priority sorting and topK truncation
 * @param strategy        which retrieval path contributed: {@code vector}, {@code keyword}, {@code hybrid} or {@code none}
 * @param totalCandidates distinct candidates considered before topK truncation
 */
public record MemorySearchResult(List<MemoryEntry> entries, String strategy, int totalCandidates) {

    public MemorySearchResult {
        entries = entries == null ? List.of() : List.copyOf(entries);
    }

    public static MemorySearchResult empty() {
        return new MemorySearchResult(List.of(), "none", 0);
    }

    public boolean isEmpty() {
        return entries.isEmpty();
    }
}
