package uct8086.ai.core.tool;

import java.io.EOFException;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.file.AccessDeniedException;
import java.nio.file.NoSuchFileException;
import java.util.Locale;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.ResourceAccessException;

import uct8086.ai.common.enums.ToolErrorType;
import uct8086.ai.common.exception.PermissionDeniedException;
import uct8086.ai.common.exception.ToolExecutionException;
import uct8086.ai.core.tools.WorkspaceBoundaryException;

/**
 * Pure, deterministic classifier mapping tool exceptions / error messages / MCP errors
 * to {@link ToolErrorType}.
 *
 * <p>Only clearly transient failures (timeouts, connection/IO resets, HTTP 408/429/5xx,
 * rate limits) are classified as {@link ToolErrorType#TRANSIENT}. Anything not
 * confidently recognized stays {@link ToolErrorType#UNKNOWN}, which is conservatively
 * non-retryable. The classifier never inspects or logs raw tool arguments.
 */
public final class ToolErrorClassifier {

    private static final Pattern STATUS_5XX_OR_429 = Pattern.compile(
            "(?:status|code|http|error|returned)[^0-9]{0,12}(408|429|5\\d\\d)\\b");
    private static final Pattern STATUS_CODE_5XX_OR_429 = Pattern.compile("\\b(408|429|5\\d\\d)\\b");
    private static final Pattern INVALID_4XX = Pattern.compile(
            "(?:status|code|http|returned)[^0-9]{0,12}(400|404|401|403|422)\\b");

    private ToolErrorClassifier() {
    }

    /**
     * Classify an exception (walking the cause chain so wrapped transport failures are
     * recognized). {@code null} classifies as {@link ToolErrorType#UNKNOWN}.
     */
    public static ToolErrorType classify(Throwable throwable) {
        if (throwable == null) {
            return ToolErrorType.UNKNOWN;
        }
        Throwable current = throwable;
        int depth = 0;
        ToolErrorType best = null;
        while (current != null && depth++ < 12) {
            ToolErrorType type = classifySingle(current);
            if (type != null) {
                // Prefer the most specific recognized type on the chain.
                if (best == null || (best == ToolErrorType.UNKNOWN && type != ToolErrorType.UNKNOWN)) {
                    best = type;
                }
                if (best != ToolErrorType.UNKNOWN && best != ToolErrorType.INTERNAL) {
                    return best;
                }
            }
            if (current.getCause() == current) {
                break;
            }
            current = current.getCause();
        }
        if (best != null) {
            return best;
        }
        return classifyMessage(throwable.getMessage());
    }

    private static ToolErrorType classifySingle(Throwable t) {
        if (t instanceof PermissionDeniedException || t instanceof SecurityException
                || t instanceof AccessDeniedException) {
            return ToolErrorType.PERMISSION_DENIED;
        }
        if (t instanceof WorkspaceBoundaryException) {
            return ToolErrorType.PERMISSION_DENIED;
        }
        if (t instanceof NoSuchFileException || t instanceof FileNotFoundException) {
            return ToolErrorType.NOT_FOUND;
        }
        if (t instanceof CancellationException || t instanceof InterruptedException) {
            return ToolErrorType.UNKNOWN;
        }
        if (t instanceof TimeoutException || t instanceof SocketTimeoutException
                || t instanceof ConnectException || t instanceof SocketException
                || t instanceof EOFException || t instanceof ResourceAccessException) {
            return ToolErrorType.TRANSIENT;
        }
        if (t instanceof HttpStatusCodeException statusException) {
            return classifyHttpStatus(statusException.getStatusCode().value());
        }
        if (t instanceof IllegalArgumentException || t instanceof NumberFormatException) {
            return ToolErrorType.VALIDATION;
        }
        if (t instanceof IOException) {
            // Generic IO failures (timeouts, transient streams, disk hiccups) are treated
            // as transient; not-found/access-denied subclasses were handled above.
            return ToolErrorType.TRANSIENT;
        }
        String simpleName = t.getClass().getSimpleName();
        if (simpleName.contains("Timeout") || simpleName.contains("ConnectionReset")
                || simpleName.contains("PrematureClose") || simpleName.contains("ConnectionClosed")
                || simpleName.contains("PrematurelyClosed")) {
            return ToolErrorType.TRANSIENT;
        }
        if (simpleName.contains("JsonParse") || simpleName.contains("JsonMapping")
                || simpleName.contains("NumberFormat") || simpleName.contains("Validation")) {
            return ToolErrorType.VALIDATION;
        }
        if (t instanceof ToolExecutionException) {
            if (t.getCause() != null && t.getCause() != t) {
                return null; // let cause chain decide, message fallback below
            }
            return classifyMessage(t.getMessage());
        }
        if (t instanceof NullPointerException || t instanceof IllegalStateException) {
            // IllegalStateException can carry transient/validation messages from adapters.
            ToolErrorType byMessage = classifyMessage(t.getMessage());
            return byMessage != ToolErrorType.UNKNOWN ? byMessage : ToolErrorType.INTERNAL;
        }
        return classifyMessage(t.getMessage());
    }

