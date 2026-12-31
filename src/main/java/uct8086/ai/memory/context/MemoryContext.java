package uct8086.ai.memory.context;

import java.util.List;

/**
 * A budget-bounded memory context block ready to append to the system prompt.
 *
 * @param text            rendered memory block (empty when nothing was injected)
 * @param injectedIds     ids of memories included in {@code text}
 * @param estimatedTokens rough token estimate (chars / 2, matching AgentEngine's heuristic)
 * @param totalCandidates distinct candidates considered before budget truncation
 */
public record MemoryContext(String text, List<String> injectedIds, int estimatedTokens, int totalCandidates) {

    public MemoryContext {
        text = text == null ? "" : text;
        injectedIds = injectedIds == null ? List.of() : List.copyOf(injectedIds);
    }

    public static MemoryContext empty() {
        return new MemoryContext("", List.of(), 0, 0);
    }

    public boolean isEmpty() {
        return text.isBlank();
    }
}
