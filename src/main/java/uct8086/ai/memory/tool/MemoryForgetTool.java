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
import java.util.List;
import java.util.Map;
import uct8086.ai.memory.model.MemoryEntry;
import uct8086.ai.memory.model.MemorySearchOptions;
import uct8086.ai.memory.model.MemorySearchResult;
import uct8086.ai.memory.service.MemoryService;

/**
 * {@code memory_forget} tool: soft-delete a memory by id or by fact text.
 *
 * <p>When matching by fact, the tool only deletes an unambiguous match (exact normalized
 * content match, or a single search hit); otherwise it returns the candidate ids and asks the
 * caller to specify one, avoiding accidental deletion.
 */
@Component
public class MemoryForgetTool extends AbstractTool {

    private static final Logger log = LoggerFactory.getLogger(MemoryForgetTool.class);

    private static final int FORGET_MATCH_LIMIT = 5;

    private final MemoryService memoryService;
    private final SessionManager sessionManager;
    private final HarnessProperties properties;

    public MemoryForgetTool(MemoryService memoryService,
                            SessionManager sessionManager,
                            HarnessProperties properties) {
        super("memory_forget",
                "Forget (soft-delete) a long-term memory for the current user. Provide either "
                        + "'id' (preferred, from memory_search) or 'fact' (text to match). Deletion is "
                        + "reversible via memory restore/history and is scoped to the current user. "
                        + "Args: id (optional), fact (optional, one required).",
                ToolCategory.META);
        this.memoryService = memoryService;
        this.sessionManager = sessionManager;
        this.properties = properties;
    }

    @Override
    public String inputSchema() {
        return ToolSchemas.memoryForget();
    }

    @Override
    protected ToolResult doExecute(Map<String, Object> arguments, ToolExecutionContext context) {
        Long userId = MemoryToolSupport.resolveUserId(sessionManager, context);
        if (userId == null) {
            return ToolResult.error("Cannot forget memory: unable to resolve user for session "
                    + MemoryToolSupport.sessionId(context), ToolErrorType.PERMISSION_DENIED);
        }
        String id = arguments.get("id") == null ? null : arguments.get("id").toString().trim();
        String fact = arguments.get("fact") == null ? null : arguments.get("fact").toString().trim();
        if ((id == null || id.isBlank()) && (fact == null || fact.isBlank())) {
            return ToolResult.error("Provide either 'id' or 'fact'", ToolErrorType.VALIDATION);
        }

        if (id != null && !id.isBlank()) {
            return forgetById(userId, id);
        }

        // Match by fact: search candidates first to keep deletion explicit/safe.
        int limit = Math.max(FORGET_MATCH_LIMIT,
                properties.getMemory().getSearchTopK() > 0 ? properties.getMemory().getSearchTopK() : 5);
        MemorySearchResult result = memoryService.search(userId, fact, MemorySearchOptions.of(limit));
        List<MemoryEntry> entries = result == null ? List.of() : result.entries();
        if (entries.isEmpty()) {
            return ToolResult.error("No memory found matching fact: " + fact,
                    ToolErrorType.NOT_FOUND);
        }
        MemoryEntry exact = entries.stream()
                .filter(e -> e.content() != null && normalize(e.content()).equalsIgnoreCase(normalize(fact)))
                .findFirst()
                .orElse(null);
        MemoryEntry target = exact != null ? exact : (entries.size() == 1 ? entries.get(0) : null);
        if (target == null) {
            StringBuilder sb = new StringBuilder();
            sb.append("Multiple memories match; specify 'id' explicitly: ");
            for (MemoryEntry e : entries) {
                sb.append("\n- id=").append(e.id()).append(" :: ").append(e.content());
            }
            return ToolResult.error(sb.toString(), ToolErrorType.VALIDATION);
        }
        return forgetById(userId, target.id());
    }

    private ToolResult forgetById(Long userId, String id) {
        boolean forgotten = memoryService.forget(
                userId, id, MemoryService.ACTOR_AGENT, "tool memory_forget");
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("id", id);
        metadata.put("forgotten", forgotten);
        if (forgotten) {
            log.info("[MEMORY-FORGET] tool forgot id={} userId={}", id, userId);
            return ToolResult.success("Memory forgotten (soft-deleted, restorable): id=" + id, metadata);
        }
        return ToolResult.error("Memory not found or not owned by current user: id=" + id,
                ToolErrorType.NOT_FOUND, metadata);
    }

    private static String normalize(String text) {
        return text == null ? "" : text.trim().replaceAll("\\s+", " ");
    }
}
