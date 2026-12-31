package uct8086.ai.skills.tool;

import org.junit.jupiter.api.Test;
import uct8086.ai.core.config.HarnessCoreAutoConfiguration;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.core.tool.HarnessTool;
import uct8086.ai.core.tool.ToolRegistry;

import java.util.List;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import uct8086.ai.skills.service.SkillRegistry;

class SkillToolRegistrationTest {

    private static HarnessTool toolNamed(String name) {
        HarnessTool tool = mock(HarnessTool.class);
        when(tool.getName()).thenReturn(name);
        return tool;
    }

    private static List<HarnessTool> tools(HarnessTool... tools) {
        return List.of(tools);
    }

    @Test
    void skillToolsRegisterWhenEnabledAndMemoryToolGatingStillWorks() {
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        HarnessTool skillLoad = toolNamed("skill_load");
        HarnessTool skillSearch = toolNamed("skill_search");
        HarnessTool memorySave = toolNamed("memory_save");
        HarnessTool bash = toolNamed("bash");
        HarnessProperties properties = new HarnessProperties();
        HarnessCoreAutoConfiguration config = new HarnessCoreAutoConfiguration(
                toolRegistry, tools(skillLoad, skillSearch, memorySave, bash),
                mock(SkillRegistry.class), properties);

        config.registerTools();

        verify(toolRegistry).register(skillLoad);
        verify(toolRegistry).register(skillSearch);
        verify(toolRegistry).register(memorySave);
        verify(toolRegistry).register(bash);
    }

    @Test
    void skillToolsSkippedWhenToolsDisabled() {
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        HarnessTool skillLoad = toolNamed("skill_load");
        HarnessTool skillSearch = toolNamed("skill_search");
        HarnessTool bash = toolNamed("bash");
        HarnessProperties properties = new HarnessProperties();
        properties.getSkills().setToolsEnabled(false);
        HarnessCoreAutoConfiguration config = new HarnessCoreAutoConfiguration(
                toolRegistry, tools(skillLoad, skillSearch, bash),
                mock(SkillRegistry.class), properties);

        config.registerTools();

        verify(toolRegistry, never()).register(skillLoad);
        verify(toolRegistry, never()).register(skillSearch);
        verify(toolRegistry).register(bash);
    }

    @Test
    void skillToolsSkippedWhenSkillsMasterSwitchDisabled() {
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        HarnessTool skillLoad = toolNamed("skill_load");
        HarnessTool skillSearch = toolNamed("skill_search");
        HarnessProperties properties = new HarnessProperties();
        properties.getSkills().setEnabled(false);
        HarnessCoreAutoConfiguration config = new HarnessCoreAutoConfiguration(
                toolRegistry, tools(skillLoad, skillSearch),
                mock(SkillRegistry.class), properties);

        config.registerTools();

        verify(toolRegistry, never()).register(skillLoad);
        verify(toolRegistry, never()).register(skillSearch);
    }

    @Test
    void memoryToolsSkippedWhenDisabledIndependentlyOfSkillTools() {
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        HarnessTool memorySave = toolNamed("memory_save");
        HarnessTool skillLoad = toolNamed("skill_load");
        HarnessProperties properties = new HarnessProperties();
        properties.getMemory().setToolsEnabled(false);
        HarnessCoreAutoConfiguration config = new HarnessCoreAutoConfiguration(
                toolRegistry, tools(memorySave, skillLoad),
                mock(SkillRegistry.class), properties);

        config.registerTools();

        verify(toolRegistry, never()).register(memorySave);
        verify(toolRegistry).register(skillLoad);
    }
}
