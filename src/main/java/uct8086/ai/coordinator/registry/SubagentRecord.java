package uct8086.ai.coordinator.registry;

import uct8086.ai.coordinator.registry.SubagentRegistry;

/**
 * JSON payload persisted per sub-agent in Redis ({@code harness:subagent:{userId}:{name}}).
 * Timestamps are epoch milliseconds so the payload needs no JavaTime module.
 */
record SubagentRecord(
        String name,
        String role,
        String task,
        String sessionId,
        String status,
        int depth,
        String parentName,
        String token,
        long createdAt,
        long updatedAt,
        String lastResponse
) {
    SubagentRegistry.SubagentState toState(Long userId) {
        return new SubagentRegistry.SubagentState(userId, name, role, task, depth,
                parentName, token, createdAt, sessionId,
                parseStatus(status), lastResponse, updatedAt);
    }

    static String statusOf(SubagentRegistry.Status status) {
        return status == null ? SubagentRegistry.Status.RUNNING.name() : status.name();
    }

    static SubagentRegistry.Status parseStatus(String raw) {
        if (raw == null) {
            return SubagentRegistry.Status.RUNNING;
        }
        try {
            return SubagentRegistry.Status.valueOf(raw);
        } catch (IllegalArgumentException e) {
            return SubagentRegistry.Status.FAILED;
        }
    }
}