    private static ToolErrorType classifyHttpStatus(int status) {
        if (status == 408 || status == 429 || status >= 500) {
            return ToolErrorType.TRANSIENT;
        }
        if (status == 401 || status == 403) {
            return ToolErrorType.PERMISSION_DENIED;
        }
        if (status == 404) {
            return ToolErrorType.NOT_FOUND;
        }
        if (status >= 400 && status < 500) {
            return ToolErrorType.VALIDATION;
        }
        return ToolErrorType.UNKNOWN;
    }

    /**
     * Classify an error message (e.g. legacy {@code ToolResult.error(text)}, MCP error
     * payloads, sandbox result errors). Unknown messages return {@code UNKNOWN}.
     */
    public static ToolErrorType classifyMessage(String message) {
        if (message == null || message.isBlank()) {
            return ToolErrorType.UNKNOWN;
        }
        String lower = message.toLowerCase(Locale.ROOT);

        // Permission / policy denials.
        if (containsAny(lower, "permission denied", "access denied", "forbidden",
                "unauthorized", "read-only mode", "plan mode", "path denied by rule",
                "escapes working directory", "escapes the workspace", "not allowed",
                "not permitted", "已拒绝", "审批", "拒绝执行", "权限拒绝")) {
            return ToolErrorType.PERMISSION_DENIED;
        }
        // Not found.
        if (containsAny(lower, "not found", "no such file", "does not exist",
                "unknown tool", "no sub-agent named", "404")) {
            return ToolErrorType.NOT_FOUND;
        }
        // Validation / format.
        if (containsAny(lower, "missing required", "required argument", "invalid ",
                "invalid argument", "unknown argument", "must be ", "must not be",
                "out of range", "exceeds ", "too long", "too large", "blank",
                "nul byte", "parse error", "failed to parse", "schema",
                "numberformatexception", "json parse", "字段", "参数错误")) {
            return ToolErrorType.VALIDATION;
        }
        // Transient failures (timeout / connection / HTTP 408/429/5xx / MCP/IO).
        if (containsAny(lower, "timeout", "timed out", "connection reset", "connection refused",
                "connection closed", "connection aborted", "broken pipe", "reset by peer",
                "temporarily unavailable", "temporary failure", "too many requests",
                "rate limit", "rate_limit", "service unavailable", "bad gateway",
                "gateway timeout", "request timeout", "prematurely closed",
                "premature close", "eof", "socket", "超时", "连接失败", "连接重置",
                "暂时不可用", "服务暂不可用", "限流")) {
            return ToolErrorType.TRANSIENT;
        }
        if (STATUS_5XX_OR_429.matcher(lower).find() || STATUS_CODE_5XX_OR_429.matcher(lower).find()) {
            return ToolErrorType.TRANSIENT;
        }
        if (INVALID_4XX.matcher(lower).find()) {
            if (lower.contains("401") || lower.contains("403")) {
                return ToolErrorType.PERMISSION_DENIED;
            }
            if (lower.contains("404")) {
                return ToolErrorType.NOT_FOUND;
            }
            return ToolErrorType.VALIDATION;
        }
        // Business rejections / conflicts.
        if (containsAny(lower, "conflict", "already exists", "already running",
                "no memory found", "multiple memories match", "not owned",
                "not running", "provided either", "provide either", "in progress",
                "正在执行", "冲突", "不存在匹配")) {
            return ToolErrorType.BUSINESS;
        }
        // Internal errors.
        if (containsAny(lower, "internal error", "unexpected error", "nullpointer",
                "null pointer", "assertionerror", "stack overflow")) {
            return ToolErrorType.INTERNAL;
        }
        return ToolErrorType.UNKNOWN;
    }

    /**
     * Effective type for a tool error result: an explicit non-UNKNOWN type wins; an
     * UNKNOWN result from a legacy tool is re-classified from its message.
     */
    public static ToolErrorType effectiveType(ToolErrorType explicit, String message) {
        if (explicit != null && explicit != ToolErrorType.UNKNOWN) {
            return explicit;
        }
        return classifyMessage(message);
    }

    private static boolean containsAny(String haystack, String... needles) {
        for (String needle : needles) {
            if (haystack.contains(needle)) {
                return true;
            }
        }
        return false;
    }
}
