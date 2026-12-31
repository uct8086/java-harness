package uct8086.ai.skills.service;

import org.springframework.stereotype.Component;
import uct8086.ai.core.config.HarnessProperties;

import java.util.List;
import uct8086.ai.skills.model.Skill;
import uct8086.ai.skills.retrieval.SkillTree;

/**
 * Builds the budget-bounded skill directory injected into the system prompt.
 *
 * <p>The prompt never contains full skill contents: only name, trigger scenario
 * ({@code whenToUse}), exclusion boundary ({@code whenNotToUse}), category/subcategory
 * tree information and source. Full content is loaded on demand via {@code skill_load}.
 * Output is capped by {@code uct8086.ai.skills.max-skills-in-prompt} and
 * {@code uct8086.ai.skills.max-index-chars}.
 */
@Component
public class SkillPromptBuilder {

    private static final int MAX_FIELD_CHARS = 240;

    private final HarnessProperties properties;

    public SkillPromptBuilder(HarnessProperties properties) {
        this.properties = properties;
    }

    /** Full Skill Tree directory for all skills (small-catalog mode). */
    public String buildCatalogPrompt(List<Skill> catalogSkills) {
        return buildTreePrompt(catalogSkills, null);
    }

    /**
     * Tree-grouped directory prompt. When {@code allSkillsForOverview} contains more
     * skills than {@code skills}, a compact category/subcategory overview is appended
     * when the budget allows.
     */
    public String buildTreePrompt(List<Skill> skills, List<Skill> allSkillsForOverview) {
        HarnessProperties.Skills cfg = properties.getSkills();
        int maxChars = cfg.getMaxIndexChars();
        if (maxChars <= 0 || skills == null || skills.isEmpty()) {
            return "";
        }
        int maxSkills = Math.max(1, cfg.getMaxSkillsInPrompt());
        boolean toolsEnabled = cfg.isToolsEnabled();
        StringBuilder sb = new StringBuilder();
        appendHeader(sb, toolsEnabled, false);
        int shown = appendTreeEntries(sb, skills, maxChars, maxSkills);
        if (allSkillsForOverview != null && allSkillsForOverview.size() > skills.size()) {
            appendOverviewIfFits(sb, allSkillsForOverview, maxChars);
        }
        appendTruncationNote(sb, shown, skills.size(), toolsEnabled, maxChars);
        return cap(sb.toString(), maxChars);
    }

    /**
     * Candidate-skill prompt after retrieve (+ optional rerank). Selected skills are
     * tree-grouped; the rest of the catalog is summarized as a category overview.
     */
    public String buildRoutedPrompt(List<Skill> allSkills, List<Skill> selectedSkills) {
        HarnessProperties.Skills cfg = properties.getSkills();
        int maxChars = cfg.getMaxIndexChars();
        if (maxChars <= 0 || allSkills == null || allSkills.isEmpty()) {
            return "";
        }
        int maxSkills = Math.max(1, cfg.getMaxSkillsInPrompt());
        boolean toolsEnabled = cfg.isToolsEnabled();
        List<Skill> selected = selectedSkills == null ? List.of() : selectedSkills;
        StringBuilder sb = new StringBuilder();
        appendHeader(sb, toolsEnabled, true);
        int shown = appendTreeEntries(sb, selected, maxChars, maxSkills);
        if (selected.isEmpty()) {
            appendNote(sb, toolsEnabled
                    ? "当前问题未召回明确匹配的技能，请使用 skill_search 检索技能目录。"
                    : "当前问题未召回明确匹配的技能。", maxChars);
        }
        appendOverviewIfFits(sb, allSkills, maxChars);
        appendTruncationNote(sb, shown, selected.size(), toolsEnabled, maxChars);
        return cap(sb.toString(), maxChars);
    }

    private static void appendHeader(StringBuilder sb, boolean toolsEnabled, boolean routed) {
        sb.append("## Skills（技能目录）\n");
        sb.append("技能区只包含技能目录信息（名称、触发场景、不适用边界、分类），不包含技能全文。\n");
        if (toolsEnabled) {
            sb.append("当某个技能匹配当前任务时，先调用 skill_load(name) 读取该技能完整内容；"
                    + "不确定或需要更多候选时，调用 skill_search(query, topK?, category?) 检索技能目录。\n");
        } else {
            sb.append("技能工具未启用，本区仅提供目录参考，不包含技能全文。\n");
        }
        if (routed) {
            sb.append("以下为根据当前问题召回的候选技能（按 Skill Tree 分类展示）：\n");
        }
    }

