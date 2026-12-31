package uct8086.ai.mcp.config;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import uct8086.ai.common.model.McpServerConfig;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.mcp.persistence.McpServerEntity;
import uct8086.ai.mcp.persistence.McpServerMapper;

/**
 * Manages MCP server configurations, persisted in MySQL ({@code harness_mcp_server})
 * and scoped per user.
 *
 * <p>All reads/writes go directly to the database (no in-memory cache), isolated by
 * {@code user_id}, so configs survive container rebuilds and stay consistent across
 * horizontally-scaled instances.
 *
 * <p>Legacy JSON files under {@code .uct8086/mcp-servers/{userId}.json} are imported
 * into the database on startup when that user still has no DB configs. The import is
 * read-only for the legacy files (never deleted or modified) and idempotent (skipped
 * once DB configs exist). If the table has not been migrated yet, startup only logs a
 * warning and the import is retried once on the first {@link #listAll(Long)} /
 * {@link #get(Long, String)} call.
 */
@Component
public class McpConfigManager {

    private static final Logger log = LoggerFactory.getLogger(McpConfigManager.class);

    private static final String DEFAULT_TYPE = "streamable-http";
    private static final TypeReference<List<McpServerConfig>> CONFIG_LIST_TYPE =
            new TypeReference<>() {};
    private static final TypeReference<List<String>> ARGS_LIST_TYPE =
            new TypeReference<>() {};

    // Legacy JSON configs read-only root; no longer written by this manager.
    private final Path legacyConfigRoot;
    private final McpServerMapper mapper;
    private final ObjectMapper objectMapper;

    private final Object legacyMigrationLock = new Object();
    private volatile boolean legacyMigrationPending = true;
    private final AtomicBoolean lazyLegacyMigrationAttempted = new AtomicBoolean(false);

    @Autowired
    public McpConfigManager(HarnessProperties properties,
                            McpServerMapper mapper,
                            ObjectMapper objectMapper) {
        String workingDir = properties.getWorkingDirectory() != null
                ? properties.getWorkingDirectory()
                : System.getProperty("user.dir");
        this.legacyConfigRoot = Path.of(workingDir, ".uct8086", "mcp-servers");
        this.mapper = mapper;
        this.objectMapper = objectMapper;
    }

    // ---- CRUD (scoped by userId) ----

    public List<McpServerConfig> listAll(Long userId) {
        retryLegacyMigrationIfPending();
        if (userId == null) {
            return List.of();
        }
        List<McpServerEntity> entities = mapper.findByUserIdOrderByNameAsc(userId);
        if (entities == null || entities.isEmpty()) {
            return List.of();
        }
        return entities.stream()
                .filter(Objects::nonNull)
                .map(this::toConfig)
                .sorted(Comparator
                        .comparing(McpServerConfig::name,
                                Comparator.nullsLast(Comparator.<String>naturalOrder()))
                        .thenComparing(McpServerConfig::id,
                                Comparator.nullsLast(Comparator.<String>naturalOrder())))
                .toList();
    }

    public Optional<McpServerConfig> get(Long userId, String id) {
        retryLegacyMigrationIfPending();
        if (userId == null || id == null || id.isBlank()) {
            return Optional.empty();
        }
        McpServerEntity entity = mapper.findByUserIdAndId(userId, id);
        return Optional.ofNullable(entity).map(this::toConfig);
    }

