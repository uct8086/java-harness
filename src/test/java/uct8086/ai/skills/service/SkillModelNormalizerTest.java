package uct8086.ai.skills.service;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import uct8086.ai.skills.model.Skill;

class SkillModelNormalizerTest {

    @Test
    void legacyConstructorsRemainCompatible() {
        Skill fourArg = new Skill("legacy4", "负责整理文档", "# body", Path.of("legacy4.md"));
        assertThat(fourArg.metadata()).isEmpty();
        assertThat(fourArg.whenToUse()).isEqualTo("负责整理文档");
        assertThat(fourArg.whenNotToUse()).isNull();
        assertThat(fourArg.category()).isEqualTo("未分类");
        assertThat(fourArg.subcategory()).isEqualTo("未分类");

        Skill fiveArg = new Skill("legacy5", "描述", "body", null, Map.of("k", "v"));
        assertThat(fiveArg.metadata()).containsEntry("k", "v");
        assertThat(fiveArg.whenToUse()).isEqualTo("描述");
        assertThat(fiveArg.isSystemSkill()).isFalse();
    }

    @Test
    void splitCategoryHandlesSlashFullWidthSlashAndDefaults() {
        assertThat(Skill.splitCategory("办公/演示文稿", null)).containsExactly("办公", "演示文稿");
        assertThat(Skill.splitCategory("研发／后端", "")).containsExactly("研发", "后端");
        assertThat(Skill.splitCategory("  ", null)).containsExactly("未分类", "未分类");
        assertThat(Skill.splitCategory("办公", "  ")).containsExactly("办公", "未分类");
        assertThat(Skill.splitCategory("办公/演示文稿", "自定义")).containsExactly("办公", "自定义");
    }

    @Test
    void normalizeTrimsFallsBackAndSplitsCategory() {
        Skill raw = new Skill(
                "  ppt-generator  ",
                "  当用户要求制作汇报材料时使用  ",
                " body ",
                null,
                Map.of("tags", "ppt"),
                "   ",
                "   纯数据计算时不要使用   ",
                " 办公 / 演示文稿 ",
                null);

        Skill normalized = SkillNormalizer.normalize(raw);

        assertThat(normalized.name()).isEqualTo("ppt-generator");
        assertThat(normalized.description()).isEqualTo("当用户要求制作汇报材料时使用");
        assertThat(normalized.whenToUse()).isEqualTo("当用户要求制作汇报材料时使用");
        assertThat(normalized.whenNotToUse()).isEqualTo("纯数据计算时不要使用");
        assertThat(normalized.category()).isEqualTo("办公");
        assertThat(normalized.subcategory()).isEqualTo("演示文稿");
        assertThat(normalized.content()).isEqualTo(" body ");
        assertThat(normalized.metadata()).containsEntry("tags", "ppt");
    }

    @Test
    void normalizeRejectsBlankAndOverlongName() {
        assertThatThrownBy(() -> SkillNormalizer.normalize(
                new Skill("   ", "desc", "body", null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("name");
        assertThatThrownBy(() -> SkillNormalizer.normalize(
                new Skill("x".repeat(129), "desc", "body", null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("128");
        assertThatThrownBy(() -> SkillNormalizer.normalize(null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void normalizeTruncatesOverlongOptionalFieldsWithoutThrowing() {
        Skill raw = new Skill(
                "long-fields",
                "d".repeat(600),
                "body",
                null,
                Map.of(),
                "w".repeat(2500),
                "n".repeat(2500),
                "c".repeat(200),
                "s".repeat(200));

        Skill normalized = SkillNormalizer.normalize(raw);

        assertThat(normalized.description()).hasSize(SkillNormalizer.MAX_DESCRIPTION_CHARS);
        assertThat(normalized.whenToUse()).hasSize(SkillNormalizer.MAX_WHEN_TO_USE_CHARS);
        assertThat(normalized.whenNotToUse()).hasSize(SkillNormalizer.MAX_WHEN_NOT_TO_USE_CHARS);
        assertThat(normalized.category()).hasSize(SkillNormalizer.MAX_CATEGORY_CHARS);
        assertThat(normalized.subcategory()).hasSize(SkillNormalizer.MAX_SUBCATEGORY_CHARS);
    }

    @Test
    void normalizeBlankWhenNotToUseBecomesNullAndBlankWhenToUseUsesDescription() {
        Skill normalized = SkillNormalizer.normalize(new Skill(
                "fallback", "当用户要求写周报时使用", "body", null, Map.of(),
                "  ", "  ", null, null));

        assertThat(normalized.whenToUse()).isEqualTo("当用户要求写周报时使用");
        assertThat(normalized.whenNotToUse()).isNull();
        assertThat(normalized.category()).isEqualTo("未分类");
    }

    @Test
    void genericDescriptionHeuristicDifferentiatesGoodAndBadExamples() {
        assertThat(SkillNormalizer.isGenericDescription("负责生成 PPT")).isTrue();
        assertThat(SkillNormalizer.isGenericDescription("工具")).isTrue();
        assertThat(SkillNormalizer.isGenericDescription("general assistant")).isTrue();
        assertThat(SkillNormalizer.isGenericDescription("")).isTrue();
        assertThat(SkillNormalizer.isGenericDescription(
                "当用户要求制作汇报材料、融资路演、季度总结或演示文稿时使用")).isFalse();
    }
}
