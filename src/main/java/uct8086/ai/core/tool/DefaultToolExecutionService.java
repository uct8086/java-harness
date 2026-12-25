package uct8086.ai.core.tool;

import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import uct8086.ai.common.approval.ApprovalArgumentsSanitizer;
import uct8086.ai.common.approval.ApprovalRequest;
import uct8086.ai.common.approval.ApprovalResult;
import uct8086.ai.common.approval.ApprovalStatus;
import uct8086.ai.common.approval.ToolApprovalHandler;
import uct8086.ai.common.enums.ToolCategory;
import uct8086.ai.common.enums.ToolErrorType;
import uct8086.ai.common.enums.ToolInvocationStatus;
import uct8086.ai.common.exception.PermissionDeniedException;
import uct8086.ai.common.exception.ToolExecutionException;
import uct8086.ai.common.model.HookResult;
import uct8086.ai.common.model.PermissionResult;
import uct8086.ai.common.model.ToolExecutionContext;
import uct8086.ai.common.model.ToolResult;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.core.hook.HookManager;
import uct8086.ai.core.permission.PermissionChecker;
import uct8086.ai.metrics.ChatMetrics;
import uct8086.ai.metrics.HarnessObservabilityMetrics;
import uct8086.ai.observability.TraceRecorder;

/**
 * Default implementation of the tool execution service.
 *
 * <p>Pipeline:
 * <ol>
 *   <li>Tool lookup</li>
 *   <li>Input schema validation (VALIDATION error, tool not executed)</li>
 *   <li>Permission check + interactive approval (re-checked on every physical attempt)</li>
 *   <li>PreToolUse hooks</li>
 *   <li>Side-effect idempotency claim (best-effort journal)</li>
 *   <li>Execute; transient failures of read-only/non-approval tools may be retried with
 *       bounded exponential backoff; writes/side-effecting tools never auto-retry</li>
 *   <li>PostToolUse hooks; journal completion; trace/metrics/log</li>
 * </ol>
 *
 * <p>{@code max-tool-calls} (P0-1) counts one <b>logical</b> tool callback invocation
 * (enforced in {@code TraceContextToolCallback}); internal retries are bounded by
 * {@code tool-retry-max-attempts} (clamped to 1..10) and never re-enter the counter.
 */
@Service
public class DefaultToolExecutionService implements ToolExecutionService {

    private static final Logger log = LoggerFactory.getLogger(DefaultToolExecutionService.class);

    private final ToolRegistry toolRegistry;
    private final PermissionChecker permissionChecker;
    private final HookManager hookManager;
    private final HarnessProperties properties;
    private final ToolInvocationJournalService journalService;
    private final ToolSchemaValidator schemaValidator;
    private final ToolRetryPolicy retryPolicy;

    @Autowired(required = false)
    private TraceRecorder traceRecorder;

    @Autowired(required = false)
    private ChatMetrics chatMetrics;

    @Autowired(required = false)
    private HarnessObservabilityMetrics observabilityMetrics;

    @Autowired
    public DefaultToolExecutionService(ToolRegistry toolRegistry,
                                       PermissionChecker permissionChecker,
                                       HookManager hookManager,
                                       HarnessProperties properties,
                                       ToolInvocationJournalService journalService) {
        this(toolRegistry, permissionChecker, hookManager, properties, journalService,
                new ToolSchemaValidator(), ToolRetryPolicy.from(properties));
    }

    /** Backward-compatible constructor (default properties, journal disabled). */
    public DefaultToolExecutionService(ToolRegistry toolRegistry,
                                       PermissionChecker permissionChecker,
                                       HookManager hookManager) {
        this(toolRegistry, permissionChecker, hookManager, new HarnessProperties(),
                new ToolInvocationJournalService(new HarnessProperties()),
                new ToolSchemaValidator(),
                ToolRetryPolicy.from(new HarnessProperties()));
    }