    public McpServerConfig save(Long userId, McpServerConfig config) {
        if (userId == null) {
            throw new IllegalArgumentException("userId must not be null");
        }
        if (config == null) {
            throw new IllegalArgumentException("MCP server config must not be null");
        }
        String id = config.id() != null && !config.id().isBlank()
                ? config.id()
                : UUID.randomUUID().toString().substring(0, 8);
        String type = config.type() != null && !config.type().isBlank()
                ? config.type()
                : DEFAULT_TYPE;
        List<String> args = config.args() != null ? config.args() : List.of();
        McpServerConfig normalized = new McpServerConfig(
                id, config.name(), type, config.command(), args, config.url(), config.enabled());

        LocalDateTime now = LocalDateTime.now();
        McpServerEntity entity = toEntity(userId, normalized, now);
        try {
            McpServerEntity existing = mapper.findByUserIdAndId(userId, id);
            if (existing != null) {
                entity.setCreatedAt(existing.getCreatedAt() != null ? existing.getCreatedAt() : now);
                entity.setUpdatedAt(now);
                mapper.updateById(entity);
            } else {
                entity.setCreatedAt(now);
                entity.setUpdatedAt(now);
                mapper.insert(entity);
            }
        } catch (Exception e) {
            log.error("Failed to save MCP server config for user {}: {} ({})",
                    userId, normalized.name(), id, e);
            throw new IllegalStateException(
                    "Failed to save MCP server config for user " + userId + ": "
                            + normalized.name() + " (" + id + ")", e);
        }
        log.info("Saved MCP server config for user {}: {} ({})", userId, normalized.name(), id);
        return normalized;
    }

    public boolean delete(Long userId, String id) {
        if (userId == null || id == null || id.isBlank()) {
            return false;
        }
        int rows;
        try {
            rows = mapper.deleteByUserIdAndId(userId, id);
        } catch (Exception e) {
            log.error("Failed to delete MCP server config for user {}: {}", userId, id, e);
            throw new IllegalStateException(
                    "Failed to delete MCP server config for user " + userId + ": " + id, e);
        }
        boolean deleted = rows > 0;
        if (deleted) {
            log.info("Deleted MCP server config for user {}: {}", userId, id);
        }
        return deleted;
    }

    // ---- Legacy JSON import (read-only, idempotent) ----

    /**
     * Import legacy {@code .uct8086/mcp-servers/{userId}.json} files into the DB.
     *
     * <p>Runs at startup via {@code @PostConstruct}. Any parse or DB failure is logged
     * as a warning and never fails application startup; DB failures (for example the
     * {@code harness_mcp_server} table not migrated yet) keep the migration pending so
     * the first {@code listAll}/{@code get} call can retry it once.
     */
    @PostConstruct
    public void migrateLegacyConfigs() {
        synchronized (legacyMigrationLock) {
            if (!legacyMigrationPending) {
                return;
            }
            if (scanAndImportLegacyConfigs()) {
                legacyMigrationPending = false;
            }
        }
    }

    private void retryLegacyMigrationIfPending() {
        if (!legacyMigrationPending) {
            return;
        }
        if (!lazyLegacyMigrationAttempted.compareAndSet(false, true)) {
            return;
        }
        synchronized (legacyMigrationLock) {
            if (!legacyMigrationPending) {
                return;
            }
            if (scanAndImportLegacyConfigs()) {
                legacyMigrationPending = false;
            }
        }
    }

