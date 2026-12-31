package uct8086.ai.core.config;

import uct8086.ai.coordinator.model.OrchestrationMode;
import uct8086.ai.core.tool.HarnessTool;
import uct8086.ai.core.tool.ToolRegistry;
import uct8086.ai.skills.model.Skill;
import uct8086.ai.skills.service.SkillRegistry;
import java.nio.file.Path;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import jakarta.annotation.PostConstruct;

/**
 * Auto-configuration for the UCT8086-AI core harness.
 * Registers all HarnessTool beans in the ToolRegistry at startup.
 */
@Configuration
@EnableConfigurationProperties(HarnessProperties.class)
public class HarnessCoreAutoConfiguration {

    private static final Logger log = LoggerFactory.getLogger(HarnessCoreAutoConfiguration.class);

    private final ToolRegistry toolRegistry;
    private final List<HarnessTool> tools;
    private final SkillRegistry skillRegistry;
    private final HarnessProperties properties;

    public HarnessCoreAutoConfiguration(ToolRegistry toolRegistry, List<HarnessTool> tools,
                                        SkillRegistry skillRegistry, HarnessProperties properties) {
        this.toolRegistry = toolRegistry;
        this.tools = tools;
        this.skillRegistry = skillRegistry;
        this.properties = properties;
    }

    @PostConstruct
    public void registerTools() {
        OrchestrationMode mode = properties.getOrchestration().getMode();
        boolean localMode = mode.excludesOrchestrationTools(false);
        boolean memoryToolsEnabled = properties.getMemory().isEnabled()
                && properties.getMemory().isToolsEnabled();
        boolean skillToolsEnabled = properties.getSkills().isEnabled()
                && properties.getSkills().isToolsEnabled();
        boolean knowledgeToolsEnabled = properties.getRag().isEnabled()
                && properties.getRag().isToolsEnabled();
        boolean wikiToolsEnabled = properties.getRag().isEnabled()
                && properties.getRag().isWikiEnabled()
                && properties.getRag().isWikiToolsEnabled();
        log.info("Registering {} harness tools (orchestration mode: {}, memoryTools: {}, skillTools: {}, knowledgeTools: {}, wikiTools: {})...",
                tools.size(), mode, memoryToolsEnabled, skillToolsEnabled, knowledgeToolsEnabled, wikiToolsEnabled);
        for (HarnessTool tool : tools) {
            // LOCAL mode: the orchestration primitives stay out of the registry
            // entirely, so they never show up in prompts or tool callbacks.
            if (localMode && OrchestrationMode.ORCHESTRATION_TOOLS.contains(tool.getName())) {
                continue;
            }
            // Memory tools can be disabled independently (uct8086.ai.memory.tools-enabled).
            if (!memoryToolsEnabled && tool.getName() != null && tool.getName().startsWith("memory_")) {
                log.info("Skipping memory tool (memory tools disabled): {}", tool.getName());
                continue;
            }
            // Skill tools can be disabled independently (uct8086.ai.skills.tools-enabled
            // / uct8086.ai.skills.enabled).
            if (!skillToolsEnabled && tool.getName() != null && tool.getName().startsWith("skill_")) {
                log.info("Skipping skill tool (skill tools disabled): {}", tool.getName());
                continue;
            }
            // Knowledge/RAG tools are gated by uct8086.ai.rag.enabled && tools-enabled.
            if (!knowledgeToolsEnabled && tool.getName() != null && tool.getName().startsWith("knowledge_")) {
                log.info("Skipping knowledge tool (knowledge tools disabled): {}", tool.getName());
                continue;
            }
            // Wiki tools are gated by rag.enabled && rag.wiki-enabled && rag.wiki-tools-enabled.
            if (!wikiToolsEnabled && tool.getName() != null && tool.getName().startsWith("wiki_")) {
                log.info("Skipping wiki tool (wiki tools disabled): {}", tool.getName());
                continue;
            }
            toolRegistry.register(tool);
        }
        log.info("Harness tools registered: {}", toolRegistry.getToolNames());
    }

    @PostConstruct
    public void loadSkills() {
        // Load skills from the project directory only (<workingDirectory>/.uct8086/skills/).
        // Nothing is read from the user home directory.
        Path baseDir = Path.of(properties.getWorkingDirectory());
        Path projectSkills = baseDir.resolve(".uct8086").resolve("skills");
        skillRegistry.loadFromDirectory(projectSkills);

        log.info("Skills loaded: {} ({} total)", skillRegistry.size() > 0 ? skillRegistry.listSystemSkills().stream().map(Skill::name).toList() : "none", skillRegistry.size());
    }
}
