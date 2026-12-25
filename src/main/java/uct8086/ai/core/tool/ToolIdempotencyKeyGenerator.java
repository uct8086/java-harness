package uct8086.ai.core.tool;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Deterministic idempotency-key / arguments-hash helper for tool invocation journaling.
 *
 * <p>Design:
 * <ul>
 *   <li>{@code arguments_hash} = SHA-256 of canonical (key-sorted) arguments JSON.</li>
 *   <li>Side-effecting tools: {@code idem:} + SHA-256 of
 *       {@code userId | runId (or sessionId) | toolName | argumentsHash | toolCallId?}.
 *       When a caller provides {@code toolCallId} it participates in the key; otherwise
 *       identical arguments in the same run resolve to the same key (natural
 *       dedupe key, e.g. same file path + content).</li>
 *   <li>Read-only tools: {@code audit:} + SHA-256 of the same tuple; if no
 *       {@code toolCallId} is supplied a random nonce keeps every audit row distinct
 *       (idempotency caching is only enforced for side-effecting tools).</li>
 *   <li>Keys are always 70-71 chars, fitting the unique index
 *       {@code (user_id, idempotency_key)} safely.</li>
 * </ul>
 */
public final class ToolIdempotencyKeyGenerator {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private ToolIdempotencyKeyGenerator() {
    }

    /** SHA-256 hex of canonical (recursively key-sorted) arguments JSON. */
    public static String argumentsHash(Map<String, Object> arguments) {
        String canonical;
        try {
            canonical = MAPPER.writeValueAsString(canonicalize(arguments == null ? Map.of() : arguments));
        } catch (Exception e) {
            canonical = String.valueOf(arguments);
        }
        return sha256Hex(canonical);
    }

    /**
     * Build the deterministic idempotency key.
     *
     * @param sideEffect   true for write/side-effecting tools (enforces replay semantics),
     *                     false for read-only audit rows
     */
    public static String idempotencyKey(Long userId, String runId, String sessionId,
                                        String toolCallId, String toolName,
                                        Map<String, Object> arguments, boolean sideEffect) {
        String argsHash = argumentsHash(arguments);
        return idempotencyKey(userId, runId, sessionId, toolCallId, toolName, argsHash, sideEffect);
    }

    public static String idempotencyKey(Long userId, String runId, String sessionId,
                                        String toolCallId, String toolName,
                                        String argumentsHash, boolean sideEffect) {
        StringBuilder raw = new StringBuilder();
        raw.append("u=").append(userId == null ? "0" : userId);
        if (runId != null && !runId.isBlank()) {
            raw.append("|r=").append(runId);
        } else {
            raw.append("|s=").append(sessionId == null ? "-" : sessionId);
        }
        raw.append("|t=").append(toolName == null ? "-" : toolName);
        raw.append("|a=").append(argumentsHash == null ? "-" : argumentsHash);
        if (toolCallId != null && !toolCallId.isBlank()) {
            raw.append("|c=").append(toolCallId);
        }
        if (!sideEffect && (toolCallId == null || toolCallId.isBlank())) {
            raw.append("|n=").append(UUID.randomUUID());
        }
        String prefix = sideEffect ? "idem:" : "audit:";
        return prefix + sha256Hex(raw.toString());
    }

    public static String sha256Hex(String text) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(
                    (text == null ? "" : text).getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }

    private static Object canonicalize(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> sorted = new TreeMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                sorted.put(String.valueOf(entry.getKey()), canonicalize(entry.getValue()));
            }
            return sorted;
        }
        if (value instanceof Iterable<?> iterable) {
            List<Object> list = new ArrayList<>();
            for (Object item : iterable) {
                list.add(canonicalize(item));
            }
            return list;
        }
        if (value instanceof Object[] array) {
            List<Object> list = new ArrayList<>();
            for (Object item : array) {
                list.add(canonicalize(item));
            }
            return list;
        }
        if (value instanceof Number || value instanceof Boolean || value instanceof CharSequence) {
            return value;
        }
        return new LinkedHashMap<>(Map.of("value", String.valueOf(value)));
    }
}
