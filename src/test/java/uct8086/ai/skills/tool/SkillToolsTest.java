package uct8086.ai.skills.tool;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import uct8086.ai.common.enums.PermissionMode;
import uct8086.ai.common.model.ToolExecutionContext;
import uct8086.ai.common.model.ToolResult;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.core.session.SessionManager;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import uct8086.ai.skills.model.Skill;
import uct8086.ai.skills.retrieval.SkillRetriever;
import uct8086.ai.skills.service.SkillRegistry;
import uct8086.ai.skills.support.SkillTestFixtures;

class SkillToolsTest {

    private SkillRegistry skillRegistry;
    private SessionManager sessionManager;
    private SkillRetriever skillRetriever;
    private HarnessProperties properties;
    private SkillLoadTool loadTool;
    private SkillSearchTool searchTool;
    private ToolExecutionContext context;

    @BeforeEach
    void setUp() {
        skillRegistry = mock(SkillRegistry.class);
        sessionManager = mock(SessionManager.class);
        skillRetriever = mock(SkillRetriever.class);
        properties = new HarnessProperties();
        loadTool = new SkillLoadTool(skillRegistry, sessionManager, properties);
        searchTool = new SkillSearchTool(skillRegistry, skillRetriever, sessionManager, properties);
        context = new ToolExecutionContext("s1", Path.of("."), PermissionMode.DEFAULT);
        when(sessionManager.resolveUserId("s1")).thenReturn(Optional.of(7L));
    }

    @Test
    void skillLoadReturnsSystemSkillHeaderSourceAndFullContent() {
        Skill skill = SkillTestFixtures.systemSkill(
                "ppt-generator", "制作演示文稿",
                "当用户要求制作汇报材料、融资路演或演示文稿时使用",
                "用户只是询问数据口径时不要使用",
                "办公", "演示文稿",
                "# PPT 全文\n完整步骤内容");
        when(skillRegistry.getAvailableSkill(7L, "ppt-generator")).thenReturn(Optional.of(skill));

        ToolResult result = loadTool.execute(Map.of("name", "  ppt-generator  "), context);

        assertThat(result.isError()).isFalse();
        assertThat(result.output())
                .contains("Skill: ppt-generator")
                .contains("Source: system")
                .contains("Category: 办公 / 演示文稿")
                .contains("When to use: 当用户要求制作汇报材料、融资路演或演示文稿时使用")
                .contains("When NOT to use: 用户只是询问数据口径时不要使用")
                .contains("# PPT 全文")
                .contains("完整步骤内容");
        assertThat(result.metadata())
                .containsEntry("name", "ppt-generator")
                .containsEntry("source", "system")
                .containsEntry("truncated", false)
                .containsEntry("category", "办公")
                .containsEntry("subcategory", "演示文稿");
    }

    @Test
    void skillLoadReturnsUserSkillAndRejectsUnknownOrOtherUsersSkills() {
        Skill userSkill = SkillTestFixtures.userSkill(
                "my-skill", "我的技能", "当用户需要我的技能时使用", null,
                "个人", "工具", "USER_FULL_CONTENT");
        when(skillRegistry.getAvailableSkill(7L, "my-skill")).thenReturn(Optional.of(userSkill));
        when(skillRegistry.getAvailableSkill(7L, "other-users-skill")).thenReturn(Optional.empty());

        ToolResult userResult = loadTool.execute(Map.of("name", "my-skill"), context);
        assertThat(userResult.isError()).isFalse();
        assertThat(userResult.output())
                .contains("Source: user")
                .contains("When NOT to use: 未指定")
                .contains("USER_FULL_CONTENT");

        ToolResult missing = loadTool.execute(Map.of("name", "other-users-skill"), context);
        assertThat(missing.isError()).isTrue();
        assertThat(missing.output()).contains("Skill not found: other-users-skill");
    }

    @Test
    void skillLoadTruncatesContentAtConfiguredLimit() {
        properties.getSkills().setMaxSkillContentChars(10);
        Skill skill = SkillTestFixtures.userSkill(
                "long-skill", "长技能", "当用户需要长技能时使用", null,
                "通用", "未分类", "0123456789ABCDEFGHIJ");
        when(skillRegistry.getAvailableSkill(7L, "long-skill")).thenReturn(Optional.of(skill));

        ToolResult result = loadTool.execute(Map.of("name", "long-skill"), context);

        assertThat(result.isError()).isFalse();
        assertThat(result.output())
                .contains("0123456789")
                .doesNotContain("ABCDEFGHIJ")
                .contains("内容已截断")
                .contains("10 / 20");
        assertThat(result.metadata())
                .containsEntry("truncated", true)
                .containsEntry("length", 20)
                .containsEntry("returnedChars", 10);
    }

    @Test
    void skillLoadValidatesRequiredArgsAndUserResolution() {
        ToolResult missingName = loadTool.execute(Map.of(), context);
        assertThat(missingName.isError()).isTrue();
        assertThat(missingName.output()).contains("Missing required argument: name");

        ToolResult blankName = loadTool.execute(Map.of("name", "   "), context);
        assertThat(blankName.isError()).isTrue();

        ToolResult tooLong = loadTool.execute(Map.of("name", "x".repeat(129)), context);
        assertThat(tooLong.isError()).isTrue();
        assertThat(tooLong.output()).contains("Invalid skill name");
        verifyNoInteractions(skillRegistry);

        when(sessionManager.resolveUserId("unknown")).thenReturn(Optional.empty());
        ToolExecutionContext unknown = new ToolExecutionContext("unknown", Path.of("."), PermissionMode.DEFAULT);
        ToolResult unresolved = loadTool.execute(Map.of("name", "ppt"), unknown);
        assertThat(unresolved.isError()).isTrue();
        assertThat(unresolved.output()).contains("unable to resolve user");
    }

