package uct8086.ai.skills.retrieval;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.embedding.EmbeddingModel;
import uct8086.ai.core.config.HarnessProperties;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import uct8086.ai.skills.model.Skill;
import uct8086.ai.skills.support.SkillTestFixtures;

class SkillRetrieverTest {

    private HarnessProperties properties;
    private SkillRetriever retriever;

    @BeforeEach
    void setUp() {
        properties = new HarnessProperties();
        retriever = new SkillRetriever(properties);
    }

    private Skill pptSkill() {
        return SkillTestFixtures.userSkill(
                "ppt-generator",
                "制作汇报材料、融资路演、季度总结与演示文稿",
                "当用户要求制作汇报材料、融资路演、季度总结或演示文稿时使用",
                "用户只是询问数据口径、计算公式或纯文本改写时不要使用",
                "办公", "演示文稿", "FULL_CONTENT_PPT",
                Map.of("tags", "ppt, 汇报, 路演"));
    }

    private Skill sqlSkill() {
        return SkillTestFixtures.userSkill(
                "sql-helper",
                "编写与优化 SQL 查询",
                "当用户需要编写 SQL 查询、排查数据口径或优化数据库查询时使用",
                "当用户要求制作演示文稿或写文案时不要使用",
                "研发", "数据库", "FULL_CONTENT_SQL",
                Map.of("tags", "sql, mysql, 数据库"));
    }

    @Test
    void keywordRecallRanksTriggerAndNameMatchesFirstAndHonorsTopK() {
        Skill ppt = pptSkill();
        Skill sql = sqlSkill();

        List<Skill> results = retriever.retrieve(List.of(ppt, sql), "帮我制作一份季度总结PPT", 10);

        assertThat(results).isNotEmpty();
        assertThat(results.get(0).name()).isEqualTo("ppt-generator");
        assertThat(retriever.retrieve(List.of(ppt, sql), "帮我制作一份季度总结PPT", 1))
                .extracting(Skill::name)
                .containsExactly("ppt-generator");
        assertThat(retriever.retrieve(List.of(ppt, sql), "写一条 MySQL 查询 SQL", 1))
                .extracting(Skill::name)
                .containsExactly("sql-helper");
    }

    @Test
    void whenNotToUseIsNotUsedAsPositiveRecallSignal() {
        Skill onlyNegativeMatch = SkillTestFixtures.userSkill(
                "data-report",
                "业务数据分析与报表",
                "当用户需要分析业务数据指标时使用",
                "不用于制作PPT、演示文稿或汇报材料",
                "通用", "数据", "FULL_CONTENT_DATA");
        Skill ppt = pptSkill();

        List<Skill> results = retriever.retrieve(List.of(onlyNegativeMatch, ppt),
                "帮我制作PPT演示文稿", 10);

        assertThat(results).extracting(Skill::name)
                .containsExactly("ppt-generator")
                .doesNotContain("data-report");
    }

    @Test
    void categoryFilterMatchesCategorySubcategoryOrSlashPair() {
        Skill ppt = pptSkill();
        Skill sql = sqlSkill();
        List<Skill> all = List.of(ppt, sql);

        assertThat(retriever.retrieve(all, "制作演示文稿 SQL 查询", 10, "办公"))
                .extracting(Skill::name).containsExactly("ppt-generator");
        assertThat(retriever.retrieve(all, "制作演示文稿 SQL 查询", 10, "数据库"))
                .extracting(Skill::name).containsExactly("sql-helper");
        assertThat(retriever.retrieve(all, "制作演示文稿 SQL 查询", 10, "办公/演示文稿"))
                .extracting(Skill::name).containsExactly("ppt-generator");
        assertThat(retriever.retrieve(all, "制作演示文稿 SQL 查询", 10, "研发/演示文稿"))
                .isEmpty();
        assertThat(retriever.retrieve(all, "制作演示文稿 SQL 查询", 10, "不存在分类"))
                .isEmpty();
    }

