package uct8086.ai.skills.retrieval;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.context.ApplicationContext;
import org.springframework.test.util.ReflectionTestUtils;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.core.conversation.QueryRewriteService;
import uct8086.ai.core.cost.CostTracker;
import uct8086.ai.core.engine.AgentEngine;
import uct8086.ai.core.permission.PermissionChecker;
import uct8086.ai.core.prompt.PromptAssembler;
import uct8086.ai.core.session.SessionManager;
import uct8086.ai.core.tool.ToolExecutionService;
import uct8086.ai.core.tool.ToolRegistry;
import uct8086.ai.mcp.service.McpConnectionManager;
import uct8086.ai.memory.service.MemoryVectorService;
import uct8086.ai.metrics.ChatMetrics;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import uct8086.ai.skills.model.Skill;
import uct8086.ai.skills.model.SkillRoutingResult;
import uct8086.ai.skills.service.SkillRegistry;
import uct8086.ai.skills.support.SkillTestFixtures;

/**
 * Verifies AgentEngine builds the system prompt from the SkillRouter directory
 * output (using the resolved query) and never injects full skill contents.
 */
class AgentEngineSkillInjectionTest {

    private HarnessProperties properties;
    private SkillRegistry skillRegistry;
    private SkillRouter skillRouter;
    private AgentEngine engine;

    @BeforeEach
    void setUp() {
        properties = new HarnessProperties();
        properties.setSystemPrompt("BASE PROMPT");
        skillRegistry = mock(SkillRegistry.class);
        skillRouter = mock(SkillRouter.class);
        engine = new AgentEngine(
                mock(ChatModel.class),
                mock(ToolRegistry.class),
                mock(ToolExecutionService.class),
                mock(PromptAssembler.class),
                mock(SessionManager.class),
                mock(CostTracker.class),
                mock(PermissionChecker.class),
                properties,
                mock(ApplicationContext.class),
                mock(McpConnectionManager.class),
                mock(ChatMetrics.class),
                skillRegistry,
                mock(MemoryVectorService.class),
                mock(QueryRewriteService.class));
    }

    private String invokeBuildSystemPrompt(String resolvedQuery) {
        return ReflectionTestUtils.invokeMethod(engine, "buildSystemPrompt",
                7L, resolvedQuery, resolvedQuery, null, Set.of());
    }

    @Test
    void injectsRouterPromptForResolvedQueryAndNeverFullSkillContent() {
        ReflectionTestUtils.setField(engine, "skillRouter", skillRouter);
        Skill selected = SkillTestFixtures.userSkill(
                "ppt-generator",
                "制作汇报材料、融资路演、季度总结与演示文稿",
                "当用户要求制作汇报材料、融资路演或演示文稿时使用",
                "用户只是询问数据口径时不要使用",
                "办公", "演示文稿",
                "FULL_SKILL_CONTENT_SECRET_SHOULD_NEVER_APPEAR");
        when(skillRouter.route(7L, "帮我做一个季度总结的汇报材料"))
                .thenReturn(new SkillRoutingResult(
                        List.of(selected), 20, "retrieve+rerank",
                        "## Skills（技能目录）\nROUTED_DIRECTORY_ONLY", Map.of("ppt-generator", "匹配")));

        String prompt = invokeBuildSystemPrompt("帮我做一个季度总结的汇报材料");

        assertThat(prompt)
                .contains("BASE PROMPT")
                .contains("ROUTED_DIRECTORY_ONLY")
                .doesNotContain("FULL_SKILL_CONTENT_SECRET_SHOULD_NEVER_APPEAR");
        verify(skillRouter).route(7L, "帮我做一个季度总结的汇报材料");
        verifyNoInteractions(skillRegistry);
    }

    @Test
    void emptyRoutingResultAddsNoSkillBlock() {
        ReflectionTestUtils.setField(engine, "skillRouter", skillRouter);
        when(skillRouter.route(7L, "普通问题"))
                .thenReturn(new SkillRoutingResult(List.of(), 0, "empty", "", Map.of()));

        String prompt = invokeBuildSystemPrompt("普通问题");

        assertThat(prompt).isEqualTo("BASE PROMPT");
    }

    @Test
    void routerFailureDegradesWithoutFailingPromptBuild() {
        ReflectionTestUtils.setField(engine, "skillRouter", skillRouter);
        when(skillRouter.route(7L, "问题")).thenThrow(new RuntimeException("router down"));

        String prompt = invokeBuildSystemPrompt("问题");

        assertThat(prompt).isEqualTo("BASE PROMPT");
    }

    @Test
    void fallbackWhenRouterUnavailableStillOnlyInjectsDirectoryNotContent() {
        Skill systemSkill = SkillTestFixtures.systemSkill(
                "legacy-skill", "负责整理会议纪要", null, null,
                "办公", "文档", "FULL_SKILL_CONTENT_SECRET_SHOULD_NEVER_APPEAR");
        when(skillRegistry.listSystemSkills()).thenReturn(List.of(systemSkill));
        when(skillRegistry.listSkills(7L)).thenReturn(List.of());

        String prompt = invokeBuildSystemPrompt("整理会议纪要");

        assertThat(prompt)
                .contains("BASE PROMPT")
                .contains("## Skills")
                .contains("legacy-skill")
                .contains("负责整理会议纪要")
                .doesNotContain("FULL_SKILL_CONTENT_SECRET_SHOULD_NEVER_APPEAR");
    }

    @Test
    void skillsMasterSwitchDisabledSkipsSkillBlockEntirely() {
        properties.getSkills().setEnabled(false);
        ReflectionTestUtils.setField(engine, "skillRouter", skillRouter);

        String prompt = invokeBuildSystemPrompt("问题");

        assertThat(prompt).isEqualTo("BASE PROMPT");
        verifyNoInteractions(skillRouter);
    }
}
