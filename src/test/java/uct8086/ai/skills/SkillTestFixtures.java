package uct8086.ai.skills;

import java.nio.file.Path;
import java.util.Map;

final class SkillTestFixtures {

    private SkillTestFixtures() {
    }

    static Skill userSkill(String name, String description, String whenToUse, String whenNotToUse,
                           String category, String subcategory, String content) {
        return new Skill(name, description, content, null, Map.of(),
                whenToUse, whenNotToUse, category, subcategory);
    }

    static Skill userSkill(String name, String description, String whenToUse, String whenNotToUse,
                           String category, String subcategory, String content,
                           Map<String, String> metadata) {
        return new Skill(name, description, content, null, metadata,
                whenToUse, whenNotToUse, category, subcategory);
    }

    static Skill systemSkill(String name, String description, String whenToUse, String whenNotToUse,
                             String category, String subcategory, String content) {
        return new Skill(name, description, content, Path.of("/skills/" + name + ".md"), Map.of(),
                whenToUse, whenNotToUse, category, subcategory);
    }

    static Skill simple(String name, String whenToUse, String category, String subcategory) {
        return userSkill(name, whenToUse, whenToUse, null, category, subcategory,
                "FULL_CONTENT_SECRET_" + name);
    }
}