    private int appendTreeEntries(StringBuilder sb, List<Skill> skills, int maxChars, int maxSkills) {
        if (skills == null || skills.isEmpty()) {
            return 0;
        }
        SkillTree tree = SkillTree.build(skills);
        int shown = 0;
        boolean stopped = false;
        for (SkillTree.CategoryNode category : tree.categories()) {
            for (SkillTree.SubcategoryNode subcategory : category.subcategories()) {
                boolean headerAdded = false;
                for (Skill skill : subcategory.skills()) {
                    if (shown >= maxSkills) {
                        stopped = true;
                        break;
                    }
                    StringBuilder block = new StringBuilder();
                    if (!headerAdded) {
                        block.append("\n### 分类：").append(category.category())
                                .append(" / 子类：").append(subcategory.subcategory()).append("\n");
                    }
                    block.append(formatEntry(skill));
                    if (sb.length() + block.length() > maxChars) {
                        stopped = true;
                        break;
                    }
                    sb.append(block);
                    headerAdded = true;
                    shown++;
                }
                if (stopped) {
                    break;
                }
            }
            if (stopped) {
                break;
            }
        }
        return shown;
    }

    private static String formatEntry(Skill skill) {
        StringBuilder sb = new StringBuilder();
        sb.append("- **").append(skill.name()).append("** (").append(sourceLabel(skill)).append(")\n");
        sb.append("  - 触发场景: ").append(truncate(skill.whenToUse(), MAX_FIELD_CHARS)).append("\n");
        sb.append("  - 不适用于: ")
                .append(skill.whenNotToUse() == null ? "未指定" : truncate(skill.whenNotToUse(), MAX_FIELD_CHARS))
                .append("\n");
        return sb.toString();
    }

    private static String sourceLabel(Skill skill) {
        return skill.sourcePath() != null ? "系统技能" : "用户技能";
    }

    private static void appendOverviewIfFits(StringBuilder sb, List<Skill> allSkills, int maxChars) {
        if (allSkills == null || allSkills.isEmpty()) {
            return;
        }
        SkillTree tree = SkillTree.build(allSkills);
        StringBuilder overview = new StringBuilder();
        overview.append("\n### 全部技能分类概览\n");
        for (SkillTree.CategoryNode category : tree.categories()) {
            overview.append("- ").append(category.category()).append(": ");
            boolean first = true;
            for (SkillTree.SubcategoryNode subcategory : category.subcategories()) {
                if (!first) {
                    overview.append(", ");
                }
                overview.append(subcategory.subcategory())
                        .append("(").append(subcategory.skills().size()).append(")");
                first = false;
            }
            overview.append("\n");
        }
        int remaining = maxChars - sb.length();
        if (remaining <= 0) {
            return;
        }
        if (overview.length() > remaining) {
            sb.append(overview.substring(0, remaining));
        } else {
            sb.append(overview);
        }
    }

    private static void appendTruncationNote(StringBuilder sb, int shown, int requested,
                                             boolean toolsEnabled, int maxChars) {
        if (requested <= shown) {
            return;
        }
        String note = "\n（目录已按预算截断：展示 " + shown + " / " + requested + " 个技能"
                + (toolsEnabled ? "，可用 skill_search 查看更多" : "") + "）\n";
        appendNote(sb, note, maxChars);
    }

    private static void appendNote(StringBuilder sb, String note, int maxChars) {
        int remaining = maxChars - sb.length();
        if (remaining <= 0) {
            return;
        }
        if (note.length() > remaining) {
            sb.append(note, 0, remaining);
        } else {
            sb.append(note);
        }
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return "";
        }
        String trimmed = value.trim();
        return trimmed.length() <= max ? trimmed : trimmed.substring(0, max) + "…";
    }

    private static String cap(String text, int maxChars) {
        return text.length() <= maxChars ? text : text.substring(0, maxChars);
    }
}
