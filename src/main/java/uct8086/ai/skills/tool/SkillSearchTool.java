package uct8086.ai.skills.tool;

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
import uct8086.ai.skills.model.Skill;
import uct8086.ai.skills.retrieval.SkillRetriever;
import uct8086.ai.skills.service.SkillRegistry;

/**
 * {@code skill_search} tool: on-demand search over the skill directory
 * (system skills + current user's skills). Returns catalog entries only
 * (name, trigger scenario, when-not-to-use boundary, category, source) — never full
 * skill content; call {@code skill_load(name)} for the full content.
 */
@Component
public class SkillSearchTool extends AbstractTool {

    private static final Logger log = LoggerFactory.getLogger(SkillSearchTool.class);
    private static final int MAX_DESCRIPTION_CHARS = 200;

    private final SkillRegistry skillRegistry;
    private final SkillRetriever skillRetriever;
    private final SessionManager sessionManager;
    private final HarnessProperties properties;

    public SkillSearchTool(SkillRegistry skillRegistry,
                           SkillRetriever skillRetriever,
                           SessionManager sessionManager,
                           HarnessProperties properties) {
        super("skill_search",
                "Search the skill directory on demand. Use this when the injected skill directory "
                        + "does not clearly cover the current task, or when you need to browse or "
                        + "filter skills by category/subcategory. Args: query (required), topK "
                        + "(optional, capped by config), category (optional, category or "
                        + "category/subcategory). Returns catalog entries (name, whenToUse, "
                        + "whenNotToUse, category) only — call skill_load(name) to read full content.",
                ToolCategory.META,
                true);
        this.skillRegistry = skillRegistry;
        this.skillRetriever = skillRetriever;
        this.sessionManager = sessionManager;
        this.properties = properties;
    }

    @Override
    public String inputSchema() {
        int max = properties.getSkills().getToolSearchMaxTopK() > 0
                ? properties.getSkills().getToolSearchMaxTopK() : 20;
        return ToolSchemas.skillSearch(max);
    }

    @Override
    protected ToolResult doExecute(Map<String, Object> arguments, ToolExecutionContext context) {
        Long userId = SkillToolSupport.resolveUserId(sessionManager, context);
        if (userId == null) {
            return ToolResult.error("Cannot search skills: unable to resolve user for session "
                    + SkillToolSupport.sessionId(context), ToolErrorType.PERMISSION_DENIED);
        }
        Object queryArg = arguments == null ? null : arguments.get("query");
        String query = queryArg == null ? null : queryArg.toString().trim();
        if (query == null || query.isEmpty()) {
            return ToolResult.error("Missing required argument: query",
                    ToolErrorType.VALIDATION);
        }

        HarnessProperties.Skills cfg = properties.getSkills();
        int defaultTopK = cfg.getSearchDefaultTopK() > 0 ? cfg.getSearchDefaultTopK() : 5;
        int configuredMax = cfg.getToolSearchMaxTopK() > 0 ? cfg.getToolSearchMaxTopK() : 20;
        int requestedTopK = parseTopK(arguments.get("topK"), defaultTopK);
        int topK = Math.max(1, Math.min(requestedTopK, configuredMax));

        Object categoryArg = arguments.get("category");
        String category = categoryArg == null ? null : categoryArg.toString().trim();
        if (category != null && category.isEmpty()) {
            category = null;
        }

        List<Skill> available = skillRegistry.listAvailableSkills(userId);
        List<Skill> results = skillRetriever.retrieve(available, query, topK, category);

        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("count", results.size());
        metadata.put("topK", topK);
        metadata.put("category", category);
        metadata.put("names", results.stream().map(Skill::name).toList());

        if (results.isEmpty()) {
            log.info("[SKILL-SEARCH] tool found nothing userId={} query='{}' category={} topK={}",
                    userId, query, category, topK);
            return ToolResult.success("No matching skills found.", metadata);
        }

        StringBuilder sb = new StringBuilder();
        sb.append("以下为技能目录条目（仅目录信息，不含全文）；确认适用后请调用 skill_load(name) 读取完整内容。\n");
        for (Skill skill : results) {
            String source = skill.isSystemSkill() ? "系统技能" : "用户技能";
            sb.append("- ").append(skill.name())
                    .append(" [").append(skill.category()).append(" / ").append(skill.subcategory()).append("]")
                    .append(" (").append(source).append(")\n");
            sb.append("  触发场景: ").append(skill.whenToUse()).append('\n');
            sb.append("  不适用于: ")
                    .append(skill.whenNotToUse() == null ? "未指定" : skill.whenNotToUse()).append('\n');
            if (!skill.description().isBlank() && !skill.description().equals(skill.whenToUse())) {
                String description = skill.description().length() <= MAX_DESCRIPTION_CHARS
                        ? skill.description()
                        : skill.description().substring(0, MAX_DESCRIPTION_CHARS) + "…";
                sb.append("  描述: ").append(description).append('\n');
            }
        }
        log.info("[SKILL-SEARCH] tool userId={} query='{}' category={} topK={} returned={}",
                userId, query, category, topK, results.size());
        return ToolResult.success(sb.toString().trim(), metadata);
    }

    private static int parseTopK(Object raw, int defaultValue) {
        if (raw == null) {
            return defaultValue;
        }
        if (raw instanceof Number n) {
            return n.intValue();
        }
        try {
            return Integer.parseInt(raw.toString().trim());
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }
}
