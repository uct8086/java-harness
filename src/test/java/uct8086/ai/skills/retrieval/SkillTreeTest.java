package uct8086.ai.skills.retrieval;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import uct8086.ai.skills.model.Skill;
import uct8086.ai.skills.support.SkillTestFixtures;

class SkillTreeTest {

    @Test
    void groupsByCategoryThenSubcategorySortedWithCounts() {
        Skill officeB = SkillTestFixtures.simple("b-slides", "当用户要制作演示文稿时使用", "办公", "演示文稿");
        Skill officeA = SkillTestFixtures.simple("a-slides", "当用户要制作汇报材料时使用", "办公", "演示文稿");
        Skill docs = SkillTestFixtures.simple("doc-writer", "当用户要写文档时使用", "办公", "文档");
        Skill backend = SkillTestFixtures.simple("java-helper", "当用户要写 Java 代码时使用", "研发", "后端");
        Skill uncategorized = SkillTestFixtures.userSkill("misc", "杂项", "杂项", null, null, null, "body");

        SkillTree tree = SkillTree.build(List.of(officeB, officeA, docs, backend, uncategorized));

        assertThat(tree.totalSkills()).isEqualTo(5);
        assertThat(tree.categories()).hasSize(3);
        assertThat(tree.categoryNames()).containsExactly("办公", "未分类", "研发");

        SkillTree.CategoryNode office = tree.categories().get(0);
        assertThat(office.category()).isEqualTo("办公");
        assertThat(office.skillCount()).isEqualTo(3);
        assertThat(office.subcategories()).hasSize(2);
        assertThat(office.subcategories().get(0).subcategory()).isEqualTo("文档");
        assertThat(office.subcategories().get(0).skills()).extracting(Skill::name)
                .containsExactly("doc-writer");
        assertThat(office.subcategories().get(1).subcategory()).isEqualTo("演示文稿");
        assertThat(office.subcategories().get(1).skills()).extracting(Skill::name)
                .containsExactly("a-slides", "b-slides");

        SkillTree.CategoryNode uncategorizedNode = tree.categories().get(1);
        assertThat(uncategorizedNode.category()).isEqualTo("未分类");
        assertThat(uncategorizedNode.subcategories().get(0).subcategory()).isEqualTo("未分类");
    }

    @Test
    void handlesEmptyNullAndNullElements() {
        assertThat(SkillTree.build(null).totalSkills()).isZero();
        assertThat(SkillTree.build(List.of()).categories()).isEmpty();
        assertThat(SkillTree.build(Arrays.asList(null, null)).totalSkills()).isZero();
    }
}
