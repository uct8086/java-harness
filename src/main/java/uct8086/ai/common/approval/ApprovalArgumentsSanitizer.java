package uct8086.ai.common.approval;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Produces a bounded, redacted view of tool arguments for approval events, traces
 * and logs. Sensitive keys (passwords, tokens, keys, cookies, ...) are replaced with
 * {@code "***"} and long values are truncated so secrets never leave the server.
 */
public final class ApprovalArgumentsSanitizer {

    /** Maximum number of top-level argument entries kept. */
    public static final int MAX_ENTRIES = 20;
    /** Maximum characters kept per argument value. */
    public static final int MAX_VALUE_CHARS = 300;
    /** Maximum total characters across all kept argument values. */
    public static final int MAX_TOTAL_CHARS = 2000;

    private static final String REDACTED = "***";

    private static final Set<String> SENSITIVE_KEY_FRAGMENTS = Set.of(
            "password", "passwd", "pwd", "secret", "token", "api_key", "apikey",
            "api-key", "authorization", "cookie", "credential", "private_key",
            "privatekey", "access_key", "accesskey", "session_key", "sessionkey");

    private ApprovalArgumentsSanitizer() {
    }

    /**
     * Sanitize a raw tool argument map. Never returns {@code null}; keys/values are
     * converted to strings, sensitive keys redacted and values truncated.
     */
    public static Map<String, Object> sanitize(Map<String, Object> arguments) {
        return sanitize(arguments, 0);
    }

    private static Map<String, Object> sanitize(Map<String, Object> arguments, int depth) {
        Map<String, Object> safe = new LinkedHashMap<>();
        if (arguments == null || arguments.isEmpty()) {
            return safe;
        }
        if (depth > 4) {
            return safe;
        }
        int totalChars = 0;
        int entries = 0;
        for (Map.Entry<String, Object> entry : arguments.entrySet()) {
            if (entries >= MAX_ENTRIES) {
                safe.put("_truncated", "more arguments omitted");
                break;
            }
            String key = entry.getKey() == null ? "null" : entry.getKey();
            if (isSensitiveKey(key)) {
                safe.put(key, REDACTED);
                entries++;
                continue;
            }
            if (entry.getValue() instanceof Map<?, ?> nestedMap) {
                Map<String, Object> stringKeyed = new LinkedHashMap<>();
                for (Map.Entry<?, ?> nested : nestedMap.entrySet()) {
                    String nestedKey = nested.getKey() == null ? "null" : String.valueOf(nested.getKey());
                    stringKeyed.put(nestedKey, nested.getValue());
                }
                Map<String, Object> nestedSafe = sanitize(stringKeyed, depth + 1);
                String serialized = String.valueOf(nestedSafe);
                if (totalChars + serialized.length() > MAX_TOTAL_CHARS) {
                    safe.put("_truncated", "arguments truncated");
                    break;
                }
                safe.put(key, nestedSafe);
                totalChars += serialized.length();
                entries++;
                continue;
            }
            String value = stringify(entry.getValue());
            if (totalChars + value.length() > MAX_TOTAL_CHARS) {
                int room = Math.max(0, MAX_TOTAL_CHARS - totalChars);
                if (room > 0) {
                    safe.put(key, value.substring(0, room) + "...");
                }
                safe.put("_truncated", "arguments truncated");
                break;
            }
            if (value.length() > MAX_VALUE_CHARS) {
                value = value.substring(0, MAX_VALUE_CHARS) + "...";
            }
            safe.put(key, value);
            totalChars += value.length();
            entries++;
        }
        return safe;
    }

    /** Whether a key name likely carries a secret value. */
    public static boolean isSensitiveKey(String key) {
        if (key == null) {
            return false;
        }
        String normalized = key.trim().toLowerCase(Locale.ROOT);
        for (String fragment : SENSITIVE_KEY_FRAGMENTS) {
            if (normalized.contains(fragment)) {
                return true;
            }
        }
        return false;
    }

    private static String stringify(Object value) {
        if (value == null) {
            return "";
        }
        try {
            String text = value instanceof Map || value instanceof Iterable
                    ? String.valueOf(value) : value.toString();
            return text == null ? "" : text;
        } catch (Exception e) {
            return "<unprintable>";
        }
    }
}
