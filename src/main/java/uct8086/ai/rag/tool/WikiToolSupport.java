package uct8086.ai.rag.tool;

import uct8086.ai.common.model.ToolExecutionContext;
import uct8086.ai.core.session.SessionManager;

/**
 * Shared helpers for wiki tools: reuse knowledge tool user-id resolution (strictly from
 * the server-side session context, never model-supplied arguments) and small formatters.
 */
final class WikiToolSupport {

    private WikiToolSupport() {
    }

    static String sessionId(ToolExecutionContext context) {
        return KnowledgeToolSupport.sessionId(context);
    }

    static Long resolveUserId(SessionManager sessionManager, ToolExecutionContext context) {
        return KnowledgeToolSupport.resolveUserId(sessionManager, context);
    }

    static String trimToNull(Object raw) {
        return KnowledgeToolSupport.trimToNull(raw);
    }

    static int parseTopK(Object raw, int defaultValue) {
        return KnowledgeToolSupport.parseTopK(raw, defaultValue);
    }

    static String truncate(String value, int max) {
        return KnowledgeToolSupport.truncate(value, max);
    }
}
