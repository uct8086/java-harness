package uct8086.ai.skills.retrieval;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import uct8086.ai.core.config.HarnessProperties;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import uct8086.ai.skills.model.Skill;
import uct8086.ai.skills.model.SkillRoutingResult;
import uct8086.ai.skills.service.SkillPromptBuilder;
import uct8086.ai.skills.service.SkillRegistry;
import uct8086.ai.skills.support.SkillTestFixtures;

class SkillRouterTest {

    private SkillRegistry skillRegistry;
    private SkillRetriever retriever;
    private SkillReranker reranker;
    private HarnessProperties properties;
    private SkillRouter router;

    @BeforeEach
    void setUp() {
        skillRegistry = mock(SkillRegistry.class);
        retriever = mock(SkillRetriever.class);
        reranker = mock(SkillReranker.class);
        properties = new HarnessProperties();
        router = new SkillRouter(skillRegistry, retriever, reranker,
                new SkillPromptBuilder(properties), properties);
    }

    private List<Skill> catalog(int count) {
        List<Skill> skills = new ArrayList<>();
        for (int i = 1; i <= count; i++) {
            skills.add(SkillTestFixtures.simple("skill-" + i,
                    "当用户要求处理第 " + i + " 类任务时使用", "办公", "子类-" + (i % 3)));
        }
        return skills;
    }

    @Test
    void disabledReturnsEmptyWithoutTouchingRegistry() {
        properties.getSkills().setEnabled(false);

        SkillRoutingResult result = router.route(7L, "问题");

        assertThat(result.mode()).isEqualTo(SkillRouter.MODE_DISABLED);
        assertThat(result.promptText()).isEmpty();
        assertThat(result.selectedSkills()).isEmpty();
        verifyNoInteractions(skillRegistry, retriever, reranker);
    }

    @Test
    void emptyCatalogReturnsEmptyMode() {
        when(skillRegistry.listAvailableSkills(7L)).thenReturn(List.of());

        SkillRoutingResult result = router.route(7L, "问题");

        assertThat(result.mode()).isEqualTo(SkillRouter.MODE_EMPTY);
        assertThat(result.promptText()).isEmpty();
        verifyNoInteractions(retriever, reranker);
    }

    @Test
    void registryFailureDegradesToEmptyWithoutThrowing() {
        when(skillRegistry.listAvailableSkills(7L)).thenThrow(new RuntimeException("db down"));

        SkillRoutingResult result = router.route(7L, "问题");

        assertThat(result.mode()).isEqualTo(SkillRouter.MODE_EMPTY);
        assertThat(result.promptText()).isEmpty();
    }

    @Test
    void smallCatalogInjectsFullSkillTreeAndSkipsRetrieveAndRerank() {
        List<Skill> skills = catalog(3);
        when(skillRegistry.listAvailableSkills(7L)).thenReturn(skills);

        SkillRoutingResult result = router.route(7L, "任意问题");

        assertThat(result.mode()).isEqualTo(SkillRouter.MODE_TREE);
        assertThat(result.totalSkills()).isEqualTo(3);
        assertThat(result.selectedSkills()).hasSize(3);
        assertThat(result.promptText())
                .contains("skill-1")
                .contains("skill-2")
                .contains("skill-3")
                .doesNotContain("FULL_CONTENT_SECRET_");
        verifyNoInteractions(retriever, reranker);
    }

    @Test
    void largeCatalogUsesRetrieveThenRerankAndInjectsOnlySelectedCandidates() {
        properties.getSkills().setAutoInjectThreshold(2);
        List<Skill> skills = catalog(5);
        Skill s1 = skills.get(0);
        Skill s2 = skills.get(1);
        Skill s3 = skills.get(2);
        when(skillRegistry.listAvailableSkills(7L)).thenReturn(skills);
        when(retriever.retrieve(anyList(), eq("制作季度汇报"), anyInt()))
                .thenReturn(List.of(s3, s1, s2));
        when(reranker.rerank(eq(7L), eq("制作季度汇报"), anyList()))
                .thenReturn(Optional.of(new SkillReranker.RerankResult(List.of(
                        new SkillReranker.SelectedSkill(s2, "最匹配"),
                        new SkillReranker.SelectedSkill(s1, "次匹配")), "raw")));

        SkillRoutingResult result = router.route(7L, "制作季度汇报");

        assertThat(result.mode()).isEqualTo(SkillRouter.MODE_RETRIEVE_RERANK);
        assertThat(result.totalSkills()).isEqualTo(5);
        assertThat(result.selectedSkills()).extracting(Skill::name)
                .containsExactly("skill-2", "skill-1");
        assertThat(result.rerankReasons()).containsEntry("skill-2", "最匹配");
        assertThat(result.promptText())
                .contains("skill-2")
                .contains("skill-1")
                .doesNotContain("skill-3")
                .doesNotContain("skill-4")
                .doesNotContain("skill-5")
                .contains("全部技能分类概览")
                .doesNotContain("FULL_CONTENT_SECRET_");
        verify(retriever).retrieve(anyList(), eq("制作季度汇报"), eq(10));
        verify(reranker).rerank(eq(7L), eq("制作季度汇报"), eq(List.of(s3, s1, s2)));
    }

