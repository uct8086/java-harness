package uct8086.ai.memory.support;

/**
 * Robust extraction of the JSON root value from an LLM response that may be wrapped in
 * markdown code fences or surrounding prose. Supports both JSON objects ({@code {...}}) and
 * legacy arrays ({@code [...]}); the earliest opening bracket wins.
 */
public final class MemoryLlmJson {

    private MemoryLlmJson() {
    }

    public static String stripWrapper(String response) {
        String s = response == null ? "" : response.trim();
        if (s.startsWith("```")) {
            int firstNewline = s.indexOf('\n');
            if (firstNewline >= 0) {
                s = s.substring(firstNewline + 1);
            } else {
                s = s.substring(3);
            }
            s = s.trim();
            if (s.endsWith("```")) {
                s = s.substring(0, s.length() - 3);
            }
            s = s.trim();
        }
        int objStart = s.indexOf('{');
        int arrStart = s.indexOf('[');
        boolean preferArray = arrStart >= 0 && (objStart < 0 || arrStart < objStart);
        if (preferArray) {
            int end = s.lastIndexOf(']');
            if (end > arrStart) {
                return s.substring(arrStart, end + 1);
            }
            return "[]";
        }
        if (objStart >= 0) {
            int end = s.lastIndexOf('}');
            if (end > objStart) {
                return s.substring(objStart, end + 1);
            }
        }
        return s;
    }
}
