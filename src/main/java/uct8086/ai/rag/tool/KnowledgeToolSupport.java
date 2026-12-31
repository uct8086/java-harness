package uct8086.ai.rag.tool;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import uct8086.ai.common.model.ToolExecutionContext;
import uct8086.ai.core.session.SessionManager;

import java.time.Duration;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Shared helpers for knowledge tools: resolve the caller's user id strictly from the
 * server-side session context (never model-supplied arguments), argument parsing, output
 * truncation and best-effort Redis consumed-chunk dedup.
 */
final class KnowledgeToolSupport {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeToolSupport.class);
    static final String CONSUMED_KEY_PREFIX = "harness:knowledge:consumed:";

    private KnowledgeToolSupport() {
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

    static String trimToNull(Object raw) {
        if (raw == null) {
            return null;
        }
        String value = raw.toString().trim();
        return value.isEmpty() ? null : value;
    }

    static int parseTopK(Object raw, int defaultValue) {
        if (raw == null) {
            return defaultValue;
        }
        if (raw instanceof Number n) {
            return n.intValue();
        }
        try {
            return Integer.parseInt(raw.toString().trim());
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    static String truncate(String value, int max) {
        if (value == null) {
            return "";
        }
        String trimmed = value.trim();
        return trimmed.length() <= max ? trimmed : trimmed.substring(0, max) + "…";
    }

    static String consumedKey(String sessionId) {
        return CONSUMED_KEY_PREFIX + sessionId;
    }

    /** Best-effort read of the per-session consumed chunk ids; Redis failure degrades to empty. */
    static Set<String> loadConsumed(StringRedisTemplate redis, String sessionId) {
        if (redis == null || sessionId == null || sessionId.isBlank()) {
            return Set.of();
        }
        try {
            Set<String> members = redis.opsForSet().members(consumedKey(sessionId));
            return members == null || members.isEmpty() ? Set.of() : new HashSet<>(members);
        } catch (Exception e) {
            log.debug("[KNOWLEDGE-TOOL] failed to read consumed ids (Redis best-effort): {}", e.getMessage());
            return Set.of();
        }
    }

    /**
     * Best-effort record of returned chunk ids in the per-session Redis set (TTL + cap).
     * Any Redis failure is swallowed and never blocks the tool result.
     */
    static void recordConsumed(StringRedisTemplate redis, String sessionId, List<String> chunkIds,
                               int ttlSeconds, int maxIds) {
        if (redis == null || sessionId == null || sessionId.isBlank() || chunkIds == null || chunkIds.isEmpty()) {
            return;
        }
        List<String> ids = new LinkedHashSet<>(chunkIds).stream()
                .filter(id -> id != null && !id.isBlank())
                .toList();
        if (ids.isEmpty()) {
            return;
        }
        try {
            String key = consumedKey(sessionId);
            redis.opsForSet().add(key, ids.toArray(String[]::new));
            if (maxIds > 0) {
                Long size = redis.opsForSet().size(key);
                if (size != null && size > maxIds) {
                    // Cap the set: keep only the most recently returned ids (bounded).
                    redis.delete(key);
                    List<String> bounded = ids.size() > maxIds ? ids.subList(ids.size() - maxIds, ids.size()) : ids;
                    redis.opsForSet().add(key, bounded.toArray(String[]::new));
                }
            }
            if (ttlSeconds > 0) {
                redis.expire(key, Duration.ofSeconds(ttlSeconds));
            }
        } catch (Exception e) {
            log.debug("[KNOWLEDGE-TOOL] failed to record consumed ids (Redis best-effort): {}", e.getMessage());
        }
    }
}