    /**
     * @return {@code true} when the pass completed (or found nothing to do), {@code false}
     *         when a DB failure should be retried later (e.g. table not created yet).
     */
    private boolean scanAndImportLegacyConfigs() {
        if (!Files.isDirectory(legacyConfigRoot)) {
            log.debug("No legacy MCP config directory at {}", legacyConfigRoot);
            return true;
        }
        List<Path> files;
        try (Stream<Path> stream = Files.list(legacyConfigRoot)) {
            files = stream
                    .filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".json"))
                    .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                    .toList();
        } catch (IOException e) {
            log.warn("[MCP-MIGRATE] failed to list legacy MCP config directory {}: {}",
                    legacyConfigRoot, e.getMessage());
            return false;
        }
        if (files.isEmpty()) {
            return true;
        }

        boolean allDone = true;
        for (Path file : files) {
            Long userId = parseLegacyUserId(file);
            if (userId == null) {
                continue;
            }
            List<McpServerConfig> legacyConfigs = readLegacyConfigs(file);
            if (legacyConfigs.isEmpty()) {
                continue;
            }
            List<McpServerEntity> existing;
            try {
                existing = mapper.findByUserIdOrderByNameAsc(userId);
            } catch (Exception e) {
                log.warn("[MCP-MIGRATE] cannot query DB for user {} (table missing?): {}",
                        userId, e.getMessage());
                allDone = false;
                continue;
            }
            if (existing != null && !existing.isEmpty()) {
                log.info("[MCP-MIGRATE] skip legacy import for user {} from {} (DB already has {} configs)",
                        userId, file, existing.size());
                continue;
            }
            int imported = 0;
            try {
                for (McpServerConfig legacyConfig : legacyConfigs) {
                    save(userId, legacyConfig);
                    imported++;
                }
                if (imported > 0) {
                    log.info("[MCP-MIGRATE] imported {} legacy MCP configs for user {} from {}",
                            imported, userId, file);
                }
            } catch (Exception e) {
                log.warn("[MCP-MIGRATE] failed to import legacy MCP configs for user {} from {}: {}",
                        userId, file, e.getMessage());
                allDone = false;
            }
        }
        return allDone;
    }

    private Long parseLegacyUserId(Path file) {
        String fileName = file.getFileName().toString();
        String base = fileName.substring(0, fileName.length() - ".json".length());
        try {
            return Long.parseLong(base);
        } catch (NumberFormatException e) {
            log.warn("[MCP-MIGRATE] ignoring legacy MCP config file with non-numeric user id: {}", file);
            return null;
        }
    }

    private List<McpServerConfig> readLegacyConfigs(Path file) {
        try {
            List<McpServerConfig> configs = objectMapper.readValue(file.toFile(), CONFIG_LIST_TYPE);
            if (configs == null) {
                return List.of();
            }
            return configs.stream().filter(Objects::nonNull).toList();
        } catch (Exception e) {
            log.warn("[MCP-MIGRATE] failed to parse legacy MCP config file {}: {}",
                    file, e.getMessage());
            return List.of();
        }
    }

    // ---- Entity <-> model mapping ----

    private McpServerEntity toEntity(Long userId, McpServerConfig config, LocalDateTime now) {
        McpServerEntity entity = new McpServerEntity();
        entity.setId(config.id());
        entity.setUserId(userId);
        entity.setName(config.name());
        entity.setType(config.type() != null && !config.type().isBlank()
                ? config.type() : DEFAULT_TYPE);
        entity.setCommand(config.command());
        entity.setArgsJson(serializeArgs(config));
        entity.setUrl(config.url());
        entity.setEnabled(config.enabled());
        entity.setCreatedAt(now);
        entity.setUpdatedAt(now);
        return entity;
    }

    private String serializeArgs(McpServerConfig config) {
        try {
            List<String> args = config.args() != null ? config.args() : List.of();
            return objectMapper.writeValueAsString(args);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to serialize MCP args for " + config.id(), e);
        }
    }

    private McpServerConfig toConfig(McpServerEntity entity) {
        return new McpServerConfig(
                entity.getId(),
                entity.getName(),
                entity.getType() != null && !entity.getType().isBlank()
                        ? entity.getType() : DEFAULT_TYPE,
                entity.getCommand(),
                parseArgs(entity),
                entity.getUrl(),
                entity.getEnabled() == null || entity.getEnabled());
    }

    private List<String> parseArgs(McpServerEntity entity) {
        String raw = entity.getArgsJson();
        if (raw == null || raw.isBlank()) {
            log.warn("MCP server config {}/{} has empty args_json; falling back to empty args",
                    entity.getUserId(), entity.getId());
            return List.of();
        }
        try {
            List<String> parsed = objectMapper.readValue(raw, ARGS_LIST_TYPE);
            if (parsed == null) {
                return List.of();
            }
            return parsed.stream().filter(Objects::nonNull).toList();
        } catch (Exception e) {
            log.warn("Invalid args_json for MCP server config {}/{}: {}; falling back to empty args",
                    entity.getUserId(), entity.getId(), e.getMessage());
            return List.of();
        }
    }
}
