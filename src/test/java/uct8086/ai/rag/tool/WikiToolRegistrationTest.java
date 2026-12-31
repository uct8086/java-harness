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

class WikiToolRegistrationTest {

    private static HarnessTool toolNamed(String name) {
        HarnessTool tool = mock(HarnessTool.class);
        when(tool.getName()).thenReturn(name);
        return tool;
    }

    @Test
    void wikiToolsRegisterWhenRagAndWikiEnabled() {
        ToolRegistry registry = mock(ToolRegistry.class);
        HarnessTool search = toolNamed("wiki_search");
        HarnessTool read = toolNamed("wiki_read");
        HarnessTool knowledge = toolNamed("knowledge_search");
        HarnessTool bash = toolNamed("bash");
        HarnessCoreAutoConfiguration cfg = new HarnessCoreAutoConfiguration(
                registry, List.of(search, read, knowledge, bash),
                mock(SkillRegistry.class), new HarnessProperties());

        cfg.registerTools();

        verify(registry).register(search);
        verify(registry).register(read);
        verify(registry).register(knowledge);
        verify(registry).register(bash);
    }

    @Test
    void wikiToolsSkippedWhenWikiToolsDisabled() {
        ToolRegistry registry = mock(ToolRegistry.class);
        HarnessTool search = toolNamed("wiki_search");
        HarnessTool read = toolNamed("wiki_read");
        HarnessTool knowledge = toolNamed("knowledge_search");
        HarnessProperties properties = new HarnessProperties();
        properties.getRag().setWikiToolsEnabled(false);
        HarnessCoreAutoConfiguration cfg = new HarnessCoreAutoConfiguration(
                registry, List.of(search, read, knowledge),
                mock(SkillRegistry.class), properties);

        cfg.registerTools();

        verify(registry, never()).register(search);
        verify(registry, never()).register(read);
        verify(registry).register(knowledge);
    }

    @Test
    void wikiToolsSkippedWhenWikiOrRagDisabled() {
        ToolRegistry registry = mock(ToolRegistry.class);
        HarnessTool search = toolNamed("wiki_search");
        HarnessTool read = toolNamed("wiki_read");
        HarnessTool knowledge = toolNamed("knowledge_search");
        HarnessProperties wikiOff = new HarnessProperties();
        wikiOff.getRag().setWikiEnabled(false);
        new HarnessCoreAutoConfiguration(registry, List.of(search, read, knowledge),
                mock(SkillRegistry.class), wikiOff).registerTools();
        verify(registry, never()).register(search);
        verify(registry, never()).register(read);
        verify(registry).register(knowledge);

        ToolRegistry registry2 = mock(ToolRegistry.class);
        HarnessTool search2 = toolNamed("wiki_search");
        HarnessTool knowledge2 = toolNamed("knowledge_search");
        HarnessProperties ragOff = new HarnessProperties();
        ragOff.getRag().setEnabled(false);
        new HarnessCoreAutoConfiguration(registry2, List.of(search2, knowledge2),
                mock(SkillRegistry.class), ragOff).registerTools();
        verify(registry2, never()).register(search2);
        verify(registry2, never()).register(knowledge2);
    }
}
