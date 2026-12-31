package uct8086.ai.memory.tool;

import uct8086.ai.common.model.ToolExecutionContext;
import uct8086.ai.core.session.SessionManager;

import java.util.Optional;

/**
 * Shared helpers for memory tools: resolve the caller's user id strictly from the
 * server-side session context (never from model-supplied arguments).
 */
final class MemoryToolSupport {

    private MemoryToolSupport() {
    }

    static String sessionId(ToolExecutionContext context) {
        return context == null ? null : context.sessionId();
    }

    static Long resolveUserId(SessionManager sessionManager, ToolExecutionContext context) {
        if (sessionManager == null || context == null || context.sessionId() == null
                || context.sessionId().isBlank()) {
            return null;
        }
        try {
            Optional<Long> userId = sessionManager.resolveUserId(context.sessionId());
            return userId == null ? null : userId.orElse(null);
        } catch (Exception e) {
            return null;
        }
    }
}
