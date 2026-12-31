package uct8086.ai.skills.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import uct8086.ai.core.config.HarnessProperties;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import uct8086.ai.skills.model.Skill;
import uct8086.ai.skills.support.SkillTestFixtures;

class SkillPromptBuilderTest {

    private HarnessProperties properties;
    private SkillPromptBuilder builder;

    @BeforeEach
    void setUp() {
        properties = new HarnessProperties();
        builder = new SkillPromptBuilder(properties);
    }

    @Test
    void catalogPromptContainsDirectoryFieldsButNeverFullContent() {
        Skill skill = SkillTestFixtures.systemSkill(
                "ppt-generator",
                "制作汇报材料、融资路演、季度总结与演示文稿",
                "当用户要求制作汇报材料、融资路演、季度总结或演示文稿时使用",
                "用户只是询问数据口径、计算公式或纯文本改写时不要使用",
                "办公", "演示文稿",
                "UNIQUE_FULL_SKILL_CONTENT_SHOULD_NOT_APPEAR");

        String prompt = builder.buildCatalogPrompt(List.of(skill));

        assertThat(prompt)
                .contains("## Skills")
                .contains("分类：办公 / 子类：演示文稿")
                .contains("ppt-generator")
                .contains("系统技能")
                .contains("当用户要求制作汇报材料、融资路演、季度总结或演示文稿时使用")
                .contains("用户只是询问数据口径、计算公式或纯文本改写时不要使用")
                .contains("skill_load(name)")
                .contains("skill_search(query, topK?, category?)")
                .doesNotContain("UNIQUE_FULL_SKILL_CONTENT_SHOULD_NOT_APPEAR");
    }

    @Test
    void catalogPromptShowsUserSourceAndUnspecifiedWhenNotToUse() {
        Skill skill = SkillTestFixtures.userSkill(
                "weekly-report", "写周报", "当用户要求生成周报时使用", null,
                "办公", "文档", "FULL_CONTENT_SECRET");

        String prompt = builder.buildCatalogPrompt(List.of(skill));

        assertThat(prompt)
                .contains("用户技能")
                .contains("不适用于: 未指定")
                .doesNotContain("FULL_CONTENT_SECRET");
    }

    @Test
    void toolsDisabledOmitsToolInstructions() {
        properties.getSkills().setToolsEnabled(false);
        Skill skill = SkillTestFixtures.simple("ppt", "当用户要求制作演示文稿时使用", "办公", "演示文稿");

        String prompt = builder.buildCatalogPrompt(List.of(skill));

        assertThat(prompt)
                .contains("技能工具未启用")
                .doesNotContain("skill_load(name)")
                .doesNotContain("skill_search(query");
    }

    @Test
    void routedPromptShowsSelectedSkillsAndCatalogOverviewOnly() {
        Skill selected = SkillTestFixtures.simple("ppt-generator", "当用户要求制作演示文稿时使用", "办公", "演示文稿");
        Skill otherOffice = SkillTestFixtures.simple("doc-writer", "当用户要求写文档时使用", "办公", "文档");
        Skill otherDev = SkillTestFixtures.simple("sql-helper", "当用户要求写 SQL 时使用", "研发", "数据库");

        String prompt = builder.buildRoutedPrompt(List.of(selected, otherOffice, otherDev), List.of(selected));

        assertThat(prompt)
                .contains("以下为根据当前问题召回的候选技能")
                .contains("ppt-generator")
                .contains("当用户要求制作演示文稿时使用")
                .contains("全部技能分类概览")
                .contains("- 办公: 文档(1), 演示文稿(1)")
                .contains("- 研发: 数据库(1)")
                .doesNotContain("doc-writer")
                .doesNotContain("sql-helper")
                .doesNotContain("FULL_CONTENT_SECRET");
    }

    @Test
    void routedPromptWithNoCandidatesStillGivesOverviewAndSearchHint() {
        Skill a = SkillTestFixtures.simple("ppt-generator", "当用户要求制作演示文稿时使用", "办公", "演示文稿");

        String prompt = builder.buildRoutedPrompt(List.of(a), List.of());

        assertThat(prompt)
                .contains("当前问题未召回明确匹配的技能")
                .contains("skill_search")
                .contains("全部技能分类概览")
                .doesNotContain("FULL_CONTENT_SECRET");
    }

    @Test
    void enforcesMaxSkillsInPromptWithTruncationNote() {
        properties.getSkills().setMaxSkillsInPrompt(2);
        List<Skill> skills = new ArrayList<>();
        for (int i = 1; i <= 5; i++) {
            skills.add(SkillTestFixtures.simple("skill-" + i,
                    "当用户要求处理第 " + i + " 类任务时使用", "办公", "通用"));
        }

        String prompt = builder.buildCatalogPrompt(skills);

        assertThat(prompt)
                .contains("skill-1")
                .contains("skill-2")
                .doesNotContain("skill-3")
                .doesNotContain("skill-4")
                .doesNotContain("skill-5")
                .contains("展示 2 / 5 个技能");
    }

    @Test
    void enforcesHardMaxIndexCharsBudget() {
        properties.getSkills().setMaxIndexChars(260);
        properties.getSkills().setMaxSkillsInPrompt(50);
        List<Skill> skills = new ArrayList<>();
        for (int i = 1; i <= 20; i++) {
            skills.add(SkillTestFixtures.systemSkill("very-long-skill-name-" + i,
                    "触发场景描述".repeat(20),
                    "当用户要求处理一个非常具体的任务场景时使用，包含很多细节" + i,
                    "当用户只是普通闲聊时不要使用，包含很多排除细节",
                    "办公", "通用", "FULL_CONTENT_SECRET_" + i));
        }

        String prompt = builder.buildCatalogPrompt(skills);

        assertThat(prompt.length()).isLessThanOrEqualTo(260);
        assertThat(prompt).doesNotContain("FULL_CONTENT_SECRET");
    }

    @Test
    void returnsEmptyWhenBudgetNonPositiveOrInputEmpty() {
        properties.getSkills().setMaxIndexChars(0);
        Skill skill = SkillTestFixtures.simple("ppt", "当用户要求制作演示文稿时使用", "办公", "演示文稿");
        assertThat(builder.buildCatalogPrompt(List.of(skill))).isEmpty();

        properties.getSkills().setMaxIndexChars(4000);
        assertThat(builder.buildCatalogPrompt(List.of())).isEmpty();
        assertThat(builder.buildRoutedPrompt(List.of(), List.of())).isEmpty();
    }
}
