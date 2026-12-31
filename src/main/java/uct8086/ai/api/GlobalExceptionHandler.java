package uct8086.ai.api;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import uct8086.ai.common.exception.CostLimitExceededException;
import uct8086.ai.common.exception.ContextCompressionException;
import uct8086.ai.common.exception.SessionNotFoundException;
import uct8086.ai.common.exception.Uct8086Exception;
import uct8086.ai.eval.model.EvalError;
import uct8086.ai.memory.model.MemoryValidationException;
import uct8086.ai.rag.model.KnowledgeNotFoundException;
import uct8086.ai.rag.model.KnowledgeValidationException;
import uct8086.ai.skills.model.SkillNotFoundException;

import java.util.Map;

/**
 * Global exception handler that maps domain exceptions to clear HTTP responses.
 *
 * <p>Without this, an exception thrown in a controller (or during async dispatch)
 * falls through to Spring Security and surfaces as a generic 403 "Access Denied",
 * hiding the real cause from the frontend.
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    /**
     * Cost quota exceeded → 429 with a human-readable message so the frontend can
     * surface the circuit-breaker notice to the user.
     */
    @ExceptionHandler(CostLimitExceededException.class)
    public ResponseEntity<Map<String, Object>> handleCostLimitExceeded(CostLimitExceededException e) {
        log.warn("Cost limit exceeded: {}", e.getMessage());
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                .body(Map.of(
                        "error", "cost_limit_exceeded",
                        "message", e.getMessage()
                ));
    }

    /**
     * Memory writes rejected by validation (secrets/blank/ownership) → 400.
     */
    @ExceptionHandler(MemoryValidationException.class)
    public ResponseEntity<Map<String, Object>> handleMemoryValidation(MemoryValidationException e) {
        log.warn("Memory validation rejected: {}", e.getMessage());
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(Map.of(
                        "error", "memory_rejected",
                        "message", e.getMessage() != null ? e.getMessage() : "Memory rejected"
                ));
    }

    /**
     * Knowledge ingest/search validation failures → 400.
     */
    @ExceptionHandler(KnowledgeValidationException.class)
    public ResponseEntity<Map<String, Object>> handleKnowledgeValidation(KnowledgeValidationException e) {
        log.warn("Knowledge request rejected: {}", e.getMessage());
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(Map.of(
                        "error", "knowledge_rejected",
                        "message", e.getMessage() != null ? e.getMessage() : "Knowledge request rejected"
                ));
    }

    /**
     * Missing/inaccessible knowledge document or chunk → 404.
     */
    @ExceptionHandler(KnowledgeNotFoundException.class)
    public ResponseEntity<Map<String, Object>> handleKnowledgeNotFound(KnowledgeNotFoundException e) {
        log.warn("Knowledge resource not found: {}", e.getMessage());
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
                .body(Map.of(
                        "error", "not_found",
                        "message", e.getMessage() != null ? e.getMessage() : "Knowledge resource not found"
                ));
    }

    /**
     * Missing/other-user user-owned skill → 404.
     */
    @ExceptionHandler(SkillNotFoundException.class)
    public ResponseEntity<Map<String, Object>> handleSkillNotFound(SkillNotFoundException e) {
        log.warn("Skill not found: {}", e.getMessage());
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
                .body(Map.of(
                        "error", "not_found",
                        "message", e.getMessage() != null ? e.getMessage() : "技能不存在"
                ));
    }

    /** Missing/inaccessible session (unknown or other user) → 404 (non-leaking). */
    @ExceptionHandler(SessionNotFoundException.class)
    public ResponseEntity<Map<String, Object>> handleSessionNotFound(SessionNotFoundException e) {
        log.warn("Session not found: {}", e.getMessage());
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
                .body(Map.of(
                        "error", "not_found",
                        "message", e.getMessage() != null ? e.getMessage() : "会话不存在"
                ));
    }

    /** Manual summary rebuild failure (LLM/validation/lock/storage) → 400; old summary kept. */
    @ExceptionHandler(ContextCompressionException.class)
    public ResponseEntity<Map<String, Object>> handleContextCompression(ContextCompressionException e) {
        log.warn("Context compression request failed: {}", e.getMessage());
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(Map.of(
                        "error", "context_compression_failed",
                        "message", e.getMessage() != null ? e.getMessage() : "上下文摘要重建失败"
                ));
    }

    /**
     * Other domain exceptions → 400 with the message.
     */
    @ExceptionHandler(Uct8086Exception.class)
    public ResponseEntity<Map<String, Object>> handleUct8086Exception(Uct8086Exception e) {
        log.warn("Domain exception: {}", e.getMessage());
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(Map.of(
                        "error", "bad_request",
                        "message", e.getMessage()
                ));
    }

    /**
     * Request validation failures (e.g. blank/long skill name) → 400 with the message.
     */
    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, Object>> handleIllegalArgument(IllegalArgumentException e) {
        log.warn("Invalid request: {}", e.getMessage());
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(Map.of(
                        "error", "bad_request",
                        "message", e.getMessage() != null ? e.getMessage() : "Invalid request"
                ));
    }

    /** Evaluation: suite/run/trial not found → 404. */
    @ExceptionHandler(EvalError.NotFound.class)
    public ResponseEntity<Map<String, Object>> handleEvalNotFound(EvalError.NotFound e) {
        log.warn("Eval resource not found: {}", e.getMessage());
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
                .body(Map.of(
                        "error", "not_found",
                        "message", e.getMessage() != null ? e.getMessage() : "Eval resource not found"
                ));
    }

    /** Evaluation: invalid suite/gate/epochs/request → 400. */
    @ExceptionHandler(EvalError.Validation.class)
    public ResponseEntity<Map<String, Object>> handleEvalValidation(EvalError.Validation e) {
        log.warn("Eval request rejected: {}", e.getMessage());
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(Map.of(
                        "error", "bad_request",
                        "message", e.getMessage() != null ? e.getMessage() : "Invalid eval request"
                ));
    }

    /** Evaluation: state operation not allowed → 409. */
    @ExceptionHandler(EvalError.Conflict.class)
    public ResponseEntity<Map<String, Object>> handleEvalConflict(EvalError.Conflict e) {
        log.warn("Eval state conflict: {}", e.getMessage());
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(Map.of(
                        "error", "conflict",
                        "message", e.getMessage() != null ? e.getMessage() : "Eval state conflict"
                ));
    }

    /** Evaluation: authenticated user is not an allowed evaluation user → 403. */
    @ExceptionHandler(EvalError.Forbidden.class)
    public ResponseEntity<Map<String, Object>> handleEvalForbidden(EvalError.Forbidden e) {
        log.warn("Eval access forbidden: {}", e.getMessage());
        return ResponseEntity.status(HttpStatus.FORBIDDEN)
                .body(Map.of(
                        "error", "forbidden",
                        "message", e.getMessage() != null ? e.getMessage()
                                : "仅评测专用用户可使用评测功能"
                ));
    }
}
