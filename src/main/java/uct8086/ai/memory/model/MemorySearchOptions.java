package uct8086.ai.memory.model;

import uct8086.ai.memory.service.MemoryService;

/**
 * Options for {@link MemoryService#search(Long, String, MemorySearchOptions)}.
 *
 * @param topK     maximum entries to return (non-positive = configured default)
 * @param category optional category filter (case-insensitive)
 * @param kind     optional kind filter ({@code fact}/{@code preference}/{@code rule}/{@code summary})
 */
public record MemorySearchOptions(int topK, String category, String kind) {

    public static MemorySearchOptions of(int topK) {
        return new MemorySearchOptions(topK, null, null);
    }

    public static MemorySearchOptions defaults(int topK) {
        return new MemorySearchOptions(topK, null, null);
    }
}
