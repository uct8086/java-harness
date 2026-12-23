package uct8086.ai.memory;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import uct8086.ai.auth.entity.UserEntity;
import uct8086.ai.auth.mapper.UserMapper;
import uct8086.ai.core.config.HarnessProperties;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Periodic memory maintenance ("dedupe" pass): groups a user's active memories by content
 * hash and merges duplicates into the best keeper (verified &gt; importance &gt; earliest),
 * marking the rest {@code superseded} via {@link MemoryService#mergeDuplicate} (which also
 * writes history and removes stale vector entries).
 */
@Service
public class MemoryMaintenanceService {

    private static final Logger log = LoggerFactory.getLogger(MemoryMaintenanceService.class);

    private final UserMapper userMapper;
    private final MemoryMapper memoryMapper;
    private final MemoryService memoryService;
    private final MemorySanitizer sanitizer;
    private final HarnessProperties properties;

    public MemoryMaintenanceService(UserMapper userMapper,
                                    MemoryMapper memoryMapper,
                                    MemoryService memoryService,
                                    MemorySanitizer sanitizer,
                                    HarnessProperties properties) {
        this.userMapper = userMapper;
        this.memoryMapper = memoryMapper;
        this.memoryService = memoryService;
        this.sanitizer = sanitizer;
        this.properties = properties;
    }

    @Scheduled(cron = "${uct8086.ai.memory.maintenance-cron:0 30 3 * * *}")
    public void maintainAllUsers() {
        if (!properties.getMemory().isEnabled() || !properties.getMemory().isMaintenanceEnabled()) {
            log.info("[MEMORY-MAINTENANCE] disabled, skip scheduled maintenance");
            return;
        }
        List<UserEntity> users;
        try {
            users = userMapper.selectList(null);
        } catch (Exception e) {
            log.warn("[MEMORY-MAINTENANCE] failed to list users, skip: {}", e.getMessage());
            return;
        }
        if (users == null || users.isEmpty()) {
            return;
        }
        int processed = 0;
        for (UserEntity user : users) {
            if (!user.isEnabled()) {
                continue;
            }
            try {
                maintainUser(user.getId());
                processed++;
            } catch (Exception e) {
                log.warn("[MEMORY-MAINTENANCE] failed for user {}: {}", user.getId(), e.getMessage());
            }
        }
        log.info("[MEMORY-MAINTENANCE] scheduled maintenance done: {} / {} users", processed, users.size());
    }

    /**
     * Deduplicate one user's active memories by content hash.
     *
     * @return number of duplicate rows superseded
     */
    public int maintainUser(Long userId) {
        if (userId == null || !properties.getMemory().isEnabled()
                || !properties.getMemory().isMaintenanceEnabled()) {
            return 0;
        }
        List<MemoryEntity> active = memoryMapper.findByUserIdOrderByCreatedAtAsc(userId);
        if (active == null || active.size() < 2) {
            return 0;
        }
        Map<String, List<MemoryEntity>> byHash = new LinkedHashMap<>();
        for (MemoryEntity entity : active) {
            if (entity == null || entity.getId() == null) {
                continue;
            }
            String hash = entity.getContentHash();
            if (hash == null || hash.isBlank()) {
                hash = sanitizer.hash(entity.getContent());
            }
            byHash.computeIfAbsent(hash, k -> new ArrayList<>()).add(entity);
        }
        int duplicateGroups = 0;
        int merged = 0;
        for (List<MemoryEntity> group : byHash.values()) {
            if (group.size() < 2) {
                continue;
            }
            duplicateGroups++;
            group.sort(Comparator
                    .comparing((MemoryEntity e) -> Boolean.TRUE.equals(e.getVerified()), Comparator.reverseOrder())
                    .thenComparing(e -> e.getImportance() == null ? 0 : e.getImportance(), Comparator.reverseOrder())
                    .thenComparing(e -> e.getCreatedAt() == null ? LocalDateTime.MAX : e.getCreatedAt())
                    .thenComparing(e -> e.getId() == null ? "" : e.getId()));
            String keeperId = group.get(0).getId();
            for (int i = 1; i < group.size(); i++) {
                String duplicateId = group.get(i).getId();
                try {
                    if (memoryService.mergeDuplicate(userId, keeperId, duplicateId,
                            MemoryService.ACTOR_MAINTENANCE, "duplicate content_hash")) {
                        merged++;
                    }
                } catch (Exception e) {
                    log.warn("[MEMORY-MAINTENANCE] userId={} failed to merge {} into {}: {}",
                            userId, duplicateId, keeperId, e.getMessage());
                }
            }
        }
        log.info("[MEMORY-MAINTENANCE] userId={} active={} duplicateGroups={} merged={}",
                userId, active.size(), duplicateGroups, merged);
        return merged;
    }
}