    @Test
    void skillSearchReturnsCatalogEntriesOnlyAndTrimsAndClampsTopK() {
        properties.getSkills().setSearchDefaultTopK(5);
        properties.getSkills().setToolSearchMaxTopK(3);
        Skill office = SkillTestFixtures.systemSkill(
                "ppt-generator", "制作演示文稿",
                "当用户要求制作汇报材料、融资路演或演示文稿时使用",
                "用户只是询问数据口径时不要使用",
                "办公", "演示文稿", "FULL_CONTENT_SECRET_SHOULD_NOT_APPEAR");
        List<Skill> available = List.of(office);
        when(skillRegistry.listAvailableSkills(7L)).thenReturn(available);
        when(skillRetriever.retrieve(available, "制作 PPT", 3, "办公")).thenReturn(List.of(office));

        ToolResult result = searchTool.execute(Map.of(
                "query", " 制作 PPT ",
                "topK", 99,
                "category", " 办公 "), context);

        assertThat(result.isError()).isFalse();
        assertThat(result.output())
                .contains("ppt-generator")
                .contains("[办公 / 演示文稿]")
                .contains("触发场景: 当用户要求制作汇报材料、融资路演或演示文稿时使用")
                .contains("不适用于: 用户只是询问数据口径时不要使用")
                .contains("skill_load(name)")
                .doesNotContain("FULL_CONTENT_SECRET_SHOULD_NOT_APPEAR");
        assertThat(result.metadata())
                .containsEntry("count", 1)
                .containsEntry("topK", 3)
                .containsEntry("category", "办公");
        verify(skillRetriever).retrieve(available, "制作 PPT", 3, "办公");
    }

    @Test
    void skillSearchUsesDefaultTopKWhenOmittedAndClampsLowerBound() {
        properties.getSkills().setSearchDefaultTopK(6);
        properties.getSkills().setToolSearchMaxTopK(20);
        Skill office = SkillTestFixtures.simple("ppt", "当用户要求制作演示文稿时使用", "办公", "演示文稿");
        when(skillRegistry.listAvailableSkills(7L)).thenReturn(List.of(office));
        when(skillRetriever.retrieve(anyList(), org.mockito.ArgumentMatchers.eq("演示文稿"), anyInt(), any()))
                .thenReturn(List.of(office));

        searchTool.execute(Map.of("query", "演示文稿"), context);
        ArgumentCaptor<Integer> topKCaptor = ArgumentCaptor.forClass(Integer.class);
        verify(skillRetriever).retrieve(anyList(), org.mockito.ArgumentMatchers.eq("演示文稿"), topKCaptor.capture(), any());
        assertThat(topKCaptor.getValue()).isEqualTo(6);

        searchTool.execute(Map.of("query", "演示文稿", "topK", 0), context);
        verify(skillRetriever, org.mockito.Mockito.times(2))
                .retrieve(anyList(), org.mockito.ArgumentMatchers.eq("演示文稿"), topKCaptor.capture(), any());
        assertThat(topKCaptor.getValue()).isEqualTo(1);
    }

    @Test
    void skillSearchHandlesNoResultsAndValidatesArgs() {
        when(skillRegistry.listAvailableSkills(7L)).thenReturn(List.of());
        when(skillRetriever.retrieve(anyList(), org.mockito.ArgumentMatchers.anyString(), anyInt(), any()))
                .thenReturn(List.of());

        ToolResult none = searchTool.execute(Map.of("query", "不存在"), context);
        assertThat(none.isError()).isFalse();
        assertThat(none.output()).contains("No matching skills found.");
        assertThat(none.metadata()).containsEntry("count", 0);

        ToolResult missing = searchTool.execute(Map.of("query", "  "), context);
        assertThat(missing.isError()).isTrue();
        assertThat(missing.output()).contains("Missing required argument: query");

        when(sessionManager.resolveUserId("unknown")).thenReturn(Optional.empty());
        ToolExecutionContext unknown = new ToolExecutionContext("unknown", Path.of("."), PermissionMode.DEFAULT);
        ToolResult unresolved = searchTool.execute(Map.of("query", "x"), unknown);
        assertThat(unresolved.isError()).isTrue();
        assertThat(unresolved.output()).contains("unable to resolve user");
    }

    @Test
    void skillToolsAreReadOnlyMetaToolsWithRoutingGuidanceInDescriptions() {
        assertThat(loadTool.getName()).isEqualTo("skill_load");
        assertThat(searchTool.getName()).isEqualTo("skill_search");
        assertThat(loadTool.isReadOnly()).isTrue();
        assertThat(searchTool.isReadOnly()).isTrue();
        assertThat(loadTool.getDescription()).contains("skill_load").contains("full content");
        assertThat(searchTool.getDescription()).contains("category").contains("skill_load");
    }
}
