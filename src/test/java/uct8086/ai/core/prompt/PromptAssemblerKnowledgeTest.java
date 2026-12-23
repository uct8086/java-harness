package uct8086.ai.core.prompt;

import org.junit.jupiter.api.Test;
import uct8086.ai.core.tool.ToolRegistry;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class PromptAssemblerKnowledgeTest {

    @Test
    void knowledgeGuidanceIsAddedOnlyWhenKnowledgeToolsAreRegistered() {
        ToolRegistry registry = mock(ToolRegistry.class);
        when(registry.hasTool("knowledge_search")).thenReturn(true);
        PromptAssembler assembler = new PromptAssembler(registry);

        String prompt = assembler.buildSystemPrompt(null, Set.of());

        assertThat(prompt)
                .contains("Knowledge / RAG Guidance")
                .contains("knowledge_search")
                .contains("知识库")
                .contains("不要编造");
    }

    @Test
    void knowledgeGuidanceAbsentWhenKnowledgeToolsDisabled() {
        ToolRegistry registry = mock(ToolRegistry.class);
        PromptAssembler assembler = new PromptAssembler(registry);

        String prompt = assembler.buildSystemPrompt(null, Set.of());

        assertThat(prompt)
                .doesNotContain("Knowledge / RAG Guidance")
                .doesNotContain("knowledge_search");
    }

    @Test
    void wikiGuidanceAddedOnlyWhenWikiToolsRegistered() {
        ToolRegistry registry = mock(ToolRegistry.class);
        when(registry.hasTool("wiki_search")).thenReturn(true);
        PromptAssembler assembler = new PromptAssembler(registry);

        String prompt = assembler.buildSystemPrompt(null, Set.of());

        assertThat(prompt)
                .contains("Knowledge / RAG Guidance")
                .contains("wiki_search / wiki_read")
                .contains("预编译主题页")
                .contains("不要编造")
                .doesNotContain("knowledge_search");
    }
}
