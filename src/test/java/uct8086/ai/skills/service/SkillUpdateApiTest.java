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
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import uct8086.ai.skills.model.Skill;
import uct8086.ai.skills.model.SkillMetadataPatch;

/**
 * Verifies the {@code PATCH/PUT /api/skills/{name}} metadata update contract:
 * partial-update payload mapping, 404 error format, 400 validation and user scoping.
 */
class SkillUpdateApiTest {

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
    void patchSkillUpdatesMetadataForAuthenticatedUser() throws Exception {
        Skill updated = new Skill("ppt", "新描述", "old body", null, Map.of(),
                "新触发", "不要用于闲聊", "办公", "演示文稿");
        when(skillRegistry.updateMetadata(eq(7L), eq("ppt"), any(SkillMetadataPatch.class)))
                .thenReturn(Optional.of(updated));

        mockMvc.perform(patch("/api/skills/ppt")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(MAPPER.writeValueAsString(Map.of(
                                "description", "新描述",
                                "whenToUse", "新触发",
                                "whenNotToUse", "不要用于闲聊",
                                "category", "办公", "subcategory", "演示文稿"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("ppt"))
                .andExpect(jsonPath("$.description").value("新描述"))
                .andExpect(jsonPath("$.content").value("old body"))
                .andExpect(jsonPath("$.whenToUse").value("新触发"))
                .andExpect(jsonPath("$.whenNotToUse").value("不要用于闲聊"))
                .andExpect(jsonPath("$.category").value("办公"))
                .andExpect(jsonPath("$.subcategory").value("演示文稿"));

        ArgumentCaptor<SkillMetadataPatch> captor = ArgumentCaptor.forClass(SkillMetadataPatch.class);
        verify(skillRegistry).updateMetadata(eq(7L), eq("ppt"), captor.capture());
        SkillMetadataPatch patch = captor.getValue();
        assertThat(patch.description()).isEqualTo("新描述");
        assertThat(patch.whenToUse()).isEqualTo("新触发");
        assertThat(patch.whenNotToUse()).isEqualTo("不要用于闲聊");
        assertThat(patch.category()).isEqualTo("办公");
        assertThat(patch.subcategory()).isEqualTo("演示文稿");
    }

    @Test
    void patchSkillMapsMissingFieldsToNullPatchValues() throws Exception {
        when(skillRegistry.updateMetadata(eq(7L), eq("legacy"), any(SkillMetadataPatch.class)))
                .thenReturn(Optional.of(new Skill("legacy", "旧描述", "body", null, Map.of(),
                        null, null, "研发", null)));

        mockMvc.perform(patch("/api/skills/legacy")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"category\":\"研发\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.category").value("研发"))
                .andExpect(jsonPath("$.subcategory").value("未分类"));

        ArgumentCaptor<SkillMetadataPatch> captor = ArgumentCaptor.forClass(SkillMetadataPatch.class);
        verify(skillRegistry).updateMetadata(eq(7L), eq("legacy"), captor.capture());
        SkillMetadataPatch patch = captor.getValue();
        assertThat(patch.description()).isNull();
        assertThat(patch.whenToUse()).isNull();
        assertThat(patch.whenNotToUse()).isNull();
        assertThat(patch.category()).isEqualTo("研发");
        assertThat(patch.subcategory()).isNull();
    }

    @Test
    void patchSkillKeepsExplicitEmptyStringsForNormalization() throws Exception {
        when(skillRegistry.updateMetadata(eq(7L), eq("clear"), any(SkillMetadataPatch.class)))
                .thenReturn(Optional.of(new Skill("clear", "现有描述", "body", null, Map.of(),
                        "现有描述", null, "未分类", "未分类")));

        mockMvc.perform(patch("/api/skills/clear")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(MAPPER.writeValueAsString(Map.of(
                                "category", "", "subcategory", "",
                                "whenToUse", "", "whenNotToUse", ""))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.category").value("未分类"))
                .andExpect(jsonPath("$.subcategory").value("未分类"))
                .andExpect(jsonPath("$.whenNotToUse").value(nullValue()));

        ArgumentCaptor<SkillMetadataPatch> captor = ArgumentCaptor.forClass(SkillMetadataPatch.class);
        verify(skillRegistry).updateMetadata(eq(7L), eq("clear"), captor.capture());
        SkillMetadataPatch patch = captor.getValue();
        assertThat(patch.category()).isEmpty();
        assertThat(patch.subcategory()).isEmpty();
        assertThat(patch.whenToUse()).isEmpty();
        assertThat(patch.whenNotToUse()).isEmpty();
        assertThat(patch.description()).isNull();
    }

    @Test
    void patchSkillReturns404WithUnifiedErrorWhenMissing() throws Exception {
        when(skillRegistry.updateMetadata(eq(7L), eq("missing"), any(SkillMetadataPatch.class)))
                .thenReturn(Optional.empty());

        mockMvc.perform(patch("/api/skills/missing")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"category\":\"研发\"}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("not_found"))
                .andExpect(jsonPath("$.message").value("技能不存在: missing"));
    }

    @Test
    void patchSkillWithNullOrEmptyBodyReturns400() throws Exception {
        mockMvc.perform(patch("/api/skills/ppt")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("null"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("bad_request"));

        mockMvc.perform(patch("/api/skills/ppt")
                        .contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("bad_request"));

        verify(skillRegistry, never()).updateMetadata(any(), any(), any());
    }

    @Test
    void patchSkillWithTooLongNameReturns400WithoutUpdating() throws Exception {
        mockMvc.perform(patch("/api/skills/{name}", "a".repeat(SkillNormalizer.MAX_NAME_CHARS + 1))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("bad_request"));

        verify(skillRegistry, never()).updateMetadata(any(), any(), any());
    }

    @Test
    void putSkillAliasUsesSamePartialUpdateSemantics() throws Exception {
        when(skillRegistry.updateMetadata(eq(7L), eq("alias"), any(SkillMetadataPatch.class)))
                .thenReturn(Optional.of(new Skill("alias", "旧描述", "body", null, Map.of(),
                        null, null, "研发", "后端")));

        mockMvc.perform(put("/api/skills/alias")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"category\":\"研发\",\"subcategory\":\"后端\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.category").value("研发"))
                .andExpect(jsonPath("$.subcategory").value("后端"));

        ArgumentCaptor<SkillMetadataPatch> captor = ArgumentCaptor.forClass(SkillMetadataPatch.class);
        verify(skillRegistry).updateMetadata(eq(7L), eq("alias"), captor.capture());
        assertThat(captor.getValue().category()).isEqualTo("研发");
        assertThat(captor.getValue().subcategory()).isEqualTo("后端");
        assertThat(captor.getValue().description()).isNull();
    }
}
