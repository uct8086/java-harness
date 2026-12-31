package uct8086.ai.rag.context;

import java.util.List;

/**
 * Budget-bounded RAG context block ready to append to the system prompt.
 *
 * @param text             rendered block (empty when nothing was injected)
 * @param citations        numbered source citations included in {@code text}
 * @param injectedChunkIds chunk ids injected into {@code text}
 * @param estimatedTokens  rough token estimate (chars / 2)
 * @param route            {@code classic} (phase A), later also {@code wiki} / {@code none}
 * @param strategy         retrieval strategy of the underlying search
 */
public record RagContext(
        String text,
        List<RagCitation> citations,
        List<String> injectedChunkIds,
        int estimatedTokens,
        String route,
        String strategy) {

    public RagContext {
        text = text == null ? "" : text;
        citations = citations == null ? List.of() : List.copyOf(citations);
        injectedChunkIds = injectedChunkIds == null ? List.of() : List.copyOf(injectedChunkIds);
        route = route == null ? "none" : route;
        strategy = strategy == null ? "none" : strategy;
    }

    public static RagContext empty() {
        return new RagContext("", List.of(), List.of(), 0, "none", "none");
    }

    public boolean isEmpty() {
        return text.isBlank();
    }
}
