package uct8086.ai.core.tool;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import uct8086.ai.common.approval.ApprovalArgumentsSanitizer;
import uct8086.ai.common.enums.ToolCategory;
import uct8086.ai.common.enums.ToolErrorType;
import uct8086.ai.common.enums.ToolInvocationStatus;
import uct8086.ai.common.model.ToolExecutionContext;
import uct8086.ai.common.model.ToolResult;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.eval.service.EvalRedactor;
import uct8086.ai.metrics.HarnessObservabilityMetrics;
import uct8086.ai.observability.TraceContextHolder;

/**
 * Best-effort persistence + side-effect idempotency journal for tool invocations.
 *
 * <p>Guarantees:
 * <ul>
 *   <li>Any DB/serialization failure is logged as a warning and swallowed; business
 *       tool execution is never blocked by a missing table or DB outage.</li>
 *   <li>Side-effecting tools claim a unique {@code (user_id, idempotency_key)} row in
 *       status {@code RUNNING} before execution. A duplicate claim returns the cached
 *       SUCCEEDED result, rejects concurrent RUNNING calls, or rejects previously
 *       FAILED/CANCELLED calls (write tools are never auto-retried).</li>
 *   <li>Every invocation (read-only audit included) records tool name/category/status/
 *       error type/attempts/timing; arguments are sanitized (sensitive keys masked,
 *       embedded tokens redacted, values truncated) and results are redacted/truncated.</li>
 * </ul>
 */
@Service
public class ToolInvocationJournalService {

