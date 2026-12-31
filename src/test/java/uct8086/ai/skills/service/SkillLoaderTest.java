package uct8086.ai.skills.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import uct8086.ai.skills.model.Skill;

class SkillLoaderTest {

    private final SkillLoader loader = new SkillLoader();

    @Test
    void parsesLegacyFrontmatterAndFallsBackWhenToUseToDescription() throws Exception {
        String md = """
                ---
                name: old-skill
                description: 负责整理会议纪要
                author: tester
                ---
                # Body
                Do the thing.
                """;

        Skill skill = loader.parse("file.md", md, Path.of("x.md"));

        assertThat(skill.name()).isEqualTo("old-skill");
        assertThat(skill.description()).isEqualTo("负责整理会议纪要");
        assertThat(skill.content()).isEqualTo("# Body\nDo the thing.");
        assertThat(skill.metadata()).containsEntry("author", "tester");
        assertThat(skill.whenToUse()).isEqualTo("负责整理会议纪要");
        assertThat(skill.whenNotToUse()).isNull();
        assertThat(skill.category()).isEqualTo("未分类");
        assertThat(skill.subcategory()).isEqualTo("未分类");
        assertThat(skill.isSystemSkill()).isTrue();
    }

    @Test
    void parsesNewFrontmatterFieldsAndSplitsCategorySlash() throws Exception {
        String md = """
                ---
                name: ppt-generator
                description: 制作汇报材料、融资路演、季度总结与演示文稿
                when_to_use: 当用户要求制作汇报材料、融资路演、季度总结或演示文稿时使用
                when_not_to_use: 用户只是询问数据口径、计算公式或纯文本改写时不要使用
                category: 办公/演示文稿
                tags: [ppt, 汇报, 路演]
                ---
                # PPT 指南
                Step 1.
                """;

        Skill skill = loader.parse("ppt.md", md, Path.of("ppt.md"));

        assertThat(skill.name()).isEqualTo("ppt-generator");
        assertThat(skill.whenToUse()).contains("当用户要求制作汇报材料");
        assertThat(skill.whenNotToUse()).contains("纯文本改写时不要使用");
        assertThat(skill.category()).isEqualTo("办公");
        assertThat(skill.subcategory()).isEqualTo("演示文稿");
        assertThat(skill.metadata()).containsEntry("tags", "ppt, 汇报, 路演");
        assertThat(skill.metadata()).containsKey("when_to_use");
        assertThat(skill.content()).isEqualTo("# PPT 指南\nStep 1.");
    }

    @Test
    void parsesAliasesWhenToUseCamelCaseAndTriggersListAndWhenNotToUse() throws Exception {
        String camel = """
                ---
                name: camel-skill
                description: 描述
                whenToUse: 当用户需要 camel 场景时使用
                whenNotToUse: 当用户只需要普通文本时不要使用
                category: 研发
                sub_category: 后端
                ---
                body
                """;
        Skill camelSkill = loader.parse("camel.md", camel, Path.of("camel.md"));
        assertThat(camelSkill.whenToUse()).isEqualTo("当用户需要 camel 场景时使用");
        assertThat(camelSkill.whenNotToUse()).isEqualTo("当用户只需要普通文本时不要使用");
        assertThat(camelSkill.category()).isEqualTo("研发");
        assertThat(camelSkill.subcategory()).isEqualTo("后端");

        String triggers = """
                ---
                name: triggers-skill
                description: 描述
                triggers:
                  - 制作汇报材料
                  - 融资路演
                ---
                body
                """;
        Skill triggersSkill = loader.parse("triggers.md", triggers, Path.of("triggers.md"));
        assertThat(triggersSkill.whenToUse()).isEqualTo("制作汇报材料, 融资路演");
        assertThat(triggersSkill.category()).isEqualTo("未分类");
        assertThat(triggersSkill.subcategory()).isEqualTo("未分类");
    }

    @Test
    void trimQuotesAndSupportsSubCategoryAliasWithoutCategory() throws Exception {
        String md = """
                ---
                name: "quoted-skill"
                description: '带引号的描述'
                when_to_use: "当用户要求生成周报时使用"
                subcategory: 文档
                ---
                body
                """;
        Skill skill = loader.parse("q.md", md, Path.of("q.md"));
        assertThat(skill.name()).isEqualTo("quoted-skill");
        assertThat(skill.description()).isEqualTo("带引号的描述");
        assertThat(skill.whenToUse()).isEqualTo("当用户要求生成周报时使用");
        assertThat(skill.category()).isEqualTo("未分类");
        assertThat(skill.subcategory()).isEqualTo("文档");
    }

    @Test
    void loadFromDirectoryLoadsLegacyMarkdownFiles(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("legacy.md"), """
                ---
                name: legacy
                description: 旧格式技能
                ---
                旧正文
                """);
        Files.writeString(dir.resolve("ignored.txt"), "not a skill");

        Map<String, Skill> loaded = loader.loadFromDirectory(dir);

        assertThat(loaded).containsOnlyKeys("legacy");
        assertThat(loaded.get("legacy").whenToUse()).isEqualTo("旧格式技能");
        assertThat(loaded.get("legacy").content()).isEqualTo("旧正文");
    }
}
