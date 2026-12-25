package uct8086.ai.core.engine;

import java.util.Map;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.metadata.ToolMetadata;

import uct8086.ai.common.approval.ApprovalArgumentsSanitizer;
import uct8086.ai.common.approval.ApprovalRequest;
import uct8086.ai.common.approval.ApprovalResult;
import uct8086.ai.common.approval.ApprovalStatus;
import uct8086.ai.common.approval.ToolApprovalHandler;
import uct8086.ai.common.enums.ToolCategory;
import uct8086.ai.common.enums.ToolErrorType;
import uct8086.ai.common.enums.ToolInvocationStatus;
import uct8086.ai.common.model.PermissionResult;
import uct8086.ai.common.model.ToolExecutionContext;
import uct8086.ai.common.model.ToolResult;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.core.permission.PermissionChecker;
import uct8086.ai.core.tool.ToolErrorClassifier;
import uct8086.ai.core.tool.ToolInvocationJournalService;

/**
 * Wraps a non-{@code HarnessTool} callback (MCP tools, adapters) so it goes through the
 * same server-side {@link PermissionChecker} policy as built-in tools.
 *
 * <p>MCP tools are conservatively treated as <b>non-read-only</b> ({@code readOnly=false}):
 * the harness cannot verify the side effects of an external server, so READ_ONLY and
 * PLAN_MODE reject them, AUTO allows them, and DEFAULT requires explicit user approval
 * through the request's {@link ToolApprovalHandler} (fail-closed when no approval channel
 * exists or the decision is denied/timed out/cancelled). Model-supplied arguments such
 * as {@code __read_only} are never trusted.
 */
public class PermissionAwareToolCallback implements ToolCallback {