    /** Test-friendly full constructor with injectable retry policy/sleeper. */
    public DefaultToolExecutionService(ToolRegistry toolRegistry,
                                       PermissionChecker permissionChecker,
                                       HookManager hookManager,
                                       HarnessProperties properties,
                                       ToolInvocationJournalService journalService,
                                       ToolSchemaValidator schemaValidator,
                                       ToolRetryPolicy retryPolicy) {
        this.toolRegistry = toolRegistry;
        this.permissionChecker = permissionChecker;
        this.hookManager = hookManager;
        this.properties = properties != null ? properties : new HarnessProperties();
        this.journalService = journalService != null
                ? journalService : new ToolInvocationJournalService(this.properties);
        this.schemaValidator = schemaValidator != null ? schemaValidator : new ToolSchemaValidator();
        this.retryPolicy = retryPolicy != null ? retryPolicy : ToolRetryPolicy.from(this.properties);
    }

    /** Test/diagnostic hook to attach observability metrics manually. */
    public void setObservabilityMetrics(HarnessObservabilityMetrics observabilityMetrics) {
        this.observabilityMetrics = observabilityMetrics;
    }

    @Override
    public ToolResult execute(String toolName, Map<String, Object> arguments, ToolExecutionContext context) {
        Map<String, Object> safeArgs = arguments == null ? Map.of() : arguments;
        long startedAtMs = System.currentTimeMillis();
        log.debug("Executing tool: {} argKeys={}", toolName, safeArgs.keySet());

        // 1. Find the tool
        HarnessTool tool = toolRegistry.getTool(toolName)
                .orElseThrow(() -> new ToolExecutionException(toolName, "Tool not found: " + toolName));
        ToolCategory category = tool.getCategory();
        boolean readOnly = tool.isReadOnly();
        boolean requiresApproval = tool.requiresApproval();
        // Any write/unknown tool or any approval-required tool is side-effecting:
        // it gets journal idempotency and is never auto-retried.
        boolean sideEffect = !readOnly || requiresApproval;
        boolean retryEligible = readOnly && !requiresApproval;

        // 2. Schema validation (same schema used for the model-facing tool definition)
        ToolSchemaValidator.ValidationResult validation =
                schemaValidator.validate(tool.inputSchema(), safeArgs);
        if (!validation.valid()) {
            String message = "Invalid arguments for tool '" + toolName + "': " + validation.message();
            recordRejection(toolName, category, safeArgs, context, ToolInvocationStatus.REJECTED,
                    ToolErrorType.VALIDATION, message, startedAtMs);
            log.info("[TOOL-CALL] tool={} status=REJECTED errorType=VALIDATION attempts=0 durationMs={}",
                    toolName, elapsed(startedAtMs));
            recordObservability(toolName, category, "rejected", ToolErrorType.VALIDATION, 0, false,
                    startedAtMs, sideEffect);
            return ToolResult.error(message, ToolErrorType.VALIDATION);
        }

        ToolInvocationJournalService.ClaimResult claim = null;
        int attempts = 0;
        int maxAttempts = retryEligible && retryPolicy.isEnabled()
                ? retryPolicy.maxAttempts() : 1;
        ToolResult result = null;
        boolean cancelled = false;
        boolean preHookDone = false;
        boolean retried = false;

        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            // 3. Permission check (re-evaluated for every physical attempt)
            PermissionResult permResult = permissionChecker.check(
                    toolName, safeArgs, context, readOnly);
            if (permResult.isDenied()) {
                recordRejection(toolName, category, safeArgs, context,
                        ToolInvocationStatus.DENIED, ToolErrorType.PERMISSION_DENIED,
                        permResult.reason(), startedAtMs);
                log.info("[TOOL-CALL] tool={} status=DENIED errorType=PERMISSION_DENIED attempts={}",
                        toolName, attempts);
                if (retried) {
                    recordRetryOutcome(toolName, true, false);
                }
                recordObservability(toolName, category, "denied", ToolErrorType.PERMISSION_DENIED, attempts,
                        false, startedAtMs, sideEffect);
                throw new PermissionDeniedException(toolName, permResult.reason());
            }
            if (permResult.needsApproval() && requiresApproval) {
                // Approval is part of every attempt: retries can never bypass it.
                ApprovalResult approval = requestApproval(tool, safeArgs, context);
                if (!approval.approved()) {
                    log.info("[TOOL-APPROVAL] tool not executed tool={} status={} approvalId={} reason={}",
                            toolName, approval.status(),
                            approval.approvalId() == null ? "-" : approval.approvalId(),
                            approval.message());
                    Map<String, Object> metadata = new LinkedHashMap<>();
                    metadata.put("approvalStatus", approval.status().name());
                    if (approval.approvalId() != null) {
                        metadata.put("approvalId", approval.approvalId());
                    }
                    ToolResult rejection = ToolResult.error(approval.message(),
                            ToolErrorType.PERMISSION_DENIED, metadata);
                    ToolInvocationStatus journalStatus =
                            approval.status() == ApprovalStatus.CANCELLED
                                    ? ToolInvocationStatus.CANCELLED
                                    : ToolInvocationStatus.DENIED;
                    recordRejection(toolName, category, safeArgs, context, journalStatus,
                            ToolErrorType.PERMISSION_DENIED, approval.message(), startedAtMs);
                    log.info("[TOOL-CALL] tool={} status={} errorType=PERMISSION_DENIED attempts={}",
                            toolName, journalStatus, attempts);
                    if (retried) {
                        recordRetryOutcome(toolName, true,
                                journalStatus == ToolInvocationStatus.CANCELLED);
                    }
                    recordObservability(toolName, category,
                            journalStatus.name().toLowerCase(java.util.Locale.ROOT),
                            ToolErrorType.PERMISSION_DENIED, attempts, false, startedAtMs, sideEffect);
                    return rejection;
                }
            }

            // 4. PreToolUse hooks (once per logical call)
            if (!preHookDone) {
                preHookDone = true;
                HookResult preHookResult = hookManager.firePreToolUse(toolName, safeArgs,
                        context != null ? context.sessionId() : null);
                if (preHookResult.shouldBlock()) {
                    String message = "Blocked by hook: " + preHookResult.blockReason();
                    recordRejection(toolName, category, safeArgs, context,
                            ToolInvocationStatus.DENIED, ToolErrorType.PERMISSION_DENIED,
                            message, startedAtMs);
                    recordObservability(toolName, category, "denied", ToolErrorType.PERMISSION_DENIED,
                            attempts, false, startedAtMs, sideEffect);
                    return ToolResult.error(message, ToolErrorType.PERMISSION_DENIED);
                }
            }

            // 5. Side-effect idempotency claim (before execution; one logical call)
            if (attempt == 1 && sideEffect) {
                claim = journalService.claimSideEffect(toolName, category, safeArgs, context);
                if (!claim.proceed()) {
                    ToolResult rejection = claim.cachedResult() != null
                            ? claim.cachedResult() : claim.rejectionResult();
                    boolean replay = claim.outcome()
                            == ToolInvocationJournalService.ClaimOutcome.REPLAY_SUCCEEDED;
                    ToolErrorType type = rejection != null && rejection.isError()
                            ? rejection.errorType() : null;
                    log.info("[TOOL-JOURNAL] tool={} status={} errorType={} idempotencyKey={}",
                            toolName, replay ? "REPLAYED" : claim.outcome(),
                            type == null ? "-" : type, claim.idempotencyKey());
                    recordObservability(toolName, category, replay ? "replayed" : "rejected",
                            type == null ? ToolErrorType.BUSINESS : type, 0, false,
                            startedAtMs, true);
                    return rejection == null
                            ? ToolResult.error("Duplicate tool invocation rejected",
                                    ToolErrorType.BUSINESS)
                            : rejection;
                }
            }

            // 6. Execute the tool
            attempts = attempt;
            result = invokeTool(tool, safeArgs, context);

            cancelled = context != null && context.isCancelled();
            if (retryPolicy.canRetry(retryEligible, result, attempt, cancelled)) {
                retried = true;
                long delay = retryPolicy.backoffMillis(attempt - 1);
                log.warn("[TOOL-RETRY] tool={} attempt={}/{} errorType={} delayMs={}",
                        toolName, attempt, retryPolicy.maxAttempts(),
                        result.errorType(), delay);
                try {
                    retryPolicy.sleep(delay);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    cancelled = true;
                    result = withRetryAborted(result, "interrupted");
                    break;
                }
                if (context != null && context.isCancelled()
                        || Thread.currentThread().isInterrupted()) {
                    cancelled = true;
                    result = withRetryAborted(result, "cancelled");
                    break;
                }
                continue;
            }
            break;
        }

