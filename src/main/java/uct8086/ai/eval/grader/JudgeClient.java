package uct8086.ai.eval.grader;

/**
 * Abstraction over the LLM call used by the judge grader so tests can mock it without
 * any real model/network call.
 */
public interface JudgeClient {

    JudgeResponse complete(JudgeRequest request);

    record JudgeRequest(String model, String systemPrompt, String userPrompt,
                        int maxTokens, double temperature) {
    }

    record JudgeResponse(String content, long inputTokens, long outputTokens, String model) {
    }
}