    private static final Logger log = LoggerFactory.getLogger(PermissionAwareToolCallback.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final ToolCallback delegate;
    private final PermissionChecker permissionChecker;
    private final ToolExecutionContext context;
    private final ToolInvocationJournalService journalService;
    private final HarnessProperties properties;

    public PermissionAwareToolCallback(ToolCallback delegate,
                                       PermissionChecker permissionChecker,
                                       ToolExecutionContext context) {
        this(delegate, permissionChecker, context, null, new HarnessProperties());
    }

    public PermissionAwareToolCallback(ToolCallback delegate,
                                       PermissionChecker permissionChecker,
                                       ToolExecutionContext context,
                                       ToolInvocationJournalService journalService,
                                       HarnessProperties properties) {
        this.delegate = delegate;
        this.permissionChecker = permissionChecker;
        this.context = context;
        this.journalService = journalService;
        this.properties = properties != null ? properties : new HarnessProperties();
    }

    @Override
    public ToolDefinition getToolDefinition() {
        return delegate.getToolDefinition();
    }

    @Override
    public ToolMetadata getToolMetadata() {
        return delegate.getToolMetadata();
    }

    @Override
    public String call(String toolInput) {
        return call(toolInput, null);
    }

    @Override
    public String call(String toolInput, ToolContext toolContext) {
        long startedAtMs = System.currentTimeMillis();
        String toolName = delegate.getToolDefinition() != null
                ? delegate.getToolDefinition().name() : "unknown";
        Map<String, Object> arguments = parseArguments(toolInput);
        PermissionResult result = permissionChecker.check(toolName, arguments, context, false);
        if (result != null && result.isDenied()) {
            log.info("[PERMISSION-DENIED] tool={} reason={}", toolName, result.reason());
            recordRejection(toolName, arguments, ToolInvocationStatus.DENIED,
                    ToolErrorType.PERMISSION_DENIED, result.reason(), startedAtMs);
            return "Error: Permission denied for tool '" + toolName + "': " + result.reason()
                    + " [errorType=PERMISSION_DENIED, retryable=false]";
        }
        if (result != null && result.needsApproval()) {
            ApprovalResult approval = requestApproval(toolName, arguments);
            if (!approval.approved()) {
                log.info("[TOOL-APPROVAL] MCP tool not executed tool={} status={} reason={}",
                        toolName, approval.status(), approval.message());
                recordRejection(toolName, arguments,
                        approval.status() == ApprovalStatus.CANCELLED
                                ? ToolInvocationStatus.CANCELLED : ToolInvocationStatus.DENIED,
                        ToolErrorType.PERMISSION_DENIED, approval.message(), startedAtMs);
                return "Error: " + approval.message()
                        + " [errorType=PERMISSION_DENIED, retryable=false]";
            }
        }

        // MCP/foreign callbacks are conservatively side-effecting: claim a journal row
        // before execution so duplicate calls return the cached result / reject RUNNING.
        ToolInvocationJournalService.ClaimResult claim = null;
        if (journalService != null) {
            claim = journalService.claimSideEffect(toolName, ToolCategory.MCP, arguments, context);
            if (!claim.proceed()) {
                if (claim.cachedResult() != null) {
                    log.info("[MCP-JOURNAL] replay cached result tool={} outcome={}",
                            toolName, claim.outcome());
                    return claim.cachedResult().output() == null
                            ? "" : claim.cachedResult().output();
                }
                ToolResult rejection = claim.rejectionResult();
                ToolErrorType type = rejection != null && rejection.isError()
                        ? rejection.errorType() : ToolErrorType.BUSINESS;
                log.info("[MCP-JOURNAL] invocation rejected tool={} outcome={} errorType={}",
                        toolName, claim.outcome(), type);
                return HarnessToolCallbackAdapter.formatError(type,
                        rejection == null ? "Duplicate MCP invocation rejected" : rejection.output());
            }
        }

        try {
            String output = toolContext != null
                    ? delegate.call(toolInput, toolContext) : delegate.call(toolInput);
            if (journalService != null) {
                journalService.complete(toolName, ToolCategory.MCP, arguments, context, claim,
                        true, ToolResult.success(output == null ? "" : output), 1,
                        context != null && context.isCancelled(), startedAtMs);
            }
            return output;
        } catch (Exception e) {
            ToolErrorType type = ToolErrorClassifier.classify(e);
            if (journalService != null) {
                journalService.complete(toolName, ToolCategory.MCP, arguments, context, claim,
                        true, ToolResult.error(e.getMessage(), type), 1,
                        context != null && context.isCancelled(), startedAtMs);
            }
            throw e;
        }
    }

    private ApprovalResult requestApproval(String toolName, Map<String, Object> arguments) {
        ToolApprovalHandler handler = context != null ? context.approvalHandler() : null;
        if (handler == null) {
            return ApprovalResult.unavailable("工具 '" + toolName
                    + "' 需要用户审批，但当前请求没有审批通道，已默认拒绝（fail-closed）");
        }
        ApprovalRequest request = new ApprovalRequest(
                context != null ? context.userId() : null,
                context != null ? context.sessionId() : null,
                context != null ? context.runId() : null,
                toolName,
                "MCP",
                ApprovalArgumentsSanitizer.sanitize(arguments),
                "MCP tool '" + toolName + "' requires approval");
        try {
            ApprovalResult result = handler.requestApproval(request);
            return result != null ? result
                    : ApprovalResult.unavailable("审批服务未返回结果，已拒绝执行工具 '" + toolName + "'");
        } catch (Exception e) {
            log.warn("[TOOL-APPROVAL] approval handler failed tool={}: {}", toolName, e.getMessage());
            return ApprovalResult.unavailable("审批流程异常，已拒绝执行工具 '" + toolName + "'");
        }
    }

    private Map<String, Object> parseArguments(String toolInput) {
        if (toolInput == null || toolInput.isBlank()) {
            return Map.of();
        }
        try {
            return MAPPER.readValue(toolInput, new TypeReference<Map<String, Object>>() { });
        } catch (Exception e) {
            return Map.of();
        }
    }

    private void recordRejection(String toolName, Map<String, Object> arguments,
                                 ToolInvocationStatus status, ToolErrorType errorType,
                                 String message, long startedAtMs) {
        if (journalService == null) {
            return;
        }
        try {
            journalService.recordRejected(toolName, ToolCategory.MCP, arguments, context,
                    status, errorType, message, startedAtMs);
        } catch (Exception e) {
            log.warn("[MCP-JOURNAL] rejection journaling failed (best-effort) tool={}: {}",
                    toolName, e.getMessage());
        }
    }
}
