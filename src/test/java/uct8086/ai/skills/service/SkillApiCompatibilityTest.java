package uct8086.ai.skills.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import uct8086.ai.api.GlobalExceptionHandler;
import uct8086.ai.api.HarnessController;
import uct8086.ai.auth.entity.AuthUserPrincipal;
import uct8086.ai.core.cost.CostTracker;
import uct8086.ai.core.engine.AgentEngine;
import uct8086.ai.core.permission.PermissionChecker;
import uct8086.ai.core.session.SessionManager;
import uct8086.ai.core.tool.ToolRegistry;
import uct8086.ai.mcp.service.McpClientService;
import uct8086.ai.mcp.config.McpConfigManager;
import uct8086.ai.mcp.service.McpConnectionManager;
import uct8086.ai.memory.service.MemoryConsolidationService;
import uct8086.ai.memory.service.MemoryMaintenanceService;
import uct8086.ai.memory.service.MemoryService;
import uct8086.ai.memory.persistence.MemoryStore;
import uct8086.ai.tasks.TaskManager;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import uct8086.ai.skills.model.Skill;

/**
 * Verifies the legacy /api/skills contracts stay compatible while the new optional
 * fields are accepted/returned and POST goes through normalization/validation.
 */
class SkillApiCompatibilityTest {

    private static final ObjectMapper MAPPER = JsonMapper.builder().findAndAddModules().build();

    private SkillRegistry skillRegistry;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        skillRegistry = mock(SkillRegistry.class);
        HarnessController controller = new HarnessController(
                mock(AgentEngine.class),
                mock(ToolRegistry.class),
                mock(SessionManager.class),
                mock(CostTracker.class),
                mock(PermissionChecker.class),
                skillRegistry,
                mock(MemoryStore.class),
                mock(MemoryService.class),
                mock(MemoryConsolidationService.class),
                mock(MemoryMaintenanceService.class),
                mock(TaskManager.class),
                mock(McpClientService.class),
                mock(McpConfigManager.class),
                mock(McpConnectionManager.class));
        mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();

        AuthUserPrincipal principal = new AuthUserPrincipal(7L, "tester", "Tester", List.of("USER"));
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(principal, null, List.of()));
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void getSkillsKeepsOldFieldsAndAddsNullableV2Fields() throws Exception {
        when(skillRegistry.listSkills(7L)).thenReturn(List.of(
                new Skill("legacy", "负责整理会议纪要", "# old body", null)));

        mockMvc.perform(get("/api/skills"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].name").value("legacy"))
                .andExpect(jsonPath("$[0].description").value("负责整理会议纪要"))
                .andExpect(jsonPath("$[0].content").value("# old body"))
                .andExpect(jsonPath("$[0].whenToUse").value("负责整理会议纪要"))
                .andExpect(jsonPath("$[0].whenNotToUse").value(nullValue()))
                .andExpect(jsonPath("$[0].category").value("未分类"))
                .andExpect(jsonPath("$[0].subcategory").value("未分类"));
    }

    @Test
    void getSkillByNameReturnsLegacyShape() throws Exception {
        when(skillRegistry.getSkill(7L, "legacy")).thenReturn(Optional.of(
                new Skill("legacy", "负责整理会议纪要", "# old body", null)));

        mockMvc.perform(get("/api/skills/legacy"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("legacy"))
                .andExpect(jsonPath("$.description").value("负责整理会议纪要"))
                .andExpect(jsonPath("$.content").value("# old body"))
                .andExpect(jsonPath("$.whenToUse").value("负责整理会议纪要"))
                .andExpect(jsonPath("$.category").value("未分类"));
    }

    @Test
    void postSkillsAcceptsLegacyPayloadAndNormalizes() throws Exception {
        mockMvc.perform(post("/api/skills")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(MAPPER.writeValueAsString(Map.of(
                                "name", "  ppt-generator  ",
                                "description", "负责生成 PPT",
                                "content", "# body"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("ppt-generator"))
                .andExpect(jsonPath("$.description").value("负责生成 PPT"))
                .andExpect(jsonPath("$.content").value("# body"))
                .andExpect(jsonPath("$.whenToUse").value("负责生成 PPT"))
                .andExpect(jsonPath("$.whenNotToUse").value(nullValue()))
                .andExpect(jsonPath("$.category").value("未分类"))
                .andExpect(jsonPath("$.subcategory").value("未分类"));

        ArgumentCaptor<Skill> captor = ArgumentCaptor.forClass(Skill.class);
        verify(skillRegistry).register(org.mockito.ArgumentMatchers.eq(7L), captor.capture());
        Skill registered = captor.getValue();
        assertThat(registered.name()).isEqualTo("ppt-generator");
        assertThat(registered.whenToUse()).isEqualTo("负责生成 PPT");
        assertThat(registered.category()).isEqualTo("未分类");
    }

    @Test
    void postSkillsAcceptsNewStructuredFieldsAndSplitsCategory() throws Exception {
        Map<String, Object> body = Map.of(
                "name", "ppt-generator",
                "description", "制作汇报材料、融资路演、季度总结与演示文稿",
                "content", "# body",
                "whenToUse", "当用户要求制作汇报材料、融资路演或演示文稿时使用",
                "whenNotToUse", "用户只是询问数据口径时不要使用",
                "category", "办公/演示文稿");

        mockMvc.perform(post("/api/skills")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(MAPPER.writeValueAsString(body)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("ppt-generator"))
                .andExpect(jsonPath("$.whenToUse").value("当用户要求制作汇报材料、融资路演或演示文稿时使用"))
                .andExpect(jsonPath("$.whenNotToUse").value("用户只是询问数据口径时不要使用"))
                .andExpect(jsonPath("$.category").value("办公"))
                .andExpect(jsonPath("$.subcategory").value("演示文稿"));

        ArgumentCaptor<Skill> captor = ArgumentCaptor.forClass(Skill.class);
        verify(skillRegistry).register(org.mockito.ArgumentMatchers.eq(7L), captor.capture());
        assertThat(captor.getValue().category()).isEqualTo("办公");
        assertThat(captor.getValue().subcategory()).isEqualTo("演示文稿");
    }

    @Test
    void postSkillsWithBlankNameReturns400AndDoesNotPersist() throws Exception {
        mockMvc.perform(post("/api/skills")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(MAPPER.writeValueAsString(Map.of(
                                "name", "   ",
                                "description", "desc",
                                "content", "body"))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("bad_request"));

        verify(skillRegistry, never()).register(any(), any());
    }
}
