package uct8086.ai.memory.tool;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import uct8086.ai.common.enums.ToolCategory;
import uct8086.ai.common.enums.ToolErrorType;
import uct8086.ai.common.model.ToolExecutionContext;
import uct8086.ai.common.model.ToolResult;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.core.session.SessionManager;
import uct8086.ai.core.tool.AbstractTool;
import uct8086.ai.core.tool.ToolSchemas;

import java.util.LinkedHashMap;
import java.util.Map;
import uct8086.ai.memory.model.MemoryEntry;
import uct8086.ai.memory.model.MemoryKind;
import uct8086.ai.memory.model.MemorySourceType;
import uct8086.ai.memory.model.MemoryValidationException;
import uct8086.ai.memory.service.MemoryService;
import uct8086.ai.memory.support.MemorySanitizer;

/**
 * {@code memory_save} tool: lets the agent explicitly store a durable fact, preference or
 * rule about the user for future sessions.
 *
 * <p>User id and session id come from the server-side {@link ToolExecutionContext}; any
 * {@code userId} argument supplied by the model is ignored. Secrets are rejected by
 * {@link MemoryService}/{@link MemorySanitizer}.
 */
@Component
public class MemorySaveTool extends AbstractTool {

    private static final Logger log = LoggerFactory.getLogger(MemorySaveTool.class);

    private final MemoryService memoryService;
    private final SessionManager sessionManager;
    private final HarnessProperties properties;

    public MemorySaveTool(MemoryService memoryService,
                          SessionManager sessionManager,
                          HarnessProperties properties) {
        super("memory_save",
                "Save a durable long-term memory (fact, preference or rule) about the user that "
                        + "will be useful in future sessions. Use it when the user explicitly asks "
                        + "you to remember something or confirms a stable fact/rule. Do NOT save "
                        + "secrets, credentials, one-off or volatile state. Args: content (required), "
                        + "category/topic (optional), kind (fact|preference|rule|summary, default fact), "
                        + "importance (1-5, optional).",
                ToolCategory.META);
        this.memoryService = memoryService;
        this.sessionManager = sessionManager;
        this.properties = properties;
    }

    @Override
    public String inputSchema() {
        return ToolSchemas.memorySave();
    }

    @Override
    protected ToolResult doExecute(Map<String, Object> arguments, ToolExecutionContext context) {
        Long userId = MemoryToolSupport.resolveUserId(sessionManager, context);
        if (userId == null) {
            return ToolResult.error("Cannot save memory: unable to resolve user for session "
                    + MemoryToolSupport.sessionId(context), ToolErrorType.PERMISSION_DENIED);
        }

        Object contentArg = arguments.get("content");
        String content = contentArg == null ? null : contentArg.toString();
        if (content == null || content.isBlank()) {
            return ToolResult.error("Missing required argument: content",
                    ToolErrorType.VALIDATION);
        }

        String kindRaw = arguments.get("kind") == null ? null : arguments.get("kind").toString();
        MemoryKind kind = kindRaw == null || kindRaw.isBlank() ? MemoryKind.FACT : MemoryKind.from(kindRaw);
        if (kind == null) {
            return ToolResult.error("Invalid kind '" + kindRaw
                    + "'. Allowed: fact, preference, rule, summary", ToolErrorType.VALIDATION);
        }

        String category = arguments.get("category") == null ? null : arguments.get("category").toString().trim();
        if (category == null || category.isBlank()) {
            String topic = arguments.get("topic") == null ? null : arguments.get("topic").toString().trim();
            // v1 schema has no dedicated topic column: use topic as category fallback.
            category = (topic != null && !topic.isBlank()) ? topic : "general";
        }

        Integer requestedImportance = parseImportance(arguments.get("importance"));
        int importance = requestedImportance != null
                ? MemoryEntry.clampImportance(requestedImportance)
                : properties.getMemory().getDefaultImportance();

        MemoryEntry entry = new MemoryEntry(
                category,
                content,
                kind.value(),
                MemorySourceType.AGENT_INFERRED.value(),
                importance,
                MemoryToolSupport.sessionId(context),
                false);

        try {
            MemoryEntry saved = memoryService.save(
                    userId, entry, MemoryService.ACTOR_AGENT,
                    MemoryToolSupport.sessionId(context), "tool memory_save");
            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put("id", saved.id());
            metadata.put("category", saved.category());
            metadata.put("kind", saved.kind());
            metadata.put("importance", saved.importance());
            metadata.put("verified", Boolean.TRUE.equals(saved.verified()));
            metadata.put("contentHash", saved.contentHash());
            log.info("[MEMORY-SAVE] tool saved id={} userId={} category={} kind={} importance={}",
                    saved.id(), userId, saved.category(), saved.kind(), saved.importance());
            return ToolResult.success(
                    "Memory saved: id=" + saved.id()
                            + " [" + saved.category() + "|" + saved.kind() + "]"
                            + " importance=" + saved.importance()
                            + " (remembered as unverified unless later confirmed by the user)",
                    metadata);
        } catch (MemoryValidationException e) {
            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put("reason", e.getMessage());
            return ToolResult.error("Memory not saved: " + e.getMessage(),
                    ToolErrorType.VALIDATION, metadata);
        }
    }

    private static Integer parseImportance(Object raw) {
        if (raw == null) {
            return null;
        }
        if (raw instanceof Number n) {
            return n.intValue();
        }
        try {
            return Integer.parseInt(raw.toString().trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