    @Test
    void rerankEmptyOrExceptionDegradesToRecallOrder() {
        properties.getSkills().setAutoInjectThreshold(1);
        List<Skill> skills = catalog(4);
        Skill s1 = skills.get(0);
        Skill s2 = skills.get(1);
        when(skillRegistry.listAvailableSkills(7L)).thenReturn(skills);
        when(retriever.retrieve(anyList(), eq("问题"), anyInt())).thenReturn(List.of(s2, s1));
        when(reranker.rerank(eq(7L), eq("问题"), anyList())).thenReturn(Optional.empty());

        SkillRoutingResult degraded = router.route(7L, "问题");
        assertThat(degraded.mode()).isEqualTo(SkillRouter.MODE_RETRIEVE);
        assertThat(degraded.selectedSkills()).extracting(Skill::name)
                .containsExactly("skill-2", "skill-1");
        assertThat(degraded.promptText()).contains("skill-2", "skill-1");

        when(reranker.rerank(eq(7L), eq("问题"), anyList()))
                .thenThrow(new RuntimeException("rerank boom"));
        SkillRoutingResult exceptionDegraded = router.route(7L, "问题");
        assertThat(exceptionDegraded.mode()).isEqualTo(SkillRouter.MODE_RETRIEVE);
        assertThat(exceptionDegraded.selectedSkills()).extracting(Skill::name)
                .containsExactly("skill-2", "skill-1");
    }

    @Test
    void progressiveDisclosureDisabledUsesStaticCatalogWithoutRetrieveOrRerank() {
        properties.getSkills().setProgressiveDisclosure(false);
        properties.getSkills().setMaxSkillsInPrompt(3);
        when(skillRegistry.listAvailableSkills(7L)).thenReturn(catalog(8));

        SkillRoutingResult result = router.route(7L, "问题");

        assertThat(result.mode()).isEqualTo(SkillRouter.MODE_CATALOG);
        assertThat(result.selectedSkills()).hasSize(3);
        assertThat(result.promptText()).contains("skill-1");
        assertThat(result.promptText()).doesNotContain("FULL_CONTENT_SECRET_");
        verifyNoInteractions(retriever, reranker);
    }

    @Test
    void maxSkillsInPromptCapsRecallWhenRerankDisabled() {
        properties.getSkills().setAutoInjectThreshold(1);
        properties.getSkills().setRerankEnabled(false);
        properties.getSkills().setMaxSkillsInPrompt(2);
        List<Skill> skills = catalog(4);
        when(skillRegistry.listAvailableSkills(7L)).thenReturn(skills);
        when(retriever.retrieve(anyList(), eq("问题"), anyInt())).thenReturn(skills);

        SkillRoutingResult result = router.route(7L, "问题");

        assertThat(result.mode()).isEqualTo(SkillRouter.MODE_RETRIEVE);
        assertThat(result.selectedSkills()).hasSize(2);
        verify(reranker, never()).rerank(eq(7L), eq("问题"), anyList());
    }

    @Test
    void recallEmptyStillInjectsOverviewAndSearchHint() {
        properties.getSkills().setAutoInjectThreshold(1);
        List<Skill> skills = catalog(3);
        when(skillRegistry.listAvailableSkills(7L)).thenReturn(skills);
        when(retriever.retrieve(anyList(), eq("完全无关"), anyInt())).thenReturn(List.of());

        SkillRoutingResult result = router.route(7L, "完全无关");

        assertThat(result.mode()).isEqualTo(SkillRouter.MODE_RETRIEVE);
        assertThat(result.selectedSkills()).isEmpty();
        assertThat(result.promptText())
                .contains("全部技能分类概览")
                .contains("skill_search")
                .doesNotContain("FULL_CONTENT_SECRET_");
        verifyNoInteractions(reranker);
    }
}
