package uct8086.ai.observability;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import uct8086.ai.core.config.HarnessProperties;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * MySQL-backed best-effort trace recorder.
 *
 * <p>Persists events to {@code harness_trace_event} (append-only). Disabled by
 * {@code uct8086.ai.observability.enabled=false} or {@code db-enabled=false}; any DB or
 * serialization failure is logged as a warning and swallowed so business requests are
 * never blocked. String attribute values longer than {@code attr-max-chars} are
 * truncated; query/answer preview keys are omitted when {@code capture-content=false}.
 */
@Component
public class DefaultTraceRecorder implements TraceRecorder {

    private static final Logger log = LoggerFactory.getLogger(DefaultTraceRecorder.class);

    private static final int MAX_TRACE_ID_CHARS = 64;
    private static final int MAX_NAME_CHARS = 128;
    private static final Pattern UNSAFE_TRACE_CHARS = Pattern.compile("[^A-Za-z0-9._:-]");
    private static final Set<String> CONTENT_KEYS = Set.of(
            "answerPreview", "rawQuery", "resolvedQuery", "query", "content");

    private final TraceEventMapper mapper;
    private final HarnessProperties properties;
    private final ObjectMapper objectMapper;

    public DefaultTraceRecorder(TraceEventMapper mapper,
                                HarnessProperties properties,
                                ObjectMapper objectMapper) {
        this.mapper = mapper;
        this.properties = properties;
        this.objectMapper = objectMapper;
    }

    @Override
    public boolean isEnabled() {
        return properties.getObservability().isEnabled();
    }

    @Override
    public TraceContext startTrace(String traceId, Long userId, String sessionId) {
        String normalized = normalizeTraceId(traceId);
        if (normalized == null) {
            normalized = UUID.randomUUID().toString();
        }
        return new TraceContext(normalized, userId, sessionId, UUID.randomUUID().toString());
    }

    @Override
    public void record(String stage, String name, String status, Long durationMs,
                       Map<String, Object> attributes) {
        record(TraceContextHolder.current().orElse(null), stage, name, status, durationMs, attributes);
    }

    @Override
    public void record(TraceContext context, String stage, String name, String status,
                       Long durationMs, Map<String, Object> attributes) {
        if (stage == null || stage.isBlank()) {
            return;
        }
        HarnessProperties.Observability cfg = properties.getObservability();
        if (!cfg.isEnabled() || !cfg.isDbEnabled() || mapper == null) {
            log.debug("[TRACE] skip record stage={} (enabled={}, dbEnabled={})",
                    stage, cfg.isEnabled(), cfg.isDbEnabled());
            return;
        }
        try {
            TraceContext ctx = context != null ? context : TraceContextHolder.current().orElse(null);
            String traceId = ctx != null && ctx.traceId() != null && !ctx.traceId().isBlank()
                    ? ctx.traceId() : UUID.randomUUID().toString();
            TraceEventEntity entity = new TraceEventEntity();
            entity.setTraceId(traceId);
            entity.setSpanId(UUID.randomUUID().toString());
            entity.setParentSpanId(ctx != null ? ctx.spanId() : null);
            entity.setUserId(ctx != null ? ctx.userId() : null);
            entity.setSessionId(ctx != null ? ctx.sessionId() : null);
            entity.setStage(stage);
            entity.setName(name == null ? null
                    : (name.length() <= MAX_NAME_CHARS ? name : name.substring(0, MAX_NAME_CHARS)));
            entity.setStatus(normalizeStatus(status));
            entity.setDurationMs(durationMs);
            entity.setAttributesJson(serializeAttributes(attributes, cfg));
            entity.setCreatedAt(LocalDateTime.now());
            mapper.insert(entity);
            log.debug("[TRACE] traceId={} stage={} status={} durationMs={}",
                    traceId, stage, entity.getStatus(), durationMs);
        } catch (Exception e) {
            log.warn("[TRACE] failed to record trace event stage={}: {}", stage, e.getMessage());
        }
    }

    @Override
    public void completeTrace(TraceContext context, String status, Long durationMs,
                              Map<String, Object> attributes) {
        record(context, "request.complete", "agent.request", status, durationMs, attributes);
    }