    @Test
    void blankQueryReturnsCatalogOrderLimitedByTopK() {
        Skill ppt = pptSkill();
        Skill sql = sqlSkill();

        List<Skill> results = retriever.retrieve(List.of(ppt, sql), "   ", 10);

        assertThat(results).extracting(Skill::name).containsExactly("ppt-generator", "sql-helper");
        assertThat(retriever.retrieve(List.of(ppt, sql), null, 1))
                .extracting(Skill::name).containsExactly("ppt-generator");
    }

    @Test
    void embeddingFailureDegradesToKeywordOnlyWithoutBlocking() {
        Skill ppt = pptSkill();
        Skill sql = sqlSkill();
        EmbeddingModel embeddingModel = mock(EmbeddingModel.class);
        when(embeddingModel.embed(anyString())).thenThrow(new RuntimeException("ollama down"));
        retriever.setEmbeddingModel(embeddingModel);

        List<Skill> results = retriever.retrieve(List.of(sql, ppt), "帮我制作一份季度总结PPT", 10);

        assertThat(results).extracting(Skill::name).contains("ppt-generator");
        assertThat(results.get(0).name()).isEqualTo("ppt-generator");
    }

    @Test
    void embeddingSimilarityCanRecallWhenKeywordsDoNotMatch() {
        Skill skillA = SkillTestFixtures.userSkill(
                "skill-a", "完全不相关描述 A", "当用户需要 A 场景时使用", null,
                "通用", "未分类", "body A");
        Skill skillB = SkillTestFixtures.userSkill(
                "skill-b", "完全不相关描述 B", "当用户需要 B 场景时使用", null,
                "通用", "未分类", "body B");
        EmbeddingModel embeddingModel = mock(EmbeddingModel.class);
        when(embeddingModel.embed(anyString())).thenAnswer(invocation -> {
            String text = invocation.getArgument(0);
            if ("zzz".equals(text)) {
                return new float[]{1f, 0f};
            }
            if (text != null && text.contains("skill-b")) {
                return new float[]{1f, 0f};
            }
            return new float[]{0f, 1f};
        });
        retriever.setEmbeddingModel(embeddingModel);

        List<Skill> results = retriever.retrieve(List.of(skillA, skillB), "zzz", 10);

        assertThat(results).extracting(Skill::name).containsExactly("skill-b");
    }

    @Test
    void embeddingDisabledSkipsEmbeddingModelEntirely() {
        properties.getSkills().setEmbeddingEnabled(false);
        EmbeddingModel embeddingModel = mock(EmbeddingModel.class);
        retriever.setEmbeddingModel(embeddingModel);
        Skill ppt = pptSkill();

        List<Skill> results = retriever.retrieve(List.of(ppt), "制作演示文稿", 5);

        assertThat(results).extracting(Skill::name).containsExactly("ppt-generator");
        verifyNoInteractions(embeddingModel);
    }

    @Test
    void tokenizationHandlesEnglishWordsAndChineseBigrams() {
        assertThat(SkillRetriever.tokenize("制作PPT演示文稿"))
                .contains("ppt", "制作", "演示", "示文", "文稿");
        assertThat(SkillRetriever.tokenize("MySQL 查询")).contains("mysql", "查询");
    }

    @Test
    void cosineHandlesEdgeCases() {
        assertThat(SkillRetriever.cosine(new float[]{1f, 0f}, new float[]{1f, 0f})).isEqualTo(1.0);
        assertThat(SkillRetriever.cosine(new float[]{1f, 0f}, new float[]{0f, 1f})).isEqualTo(0.0);
        assertThat(SkillRetriever.cosine(new float[]{0f, 0f}, new float[]{1f, 0f})).isEqualTo(0.0);
        assertThat(SkillRetriever.cosine(new float[]{1f}, new float[]{1f, 0f})).isEqualTo(0.0);
        assertThat(SkillRetriever.cosine(null, new float[]{1f})).isEqualTo(0.0);
    }
}