        if (result == null) {
            result = ToolResult.error("Unexpected error: tool execution produced no result",
                    ToolErrorType.INTERNAL);
        }
        cancelled = cancelled || (context != null && context.isCancelled() && result.isError());

        // 7. PostToolUse hooks (final result of the logical call)
        result = hookManager.firePostToolUse(toolName, safeArgs, result,
                context != null ? context.sessionId() : null);

        // 8. Journal completion (best-effort)
        if (sideEffect) {
            journalService.complete(toolName, category, safeArgs, context, claim, true,
                    result, attempts, cancelled, startedAtMs);
        } else {
            journalService.complete(toolName, category, safeArgs, context, null, false,
                    result, attempts, cancelled, startedAtMs);
        }

        ToolErrorType finalType = result.isError()
                ? ToolErrorClassifier.effectiveType(result.errorType(), result.output()) : null;
        long durationMs = elapsed(startedAtMs);
        String status = cancelled ? "cancelled" : (result.isError() ? "failed" : "ok");
        log.info("[TOOL-CALL] tool={} status={} errorType={} attempts={} retryable={} durationMs={}",
                toolName, status, finalType == null ? "-" : finalType,
                attempts, finalType != null && finalType.isRetryable(), durationMs);
        if (retried) {
            recordRetryOutcome(toolName, cancelled, result != null && !result.isError());
        }
        recordObservability(toolName, category, status, finalType, attempts,
                retryEligible && retryPolicy.isEnabled(), startedAtMs, sideEffect);
        return result;
    }

    /** Record the final outcome of a logical tool call that performed at least one retry. */
    private void recordRetryOutcome(String toolName, boolean cancelled, boolean success) {
        try {
            if (observabilityMetrics == null) {
                return;
            }
            String result = cancelled ? "cancelled" : (success ? "success" : "exhausted");
            observabilityMetrics.recordToolRetry(toolName, result);
        } catch (Exception e) {
            log.debug("[TOOL-METRICS] retry metric failed tool={}: {}", toolName, e.getMessage());
        }
    }

    private ToolResult invokeTool(HarnessTool tool, Map<String, Object> arguments,
                                  ToolExecutionContext context) {
        try {
            ToolResult result = tool.execute(arguments, context);
            if (result == null) {
                return ToolResult.error("Unexpected error: tool returned null result",
                        ToolErrorType.INTERNAL);
            }
            if (result.isError()) {
                ToolErrorType effective = ToolErrorClassifier.effectiveType(
                        result.errorType(), result.output());
                if (result.errorType() != effective) {
                    return ToolResult.error(result.output(), effective, result.metadata());
                }
            }
            return result;
        } catch (PermissionDeniedException e) {
            return ToolResult.error(e.getMessage(), ToolErrorType.PERMISSION_DENIED);
        } catch (ToolExecutionException e) {
            ToolErrorType type = ToolErrorClassifier.classify(e);
            return ToolResult.error(e.getMessage(), type);
        } catch (Exception e) {
            ToolErrorType type = ToolErrorClassifier.classify(e);
            String message = e.getMessage() != null && !e.getMessage().isBlank()
                    ? "Unexpected error: " + e.getMessage()
                    : "Unexpected error: " + e.getClass().getSimpleName();
            return ToolResult.error(message, type);
        }
    }

    private static ToolResult withRetryAborted(ToolResult result, String reason) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        if (result != null && result.metadata() != null) {
            metadata.putAll(result.metadata());
        }
        metadata.put("retryAborted", reason);
        metadata.put("cancelled", true);
        return ToolResult.error(
                result == null ? "Tool execution cancelled" : result.output(),
                result == null || result.errorType() == null
                        ? ToolErrorType.UNKNOWN : result.errorType(),
                metadata);
    }

    private void recordRejection(String toolName, ToolCategory category,
                                 Map<String, Object> arguments, ToolExecutionContext context,
                                 ToolInvocationStatus status, ToolErrorType errorType,
                                 String message, long startedAtMs) {
        try {
            journalService.recordRejected(toolName, category, arguments, context,
                    status, errorType, message, startedAtMs);
        } catch (Exception e) {
            log.warn("[TOOL-JOURNAL] rejection journaling failed (best-effort) tool={}: {}",
                    toolName, e.getMessage());
        }
    }

    private void recordObservability(String toolName, ToolCategory category, String status,
                                     ToolErrorType errorType, int attempts, boolean retryable,
                                     long startedAtMs, boolean sideEffect) {
        long durationMs = elapsed(startedAtMs);
        try {
            if (chatMetrics != null) {
                chatMetrics.recordToolInvocation(toolName, status,
                        errorType == null ? null : errorType.name(), attempts, retryable, durationMs);
            }
        } catch (Exception e) {
            log.debug("[TOOL-METRICS] record failed tool={}: {}", toolName, e.getMessage());
        }
        try {
            if (observabilityMetrics != null) {
                observabilityMetrics.recordToolInvocation(toolName,
                        category == null ? null : category.name(),
                        mapOutcome(status),
                        errorType == null ? null : errorType.name(),
                        durationMs);
            }
        } catch (Exception e) {
            log.debug("[TOOL-METRICS] observability record failed tool={}: {}", toolName, e.getMessage());
        }
        try {
            if (traceRecorder != null) {
                Map<String, Object> attrs = new LinkedHashMap<>();
                attrs.put("toolName", toolName);
                attrs.put("status", status);
                attrs.put("errorType", errorType == null ? "NONE" : errorType.name());
                attrs.put("attempts", attempts);
                attrs.put("retryable", retryable);
                attrs.put("sideEffect", sideEffect);
                attrs.put("durationMs", durationMs);
                traceRecorder.record("tool_call", toolName, status, durationMs, attrs);
            }
        } catch (Exception e) {
            log.debug("[TOOL-TRACE] record failed tool={}: {}", toolName, e.getMessage());
        }
    }

    /** Map internal tool status strings to the controlled metric outcome values. */
    static String mapOutcome(String status) {
        if (status == null) {
            return "error";
        }
        return switch (status.toLowerCase(java.util.Locale.ROOT)) {
            case "ok", "success", "replayed" -> "success";
            case "cancelled" -> "cancelled";
            case "denied" -> "denied";
            case "rejected" -> "rejected";
            default -> "error";
        };
    }

    private static long elapsed(long startedAtMs) {
        return Math.max(0L, System.currentTimeMillis() - startedAtMs);
    }

    private ApprovalResult requestApproval(HarnessTool tool, Map<String, Object> arguments,
                                           ToolExecutionContext context) {
        if (tool == null) {
            return ApprovalResult.unavailable("审批请求无效，未执行工具");
        }
        String toolName = tool.getName();
        recordApproval(toolName, "requested");
        ToolApprovalHandler handler = context != null ? context.approvalHandler() : null;
        if (handler == null) {
            recordApproval(toolName, "denied");
            return ApprovalResult.unavailable("工具 '" + tool.getName()
                    + "' 需要用户审批，但当前请求没有审批通道，已默认拒绝（fail-closed）");
        }
        ApprovalRequest request = new ApprovalRequest(
                context != null ? context.userId() : null,
                context != null ? context.sessionId() : null,
                context != null ? context.runId() : null,
                tool.getName(),
                tool.getCategory() != null ? tool.getCategory().name() : "UNKNOWN",
                ApprovalArgumentsSanitizer.sanitize(arguments),
                "Tool '" + tool.getName() + "' requires approval");
        try {
            ApprovalResult result = handler.requestApproval(request);
            if (result == null) {
                recordApproval(toolName, "denied");
                return ApprovalResult.unavailable("审批服务未返回结果，已拒绝执行工具 '" + tool.getName() + "'");
            }
            recordApproval(toolName, mapApprovalDecision(result.status()));
            return result;
        } catch (Exception e) {
            log.warn("[TOOL-APPROVAL] approval handler failed tool={}: {}", tool.getName(), e.getMessage());
            recordApproval(toolName, "denied");
            return ApprovalResult.unavailable("审批流程异常，已拒绝执行工具 '" + tool.getName() + "'");
        }
    }

    private void recordApproval(String toolName, String decision) {
        try {
            if (observabilityMetrics != null) {
                observabilityMetrics.recordToolApproval(toolName, decision);
            }
        } catch (Exception e) {
            log.debug("[TOOL-METRICS] approval metric failed tool={}: {}", toolName, e.getMessage());
        }
    }

    static String mapApprovalDecision(ApprovalStatus status) {
        if (status == null) {
            return "denied";
        }
        return switch (status) {
            case APPROVED -> "approved";
            case DENIED -> "denied";
            case TIMEOUT -> "timeout";
            case CANCELLED -> "cancelled";
            default -> "denied";
        };
    }
}
