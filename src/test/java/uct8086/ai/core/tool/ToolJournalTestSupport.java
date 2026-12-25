package uct8086.ai.core.tool;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.dao.DuplicateKeyException;
import uct8086.ai.common.enums.ToolInvocationStatus;

/**
 * In-memory Mockito-backed {@link ToolInvocationMapper} simulating the unique index
 * {@code (user_id, idempotency_key)} and MyBatis-Plus id assignment/update semantics.
 */
final class ToolJournalTestSupport {

    private ToolJournalTestSupport() {
    }

    static final class FakeMapper {
        private final Map<Long, ToolInvocationEntity> byId = new LinkedHashMap<>();
        private final Map<String, ToolInvocationEntity> byKey = new LinkedHashMap<>();
        private final AtomicLong idSeq = new AtomicLong();
        private final ToolInvocationMapper mapper;
        volatile boolean failInserts;
        volatile boolean failLookups;

        FakeMapper() {
            mapper = mock(ToolInvocationMapper.class);
            when(mapper.insert(any(ToolInvocationEntity.class))).thenAnswer(invocation -> {
                if (failInserts) {
                    throw new RuntimeException("db down");
                }
                ToolInvocationEntity entity = invocation.getArgument(0);
                synchronized (this) {
                    String key = entity.getUserId() + "|" + entity.getIdempotencyKey();
                    if (byKey.containsKey(key)) {
                        throw new DuplicateKeyException("Duplicate entry for key '" + key + "'");
                    }
                    if (entity.getId() == null) {
                        entity.setId(idSeq.incrementAndGet());
                    }
                    byId.put(entity.getId(), entity);
                    byKey.put(key, entity);
                }
                return 1;
            });
            when(mapper.findByUserIdAndIdempotencyKey(anyLong(), anyString()))
                    .thenAnswer(invocation -> {
                        if (failLookups) {
                            throw new RuntimeException("lookup db down");
                        }
                        Long userId = invocation.getArgument(0);
                        String key = invocation.getArgument(1);
                        synchronized (this) {
                            return byKey.get(userId + "|" + key);
                        }
                    });
            when(mapper.findStaleRunning(any(LocalDateTime.class), anyInt())).thenAnswer(invocation -> {
                if (failLookups) {
                    throw new RuntimeException("stale lookup db down");
                }
                LocalDateTime cutoff = invocation.getArgument(0);
                int limit = invocation.getArgument(1);
                synchronized (this) {
                    return byId.values().stream()
                            .filter(e -> ToolInvocationStatus.RUNNING.name().equals(e.getStatus()))
                            .filter(e -> e.getStartedAt() != null && e.getStartedAt().isBefore(cutoff))
                            .sorted(Comparator.comparing(ToolInvocationEntity::getStartedAt)
                                    .thenComparing(ToolInvocationEntity::getId))
                            .limit(Math.max(1, limit))
                            .toList();
                }
            });
            when(mapper.markStaleRunningFailed(anyLong(), anyString(), anyString(), anyString(),
                    any(LocalDateTime.class), anyLong())).thenAnswer(invocation -> {
                if (failInserts) {
                    throw new RuntimeException("stale update db down");
                }
                Long id = invocation.getArgument(0);
                String status = invocation.getArgument(1);
                String errorType = invocation.getArgument(2);
                String resultText = invocation.getArgument(3);
                LocalDateTime finishedAt = invocation.getArgument(4);
                long durationMs = invocation.getArgument(5);
                synchronized (this) {
                    ToolInvocationEntity existing = byId.get(id);
                    if (existing == null
                            || !ToolInvocationStatus.RUNNING.name().equals(existing.getStatus())) {
                        return 0;
                    }
                    existing.setStatus(status);
                    existing.setErrorType(errorType);
                    if (existing.getResultText() == null) {
                        existing.setResultText(resultText);
                    }
                    existing.setFinishedAt(finishedAt);
                    existing.setDurationMs(durationMs);
                    return 1;
                }
            });
            when(mapper.updateById(any(ToolInvocationEntity.class))).thenAnswer(invocation -> {
                ToolInvocationEntity update = invocation.getArgument(0);
                synchronized (this) {
                    ToolInvocationEntity existing = byId.get(update.getId());
                    if (existing == null) {
                        return 0;
                    }
                    if (update.getStatus() != null) {
                        existing.setStatus(update.getStatus());
                    }
                    if (update.getErrorType() != null) {
                        existing.setErrorType(update.getErrorType());
                    } else if (ToolInvocationStatus.SUCCEEDED.name().equals(update.getStatus())) {
                        existing.setErrorType(null);
                    }
                    if (update.getResultText() != null) {
                        existing.setResultText(update.getResultText());
                    }
                    if (update.getArgumentsJson() != null) {
                        existing.setArgumentsJson(update.getArgumentsJson());
                    }
                    if (update.getArgumentsHash() != null) {
                        existing.setArgumentsHash(update.getArgumentsHash());
                    }
                    if (update.getAttempts() != null) {
                        existing.setAttempts(update.getAttempts());
                    }
                    if (update.getStartedAt() != null) {
                        existing.setStartedAt(update.getStartedAt());
                    }
                    if (update.getFinishedAt() != null) {
                        existing.setFinishedAt(update.getFinishedAt());
                    }
                    if (update.getDurationMs() != null) {
                        existing.setDurationMs(update.getDurationMs());
                    }
                    return 1;
                }
            });
        }

        ToolInvocationMapper mapper() {
            return mapper;
        }

        synchronized List<ToolInvocationEntity> rows() {
            return new ArrayList<>(byId.values());
        }

        synchronized ToolInvocationEntity rowByKey(String key) {
            return byKey.get("0|" + key);
        }
    }
}
