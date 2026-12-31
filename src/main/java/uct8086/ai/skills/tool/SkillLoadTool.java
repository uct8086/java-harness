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
import java.util.Map;
import java.util.Optional;
import uct8086.ai.skills.model.Skill;
import uct8086.ai.skills.service.SkillNormalizer;
import uct8086.ai.skills.service.SkillRegistry;

/**
 * {@code skill_load} tool: progressive-disclosure on-demand loader.
 *
 * <p>Loads the full content of a skill by name from the system skills or the current
 * user's own skills. Returns a header (source, category, trigger scenario,
 * {@code whenNotToUse}) plus the content, truncated to
 * {@code uct8086.ai.skills.max-skill-content-chars}.
 */
@Component
public class SkillLoadTool extends AbstractTool {

    private static final Logger log = LoggerFactory.getLogger(SkillLoadTool.class);
    private static final int DEFAULT_MAX_CONTENT_CHARS = 12000;

    private final SkillRegistry skillRegistry;
    private final SessionManager sessionManager;
    private final HarnessProperties properties;

    public SkillLoadTool(SkillRegistry skillRegistry,
                         SessionManager sessionManager,
                         HarnessProperties properties) {
        super("skill_load",
                "Load the full content of one skill by name (skill_load). Use skill_load when the "
                        + "injected skill directory (or a skill_search result) shows a matching skill "
                        + "and you need its complete instructions before applying it. Only system "
                        + "skills and the current user's own skills can be loaded. Args: name "
                        + "(required). Returns the skill source, trigger scenario, when-not-to-use "
                        + "boundary and full content (truncated to the configured character limit).",
                ToolCategory.META,
                true);
        this.skillRegistry = skillRegistry;
        this.sessionManager = sessionManager;
        this.properties = properties;
    }

    @Override
    public String inputSchema() {
        return ToolSchemas.skillLoad();
    }

    @Override
    protected ToolResult doExecute(Map<String, Object> arguments, ToolExecutionContext context) {
        Long userId = SkillToolSupport.resolveUserId(sessionManager, context);
        if (userId == null) {
            return ToolResult.error("Cannot load skill: unable to resolve user for session "
                    + SkillToolSupport.sessionId(context), ToolErrorType.PERMISSION_DENIED);
        }
        Object nameArg = arguments == null ? null : arguments.get("name");
        String name = nameArg == null ? null : nameArg.toString().trim();
        if (name == null || name.isEmpty()) {
            return ToolResult.error("Missing required argument: name",
                    ToolErrorType.VALIDATION);
        }
        if (name.length() > SkillNormalizer.MAX_NAME_CHARS) {
            return ToolResult.error("Invalid skill name: too long (max "
                    + SkillNormalizer.MAX_NAME_CHARS + " chars)", ToolErrorType.VALIDATION);
        }

        Optional<Skill> found = skillRegistry.getAvailableSkill(userId, name);
        if (found == null || found.isEmpty()) {
            return ToolResult.error("Skill not found: " + name
                    + " (only system skills and your own skills can be loaded)",
                    ToolErrorType.NOT_FOUND);
        }
        Skill skill = found.get();
        String content = skill.content() == null ? "" : skill.content();
        int configuredMax = properties.getSkills().getMaxSkillContentChars();
        int maxChars = configuredMax > 0 ? configuredMax : DEFAULT_MAX_CONTENT_CHARS;
        boolean truncated = content.length() > maxChars;
        String shown = truncated ? content.substring(0, maxChars) : content;
        String source = skill.isSystemSkill() ? "system" : "user";

        StringBuilder sb = new StringBuilder();
        sb.append("Skill: ").append(skill.name()).append('\n');
        sb.append("Source: ").append(source);
        if (skill.isSystemSkill()) {
            sb.append(" (").append(skill.sourcePath()).append(')');
        } else {
            sb.append(" (current user)");
        }
        sb.append('\n');
        sb.append("Category: ").append(skill.category()).append(" / ").append(skill.subcategory()).append('\n');
        sb.append("When to use: ").append(skill.whenToUse()).append('\n');
        sb.append("When NOT to use: ")
                .append(skill.whenNotToUse() == null ? "未指定" : skill.whenNotToUse()).append('\n');
        sb.append("Length: ").append(content.length()).append(" chars")
                .append(truncated ? " (truncated to " + maxChars + ")" : "").append('\n');
        sb.append("---\n").append(shown);
        if (truncated) {
            sb.append("\n\n[内容已截断：仅展示前 ").append(maxChars).append(" / ")
                    .append(content.length()).append(" 字符]");
        }

        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("name", skill.name());
        metadata.put("source", source);
        metadata.put("category", skill.category());
        metadata.put("subcategory", skill.subcategory());
        metadata.put("truncated", truncated);
        metadata.put("length", content.length());
        metadata.put("returnedChars", shown.length());
        log.info("[SKILL-LOAD] tool userId={} name='{}' source={} returnedChars={} truncated={}",
                userId, skill.name(), source, shown.length(), truncated);
        return ToolResult.success(sb.toString(), metadata);
    }
}