    @Override
    public List<TraceEventEntity> findByTraceId(String traceId) {
        if (traceId == null || traceId.isBlank() || mapper == null) {
            return List.of();
        }
        try {
            List<TraceEventEntity> rows = mapper.findByTraceIdOrderByIdAsc(traceId.trim());
            return rows == null ? List.of() : rows;
        } catch (Exception e) {
            log.warn("[TRACE] failed to query traceId={}: {}", traceId, e.getMessage());
            return List.of();
        }
    }

    @Override
    public List<TraceEventEntity> findBySessionId(String sessionId, int limit) {
        if (sessionId == null || sessionId.isBlank() || mapper == null) {
            return List.of();
        }
        int safeLimit = limit <= 0 ? 100 : Math.min(limit, 500);
        try {
            List<TraceEventEntity> rows = mapper.findBySessionIdOrderByCreatedAtDesc(sessionId.trim(), safeLimit);
            return rows == null ? List.of() : rows;
        } catch (Exception e) {
            log.warn("[TRACE] failed to query sessionId={}: {}", sessionId, e.getMessage());
            return List.of();
        }
    }

    /** Normalize an incoming trace id: strip CR/LF, restrict charset, cap to 64 chars. */
    static String normalizeTraceId(String traceId) {
        if (traceId == null) {
            return null;
        }
        String cleaned = traceId.replace("\r", "").replace("\n", "").trim();
        if (cleaned.isEmpty()) {
            return null;
        }
        cleaned = UNSAFE_TRACE_CHARS.matcher(cleaned).replaceAll("_");
        if (cleaned.length() > MAX_TRACE_ID_CHARS) {
            cleaned = cleaned.substring(0, MAX_TRACE_ID_CHARS);
        }
        return cleaned.isBlank() ? null : cleaned;
    }

    private static String normalizeStatus(String status) {
        if (status == null || status.isBlank()) {
            return "ok";
        }
        String value = status.trim().toLowerCase(java.util.Locale.ROOT);
        if (value.length() > 16) {
            value = value.substring(0, 16);
        }
        return value;
    }

    /** Serialize attributes with content filtering and per-value string truncation. */
    String serializeAttributes(Map<String, Object> attributes, HarnessProperties.Observability cfg) {
        if (attributes == null || attributes.isEmpty()) {
            return "{}";
        }
        try {
            Map<String, Object> safe = new LinkedHashMap<>();
            for (Map.Entry<String, Object> entry : attributes.entrySet()) {
                if (entry.getKey() == null) {
                    continue;
                }
                String key = entry.getKey();
                if (!cfg.isCaptureContent() && CONTENT_KEYS.contains(key)) {
                    continue;
                }
                safe.put(key, sanitizeValue(entry.getValue(), cfg.getAttrMaxChars(), 0));
            }
            return objectMapper.writeValueAsString(safe);
        } catch (Exception e) {
            log.warn("[TRACE] failed to serialize trace attributes: {}", e.getMessage());
            return "{}";
        }
    }

    private static Object sanitizeValue(Object value, int maxChars, int depth) {
        if (value == null) {
            return null;
        }
        if (value instanceof CharSequence cs) {
            return truncateString(cs.toString(), maxChars);
        }
        if (value instanceof Number || value instanceof Boolean) {
            return value;
        }
        if (value instanceof Map<?, ?> map) {
            if (depth >= 4) {
                return "[truncated]";
            }
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                out.put(String.valueOf(entry.getKey()), sanitizeValue(entry.getValue(), maxChars, depth + 1));
            }
            return out;
        }
        if (value instanceof Collection<?> collection) {
            if (depth >= 4) {
                return "[truncated]";
            }
            List<Object> out = new ArrayList<>();
            for (Object item : collection) {
                out.add(sanitizeValue(item, maxChars, depth + 1));
            }
            return out;
        }
        return truncateString(String.valueOf(value), maxChars);
    }

    private static String truncateString(String value, int maxChars) {
        if (value == null || maxChars <= 0 || value.length() <= maxChars) {
            return value;
        }
        if (maxChars == 1) {
            return "…";
        }
        return value.substring(0, maxChars - 1) + "…";
    }
}
