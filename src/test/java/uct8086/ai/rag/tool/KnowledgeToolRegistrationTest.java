package uct8086.ai.rag.tool;

import org.junit.jupiter.api.Test;
import uct8086.ai.core.config.HarnessCoreAutoConfiguration;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.core.tool.HarnessTool;
import uct8086.ai.core.tool.ToolRegistry;
import uct8086.ai.skills.service.SkillRegistry;

import java.util.List;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class KnowledgeToolRegistrationTest {

    private static HarnessTool toolNamed(String name) {
        HarnessTool tool = mock(HarnessTool.class);
        when(tool.getName()).thenReturn(name);
        return tool;
    }

    private static HarnessCoreAutoConfiguration config(List<HarnessTool> tools, HarnessProperties properties) {
        return new HarnessCoreAutoConfiguration(mock(ToolRegistry.class), tools,
                mock(SkillRegistry.class), properties);
    }

    @Test
    void knowledgeToolsRegisterWhenRagEnabledAndToolsEnabled() {
        ToolRegistry registry = mock(ToolRegistry.class);
        HarnessTool search = toolNamed("knowledge_search");
        HarnessTool read = toolNamed("knowledge_read");
        HarnessTool bash = toolNamed("bash");
        HarnessProperties properties = new HarnessProperties();
        HarnessCoreAutoConfiguration cfg = new HarnessCoreAutoConfiguration(
                registry, List.of(search, read, bash), mock(SkillRegistry.class), properties);

        cfg.registerTools();

        verify(registry).register(search);
        verify(registry).register(read);
        verify(registry).register(bash);
    }

    @Test
    void knowledgeToolsSkippedWhenToolsDisabled() {
        ToolRegistry registry = mock(ToolRegistry.class);
        HarnessTool search = toolNamed("knowledge_search");
        HarnessTool read = toolNamed("knowledge_read");
        HarnessTool bash = toolNamed("bash");
        HarnessProperties properties = new HarnessProperties();
        properties.getRag().setToolsEnabled(false);
        HarnessCoreAutoConfiguration cfg = new HarnessCoreAutoConfiguration(
                registry, List.of(search, read, bash), mock(SkillRegistry.class), properties);

        cfg.registerTools();

        verify(registry, never()).register(search);
        verify(registry, never()).register(read);
        verify(registry).register(bash);
    }

    @Test
    void knowledgeToolsSkippedWhenRagMasterSwitchDisabled() {
        ToolRegistry registry = mock(ToolRegistry.class);
        HarnessTool search = toolNamed("knowledge_search");
        HarnessTool read = toolNamed("knowledge_read");
        HarnessProperties properties = new HarnessProperties();
        properties.getRag().setEnabled(false);
        HarnessCoreAutoConfiguration cfg = new HarnessCoreAutoConfiguration(
                registry, List.of(search, read), mock(SkillRegistry.class), properties);

        cfg.registerTools();

        verify(registry, never()).register(search);
        verify(registry, never()).register(read);
    }
}
