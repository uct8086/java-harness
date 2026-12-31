package uct8086.ai.skills.retrieval;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import uct8086.ai.skills.model.Skill;

/**
 * Skill Tree: groups skills as {@code category -> subcategory -> skills}
 * (sorted deterministically) for prompt rendering and category-aware retrieval.
 */
public final class SkillTree {

    public record CategoryNode(String category, List<SubcategoryNode> subcategories, int skillCount) {
    }

    public record SubcategoryNode(String subcategory, List<Skill> skills) {
    }

    private final List<CategoryNode> categories;
    private final int totalSkills;

    private SkillTree(List<CategoryNode> categories, int totalSkills) {
        this.categories = categories;
        this.totalSkills = totalSkills;
    }

    public static SkillTree build(List<Skill> skills) {
        Map<String, Map<String, List<Skill>>> grouped = new TreeMap<>();
        if (skills != null) {
            for (Skill skill : skills) {
                if (skill == null) {
                    continue;
                }
                grouped.computeIfAbsent(skill.category(), k -> new TreeMap<>())
                        .computeIfAbsent(skill.subcategory(), k -> new ArrayList<>())
                        .add(skill);
            }
        }
        List<CategoryNode> categories = new ArrayList<>();
        int total = 0;
        for (Map.Entry<String, Map<String, List<Skill>>> categoryEntry : grouped.entrySet()) {
            List<SubcategoryNode> subcategories = new ArrayList<>();
            int categoryCount = 0;
            for (Map.Entry<String, List<Skill>> subEntry : categoryEntry.getValue().entrySet()) {
                List<Skill> sorted = subEntry.getValue().stream()
                        .sorted(Comparator.comparing(Skill::name))
                        .toList();
                subcategories.add(new SubcategoryNode(subEntry.getKey(), sorted));
                categoryCount += sorted.size();
            }
            categories.add(new CategoryNode(categoryEntry.getKey(),
                    List.copyOf(subcategories), categoryCount));
            total += categoryCount;
        }
        return new SkillTree(List.copyOf(categories), total);
    }

    public List<CategoryNode> categories() {
        return categories;
    }

    public int totalSkills() {
        return totalSkills;
    }

    public List<String> categoryNames() {
        return categories.stream().map(CategoryNode::category).toList();
    }
}