    private static final Logger log = LoggerFactory.getLogger(ToolInvocationJournalService.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    /** Result marker stored on stale RUNNING rows recovered by cleanup. */
    public static final String STALE_RESULT_TEXT =
            "stale RUNNING invocation recovered as FAILED by cleanup (process crash or interruption)";
    /**
     * Extra env/secret-assignment redaction on top of {@link EvalRedactor}: masks values
     * of env-style names such as {@code DB_PASSWORD=...}, {@code API_TOKEN: ...},
     * {@code FOO_SECRET=...} (where a word-boundary-only label regex would miss prefixes).
     */
    private static final Pattern ENV_SECRET_PATTERN = Pattern.compile(
            "(?i)\\b([A-Z0-9_]*(?:TOKEN|SECRET|PASSWORD|PASSWD|API[_-]?KEY|ACCESS[_-]?KEY"
                    + "|PRIVATE[_-]?KEY|CREDENTIAL)[A-Z0-9_]*)(\\s*[:=]\\s*)[^\\s,;\"'&]+");

    /** Result of trying to claim a side-effecting invocation for execution. */
    public enum ClaimOutcome {
        /** Claimed / no journal configured: caller may execute the tool. */
        PROCEED,
        /** A previous SUCCEEDED invocation exists; return {@code cachedResult}. */
        REPLAY_SUCCEEDED,
        /** Another execution with the same key is RUNNING; reject to avoid duplicate effects. */
        IN_PROGRESS,
        /** A previous execution did not succeed (FAILED/CANCELLED/etc.); reject. */
        PREVIOUS_FAILED,
        /** Idempotency state could not be verified; reject safely. */
        BLOCKED
    }

    /** Claim result returned to the execution pipeline. */
    public record ClaimResult(
            ClaimOutcome outcome,
            boolean journaled,
            Long recordId,
            String idempotencyKey,
            String argumentsHash,
            long startedAtMs,
            ToolResult cachedResult,
            ToolResult rejectionResult
    ) {
        public boolean proceed() {
            return outcome == ClaimOutcome.PROCEED;
        }
    }

    private final ToolInvocationMapper mapper;
    private final HarnessProperties properties;
    private final EvalRedactor redactor = new EvalRedactor();

    @Autowired(required = false)
    private HarnessObservabilityMetrics observabilityMetrics;

    @Autowired
    public ToolInvocationJournalService(ToolInvocationMapper mapper, HarnessProperties properties) {
        this.mapper = mapper;
        this.properties = properties != null ? properties : new HarnessProperties();
    }

    /** No-mapper (audit-disabled) constructor for tests / legacy callers. */
    public ToolInvocationJournalService(HarnessProperties properties) {
        this(null, properties);
    }

    public boolean isEnabled() {
        return mapper != null && properties.isToolInvocationJournalEnabled();
    }

    public HarnessProperties properties() {
        return properties;
    }

    /** Test/diagnostic hook to attach observability metrics manually. */
    public void setObservabilityMetrics(HarnessObservabilityMetrics observabilityMetrics) {
        this.observabilityMetrics = observabilityMetrics;
    }

    // ========== Stale RUNNING recovery (P1 phase A) ==========

    /** Periodic stale-journal cleanup; cron configurable via tool-invocation.cleanup-cron. */
    @Scheduled(cron = "${uct8086.ai.tool-invocation.cleanup-cron:0 */10 * * * *}")
    public void scheduledCleanupStale() {
        cleanupStaleInvocations();
    }

    /** Best-effort startup cleanup pass (non-blocking: failures only log a warning). */
    @EventListener(ApplicationReadyEvent.class)
    public void cleanupStaleOnStartup() {
        if (!properties.getToolInvocation().isCleanupOnStartup()) {
            return;
        }
        try {
            cleanupStaleInvocations();
        } catch (Exception e) {
            log.warn("[TOOL-JOURNAL] startup stale cleanup failed (non-blocking): {}",
                    safeLog(e.getMessage()));
        }
    }

    /**
     * Recover stale {@code RUNNING} rows: rows whose {@code started_at} is older than
     * {@code uct8086.ai.tool-invocation.stale-seconds} are marked {@code FAILED} with
     * {@code error_type=INTERNAL}, filling {@code finished_at}/{@code duration_ms} while
     * keeping the audit row (never deleted). Each update is conditional on the row still
     * being RUNNING so a concurrent completion is never clobbered.
     *
     * <p>Idempotency semantics: the recovered row is FAILED, so a retry with the same
     * idempotency key is rejected as PREVIOUS_FAILED (write tools are not auto-retried);
     * a new request has a different runId/key and is unaffected. Missing table / DB
     * errors only log a warning and return 0.
     *
     * @return number of rows recovered in this call
     */
    public int cleanupStaleInvocations() {
        if (!isEnabled()) {
            return 0;
        }
        try {
            HarnessProperties.ToolInvocation config = properties.getToolInvocation();
            long staleSeconds = config != null && config.getStaleSeconds() > 0
                    ? config.getStaleSeconds() : 1800L;
            int batchSize = config != null ? Math.max(1, config.getCleanupBatchSize()) : 500;
            int maxRounds = 10;
            LocalDateTime cutoff = LocalDateTime.now().minusSeconds(staleSeconds);
            int total = 0;
            List<Long> recoveredIds = new ArrayList<>();
            for (int round = 0; round < maxRounds; round++) {
                List<ToolInvocationEntity> stale = mapper.findStaleRunning(cutoff, batchSize);
                if (stale == null || stale.isEmpty()) {
                    break;
                }
                long nowMs = System.currentTimeMillis();
                LocalDateTime now = toLocalDateTime(nowMs);
                for (ToolInvocationEntity row : stale) {
                    if (row == null || row.getId() == null) {
                        continue;
                    }
                    if (row.getStatus() != null
                            && !ToolInvocationStatus.RUNNING.name().equalsIgnoreCase(row.getStatus())) {
                        continue;
                    }
                    LocalDateTime started = row.getStartedAt() != null ? row.getStartedAt() : now;
                    long durationMs = Math.max(0L, Duration.between(started, now).toMillis());
                    int updated = mapper.markStaleRunningFailed(row.getId(),
                            ToolInvocationStatus.FAILED.name(), ToolErrorType.INTERNAL.name(),
                            STALE_RESULT_TEXT, now, durationMs);
                    if (updated > 0) {
                        total++;
                        recoveredIds.add(row.getId());
                    }
                }
                if (stale.size() < batchSize) {
                    break;
                }
            }
            if (total > 0) {
                log.info("[TOOL-JOURNAL] stale RUNNING cleanup recovered count={} ids={}",
                        total, recoveredIds);
            }
            recordStaleCleanup(total, false);
            return total;
        } catch (Exception e) {
            log.warn("[TOOL-JOURNAL] stale RUNNING cleanup failed (non-blocking): {}",
                    safeLog(e.getMessage()));
            recordStaleCleanup(0, true);
            return 0;
        }
    }

    private void recordStaleCleanup(int recoveredRows, boolean failed) {
        try {
            if (observabilityMetrics != null) {
                observabilityMetrics.recordStaleCleanup(recoveredRows, failed);
            }
        } catch (Exception e) {
            log.debug("[TOOL-JOURNAL] stale cleanup metric failed: {}", e.getMessage());
        }
    }

    /**
     * Claim a side-effecting invocation. Must be called after permission/approval checks
     * and immediately before tool execution.
     */
    public ClaimResult claimSideEffect(String toolName, ToolCategory category,
                                       Map<String, Object> arguments,
                                       ToolExecutionContext context) {
        long now = System.currentTimeMillis();
        Map<String, Object> args = arguments == null ? Map.of() : arguments;
        String argsHash = ToolIdempotencyKeyGenerator.argumentsHash(args);
        String key = ToolIdempotencyKeyGenerator.idempotencyKey(
                userId(context), context != null ? context.runId() : null,
                context != null ? context.sessionId() : null,
                context != null ? context.toolCallId() : null,
                toolName, argsHash, true);
        if (!isEnabled()) {
            return new ClaimResult(ClaimOutcome.PROCEED, false, null, key, argsHash, now, null, null);
        }
        ToolInvocationEntity entity = baseEntity(toolName, category, args, argsHash, context, now);
        entity.setIdempotencyKey(key);
        entity.setStatus(ToolInvocationStatus.RUNNING.name());
        entity.setAttempts(0);
        try {
            mapper.insert(entity);
            Long id = entity.getId();
            log.debug("[TOOL-JOURNAL] claimed tool={} key={} status=RUNNING", toolName, key);
            return new ClaimResult(ClaimOutcome.PROCEED, true, id, key, argsHash, now, null, null);
        } catch (Exception e) {
            if (isDuplicateKey(e)) {
                return handleDuplicateClaim(toolName, category, key, argsHash, context, now);
            }
            log.warn("[TOOL-JOURNAL] claim failed (best-effort, execution continues) tool={} error={}",
                    toolName, safeLog(e.getMessage()));
            return new ClaimResult(ClaimOutcome.PROCEED, false, null, key, argsHash, now, null, null);
        }
    }

    private ClaimResult handleDuplicateClaim(String toolName, ToolCategory category, String key,
                                             String argsHash, ToolExecutionContext context, long now) {
        ToolInvocationEntity existing;
        try {
            existing = mapper.findByUserIdAndIdempotencyKey(userId(context), key);
        } catch (Exception e) {
            log.warn("[TOOL-JOURNAL] duplicate claim but lookup failed; rejecting tool={} error={}",
                    toolName, safeLog(e.getMessage()));
            ToolResult rejection = ToolResult.error(
                    "工具调用幂等状态查询失败，已拒绝重复执行工具 '" + toolName + "'",
                    ToolErrorType.BUSINESS,
                    Map.of("idempotencyKey", key, "idempotencyStatus", "UNKNOWN"));
            return new ClaimResult(ClaimOutcome.BLOCKED, false, null, key, argsHash, now, null, rejection);
        }
        if (existing == null) {
            ToolResult rejection = ToolResult.error(
                    "工具调用幂等键冲突但无法确认先前状态，已拒绝重复执行工具 '" + toolName + "'",
                    ToolErrorType.BUSINESS,
                    Map.of("idempotencyKey", key, "idempotencyStatus", "UNKNOWN"));
            return new ClaimResult(ClaimOutcome.BLOCKED, false, null, key, argsHash, now, null, rejection);
        }
        String status = existing.getStatus() == null ? "" : existing.getStatus().toUpperCase(Locale.ROOT);
        if (ToolInvocationStatus.SUCCEEDED.name().equals(status)) {
            String cached = existing.getResultText() == null ? "" : existing.getResultText();
            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put("idempotencyReplay", true);
            metadata.put("idempotencyKey", key);
            metadata.put("originalStatus", status);
            if (existing.getErrorType() != null) {
                metadata.put("errorType", existing.getErrorType());
            }
            ToolResult cachedResult = ToolResult.success(cached, metadata);
            log.info("[TOOL-JOURNAL] replay cached result tool={} key={}", toolName, key);
            return new ClaimResult(ClaimOutcome.REPLAY_SUCCEEDED, false, existing.getId(), key,
                    argsHash, now, cachedResult, null);
        }
        if (ToolInvocationStatus.RUNNING.name().equals(status)) {
            ToolResult rejection = ToolResult.error(
                    "工具 '" + toolName + "' 的相同调用正在执行中（幂等键重复），已拒绝并发重复执行",
                    ToolErrorType.BUSINESS,
                    Map.of("idempotencyKey", key, "idempotencyStatus", status));
            return new ClaimResult(ClaimOutcome.IN_PROGRESS, false, existing.getId(), key, argsHash,
                    now, null, rejection);
        }
        String errorType = existing.getErrorType() == null ? ToolErrorType.BUSINESS.name() : existing.getErrorType();
        ToolResult rejection = ToolResult.error(
                "工具 '" + toolName + "' 的相同调用此前未成功（status=" + status
                        + "），写操作不会自动重试；请发起新的工具调用",
                ToolErrorType.BUSINESS,
                Map.of("idempotencyKey", key, "idempotencyStatus", status,
                        "previousErrorType", errorType));
        return new ClaimResult(ClaimOutcome.PREVIOUS_FAILED, false, existing.getId(), key, argsHash,
                now, null, rejection);
    }

    /**
     * Complete (update claimed side-effect row or insert read-only audit row).
     *
     * @param claim     claim from {@link #claimSideEffect}, or {@code null} for read-only audit
     * @param sideEffect whether the tool is side-effecting
     */
    public void complete(String toolName, ToolCategory category, Map<String, Object> arguments,
                         ToolExecutionContext context, ClaimResult claim, boolean sideEffect,
                         ToolResult result, int attempts, boolean cancelled, long startedAtMs) {
        if (!isEnabled()) {
            return;
        }
        long now = System.currentTimeMillis();
        Map<String, Object> args = arguments == null ? Map.of() : arguments;
        String argsHash = ToolIdempotencyKeyGenerator.argumentsHash(args);
        ToolInvocationStatus status;
        if (cancelled) {
            status = ToolInvocationStatus.CANCELLED;
        } else if (result != null && result.isError()) {
            status = ToolInvocationStatus.FAILED;
        } else {
            status = ToolInvocationStatus.SUCCEEDED;
        }
        ToolErrorType errorType = result != null && result.isError()
                ? ToolErrorClassifier.effectiveType(result.errorType(), result.output())
                : null;
        String key = claim != null && claim.idempotencyKey() != null
                ? claim.idempotencyKey()
                : ToolIdempotencyKeyGenerator.idempotencyKey(
                        userId(context), context != null ? context.runId() : null,
                        context != null ? context.sessionId() : null,
                        context != null ? context.toolCallId() : null,
                        toolName, argsHash, sideEffect);
        ToolInvocationEntity update = new ToolInvocationEntity();
        update.setIdempotencyKey(key);
        update.setArgumentsHash(argsHash);
        update.setArgumentsJson(sanitizeArguments(args));
        update.setStatus(status.name());
        update.setErrorType(errorType == null ? null : errorType.name());
        update.setResultText(sanitizeText(result == null ? null : result.output()));
        update.setAttempts(Math.max(0, attempts));
        update.setStartedAt(toLocalDateTime(startedAtMs));
        update.setFinishedAt(toLocalDateTime(now));
        update.setDurationMs(Math.max(0L, now - startedAtMs));

        if (claim != null) {
            if (!claim.journaled()) {
                return;
            }
            Long id = claim.recordId();
            if (id == null) {
                ToolInvocationEntity existing = findSafely(toolName, userId(context), key);
                id = existing != null ? existing.getId() : null;
            }
            if (id == null) {
                log.warn("[TOOL-JOURNAL] cannot update journal row without id tool={} key={}",
                        toolName, key);
                return;
            }
            update.setId(id);
            update.setUserId(userId(context));
            update.setToolName(toolName);
            try {
                mapper.updateById(update);
                log.debug("[TOOL-JOURNAL] completed tool={} status={} errorType={} attempts={}",
                        toolName, status, errorType, attempts);
            } catch (Exception e) {
                log.warn("[TOOL-JOURNAL] complete update failed (best-effort) tool={} error={}",
                        toolName, safeLog(e.getMessage()));
            }
            return;
        }

        // Read-only audit row.
        ToolInvocationEntity insert = baseEntity(toolName, category, args, argsHash, context, startedAtMs);
        insert.setIdempotencyKey(key);
        insert.setStatus(status.name());
        insert.setErrorType(errorType == null ? null : errorType.name());
        insert.setResultText(sanitizeText(result == null ? null : result.output()));
        insert.setAttempts(Math.max(0, attempts));
        insert.setFinishedAt(toLocalDateTime(now));
        insert.setDurationMs(Math.max(0L, now - startedAtMs));
        try {
            mapper.insert(insert);
            log.debug("[TOOL-JOURNAL] recorded read-only tool={} status={} attempts={}",
                    toolName, status, attempts);
        } catch (Exception e) {
            if (!isDuplicateKey(e)) {
                log.warn("[TOOL-JOURNAL] audit insert failed (best-effort) tool={} error={}",
                        toolName, safeLog(e.getMessage()));
            }
        }
    }

    /**
     * Record a pre-execution rejection/denial (validation, permission, approval) in the
     * journal. Uses a non-blocking rejection key so it never occupies a side-effect
     * idempotency slot, while still providing a full audit trail.
     */
    public void recordRejected(String toolName, ToolCategory category,
                               Map<String, Object> arguments, ToolExecutionContext context,
                               ToolInvocationStatus status, ToolErrorType errorType,
                               String message, long startedAtMs) {
        if (!isEnabled()) {
            return;
        }
        long now = System.currentTimeMillis();
        Map<String, Object> args = arguments == null ? Map.of() : arguments;
        String argsHash = ToolIdempotencyKeyGenerator.argumentsHash(args);
        // Non-blocking key: read-only/audit style includes a random nonce when no toolCallId.
        String key = ToolIdempotencyKeyGenerator.idempotencyKey(
                userId(context), context != null ? context.runId() : null,
                context != null ? context.sessionId() : null,
                null, toolName, argsHash, false);
        ToolInvocationEntity entity = baseEntity(toolName, category, args, argsHash, context, startedAtMs);
        entity.setIdempotencyKey(key);
        entity.setStatus((status == null ? ToolInvocationStatus.REJECTED : status).name());
        entity.setErrorType(errorType == null ? null : errorType.name());
        entity.setResultText(sanitizeText(message));
        entity.setAttempts(0);
        entity.setFinishedAt(toLocalDateTime(now));
        entity.setDurationMs(Math.max(0L, now - startedAtMs));
        try {
            mapper.insert(entity);
            log.debug("[TOOL-JOURNAL] recorded rejection tool={} status={} errorType={}",
                    toolName, entity.getStatus(), errorType);
        } catch (Exception e) {
            if (!isDuplicateKey(e)) {
                log.warn("[TOOL-JOURNAL] rejection insert failed (best-effort) tool={} error={}",
                        toolName, safeLog(e.getMessage()));
            }
        }
    }

    /** Query helper for tests/operational use; best-effort, returns null on failure. */
    public ToolInvocationEntity findByIdempotencyKey(Long userId, String idempotencyKey) {
        if (mapper == null || idempotencyKey == null) {
            return null;
        }
        return findSafely("find", userId == null ? 0L : userId, idempotencyKey);
    }

    private ToolInvocationEntity findSafely(String toolName, Long userId, String key) {
        if (mapper == null) {
            return null;
        }
        try {
            return mapper.findByUserIdAndIdempotencyKey(userId, key);
        } catch (Exception e) {
            log.warn("[TOOL-JOURNAL] lookup failed tool={} error={}", toolName, safeLog(e.getMessage()));
            return null;
        }
    }

    private ToolInvocationEntity baseEntity(String toolName, ToolCategory category,
                                            Map<String, Object> args, String argsHash,
                                            ToolExecutionContext context, long startedAtMs) {
        ToolInvocationEntity entity = new ToolInvocationEntity();
        entity.setRequestId(TraceContextHolder.current().map(c -> c.traceId()).orElse(
                context != null ? context.runId() : null));
        entity.setRunId(context != null ? context.runId() : null);
        entity.setSessionId(context != null ? context.sessionId() : null);
        entity.setUserId(userId(context));
        entity.setToolCallId(context != null ? context.toolCallId() : null);
        entity.setToolName(truncate(toolName, 128));
        entity.setCategory(category == null ? null : truncate(category.name(), 32));
        entity.setArgumentsHash(argsHash);
        entity.setArgumentsJson(sanitizeArguments(args));
        entity.setStartedAt(toLocalDateTime(startedAtMs));
        return entity;
    }

    private String sanitizeArguments(Map<String, Object> args) {
        try {
            Map<String, Object> safe = ApprovalArgumentsSanitizer.sanitize(args);
            String json = MAPPER.writeValueAsString(safe);
            return sanitizeText(json);
        } catch (Exception e) {
            return "[unserializable arguments]";
        }
    }

    String sanitizeText(String text) {
        if (text == null) {
            return null;
        }
        String redacted;
        try {
            redacted = redactor.redact(text).redactedText();
            if (redacted != null) {
                redacted = ENV_SECRET_PATTERN.matcher(redacted).replaceAll("$1$2[SECRET]");
            }
        } catch (Exception e) {
            redacted = "[redacted]";
        }
        if (redacted == null) {
            redacted = "";
        }
        int max = maxJournalChars();
        if (redacted.length() > max) {
            redacted = redacted.substring(0, Math.max(0, max - 1)) + "…";
        }
        return redacted;
    }

    private int maxJournalChars() {
        int configured = properties.getToolJournalMaxChars();
        return configured > 0 ? configured : 2000;
    }

    private static Long userId(ToolExecutionContext context) {
        return context != null && context.userId() != null ? context.userId() : 0L;
    }

    private static LocalDateTime toLocalDateTime(long epochMillis) {
        return LocalDateTime.ofInstant(Instant.ofEpochMilli(epochMillis), ZoneId.systemDefault());
    }

    private static boolean isDuplicateKey(Throwable throwable) {
        Throwable current = throwable;
        int depth = 0;
        while (current != null && depth++ < 10) {
            if (current instanceof DataIntegrityViolationException
                    || current instanceof org.springframework.dao.DuplicateKeyException) {
                return true;
            }
            String msg = current.getMessage();
            if (msg != null && msg.toLowerCase(Locale.ROOT).contains("duplicate")) {
                return true;
            }
            if (current.getCause() == current) {
                break;
            }
            current = current.getCause();
        }
        return false;
    }

    private String safeLog(String message) {
        if (message == null) {
            return "";
        }
        try {
            String redacted = redactor.redact(message).redactedText();
            if (redacted == null) {
                return "";
            }
            return redacted.length() <= 300 ? redacted : redacted.substring(0, 300) + "…";
        } catch (Exception e) {
            return "[redacted]";
        }
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max);
    }
}
