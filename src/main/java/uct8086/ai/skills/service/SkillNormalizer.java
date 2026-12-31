package uct8086.ai.skills.service;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import uct8086.ai.skills.model.Skill;

/**
 * Normalizes and validates skills at every write/registration entry point
 * ({@link SkillRegistry#register}, {@code POST /api/skills}, skill tooling).
 *
 * <p>Rules:
 * <ul>
 *   <li>name is required, trimmed and capped at {@value #MAX_NAME_CHARS} chars (over-long rejected);</li>
 *   <li>description / whenToUse / whenNotToUse / category / subcategory are trimmed and capped
 *       (over-long values are truncated with a warning instead of failing the request);</li>
 *   <li>whenToUse falls back to description; whenNotToUse may be empty;</li>
 *   <li>missing category/subcategory fall back to {@value Skill#UNCATEGORIZED};
 *       {@code "领域/子类"} shorthand is split automatically;</li>
 *   <li>a very short / overly broad description only logs a WARN suggesting a trigger-scenario
 *       rewrite — it never rejects the request.</li>
 * </ul>
 */
public final class SkillNormalizer {

    private static final Logger log = LoggerFactory.getLogger(SkillNormalizer.class);

    public static final int MAX_NAME_CHARS = 128;
    public static final int MAX_DESCRIPTION_CHARS = 512;
    public static final int MAX_WHEN_TO_USE_CHARS = 2000;
    public static final int MAX_WHEN_NOT_TO_USE_CHARS = 2000;
    public static final int MAX_CATEGORY_CHARS = 128;
    public static final int MAX_SUBCATEGORY_CHARS = 128;
    public static final int GENERIC_DESCRIPTION_MIN_CHARS = 8;

    /** Broad/generic wording that usually describes "what it is" instead of "when to use". */
    private static final List<String> GENERIC_HINTS = List.of(
            "负责", "通用", "助手", "工具", "技能", "各种", "各类", "生成", "处理", "管理", "帮助",
            "help", "general", "assistant", "utility", "various", "tool", "skill");

    private SkillNormalizer() {
    }

    /**
     * Normalize a raw skill and validate required fields.
     *
     * @throws IllegalArgumentException when the skill is null or its name is blank / too long
     */
    public static Skill normalize(Skill raw) {
        if (raw == null) {
            throw new IllegalArgumentException("技能不能为空");
        }
        String name = trimToEmpty(raw.name());
        if (name.isEmpty()) {
            throw new IllegalArgumentException("技能 name 不能为空");
        }
        if (name.length() > MAX_NAME_CHARS) {
            throw new IllegalArgumentException("技能 name 长度不能超过 " + MAX_NAME_CHARS + " 字符");
        }

        String description = cap(trimToEmpty(raw.description()), MAX_DESCRIPTION_CHARS, "description", name);
        String whenToUseRaw = trimToEmpty(raw.whenToUse());
        String whenToUse = cap(whenToUseRaw.isEmpty() ? description : whenToUseRaw,
                MAX_WHEN_TO_USE_CHARS, "whenToUse", name);
        String whenNotToUseRaw = trimToEmpty(raw.whenNotToUse());
        String whenNotToUse = whenNotToUseRaw.isEmpty()
                ? null
                : cap(whenNotToUseRaw, MAX_WHEN_NOT_TO_USE_CHARS, "whenNotToUse", name);

        String[] categories = Skill.splitCategory(raw.category(), raw.subcategory());
        String category = cap(categories[0], MAX_CATEGORY_CHARS, "category", name);
        String subcategory = cap(categories[1], MAX_SUBCATEGORY_CHARS, "subcategory", name);

        if (isGenericDescription(description)) {
            log.warn("[SKILL-NORMALIZE] 技能 '{}' 的 description 过泛（\"{}\"），建议改写为触发场景，"
                    + "例如：\"当用户要求制作汇报材料、季度总结或演示文稿时使用\"", name, description);
        }

        Map<String, String> metadata = raw.metadata() == null ? Map.of() : raw.metadata();
        return new Skill(name, description, raw.content(), raw.sourcePath(), metadata,
                whenToUse, whenNotToUse, category, subcategory);
    }

    /**
     * Heuristic for a "what it is" description that is too short/broad to route well.
     * Exposed for tests and diagnostics; never causes a rejection.
     */
    public static boolean isGenericDescription(String description) {
        String d = trimToEmpty(description).toLowerCase(Locale.ROOT);
        if (d.length() < GENERIC_DESCRIPTION_MIN_CHARS) {
            return true;
        }
        if (d.length() <= 24) {
            for (String hint : GENERIC_HINTS) {
                if (d.contains(hint)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static String cap(String value, int max, String field, String skillName) {
        if (value == null) {
            return "";
        }
        if (value.length() <= max) {
            return value;
        }
        log.warn("[SKILL-NORMALIZE] 技能 '{}' 的 {} 超过 {} 字符，已截断为 {} 字符",
                skillName, field, max, max);
        return value.substring(0, max);
    }

    private static String trimToEmpty(String value) {
        return value == null ? "" : value.trim();
    }
}
