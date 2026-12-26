package uct8086.ai.core.prompt;

import java.util.List;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import uct8086.ai.core.context.ContextSummaryRenderer;
import uct8086.ai.core.context.SessionSummary;
import uct8086.ai.core.tool.ToolIdempotencyKeyGenerator;
import uct8086.ai.core.tool.ToolRegistry;

/**
 * Assembles the system prompt for the agent.
 * Maps to OpenHarness's Prompt Assembly + CLAUDE.md injection.
 *
 * <p>System prompt assembly includes:
 * <ul>
 *   <li>Base agent identity and instructions</li>
 *   <li>Available tool descriptions</li>
 *   <li>Loaded skills (if any)</li>
 *   <li>Memory content (if any)</li>
 *   <li>Project-level UCT8086.md content (if present)</li>
 * </ul>
 */
@Component
public class PromptAssembler {

    private static final Logger log = LoggerFactory.getLogger(PromptAssembler.class);

    private final ToolRegistry toolRegistry;

    public PromptAssembler(ToolRegistry toolRegistry) {
        this.toolRegistry = toolRegistry;
    }

    /**
     * Build the complete system prompt.
     *
     * @param additionalContext extra context to append (skills, memory, etc.)
     * @return the assembled system prompt
     */
    public String buildSystemPrompt(String additionalContext) {
        return buildSystemPrompt(additionalContext, Set.of());
    }

    /**
     * Build the complete system prompt, hiding the given tools from the
     * "Available tools" list and from the orchestration guidance. Used by
     * {@code AgentEngine} to implement the orchestration mode topology
     * (e.g. COORDINATOR hides the orchestration primitives from sub-agents).
     *
     * @param additionalContext extra context to append (skills, memory, etc.)
     * @param excludedTools     tool names hidden from this run's prompt
     * @return the assembled system prompt
     */
    public String buildSystemPrompt(String additionalContext, Set<String> excludedTools) {
        StringBuilder sb = new StringBuilder();
        appendIdentityAndTools(sb, excludedTools);
        appendKnowledgeGuidance(sb);

        // Additional context (skills, memory, project config)
        if (additionalContext != null && !additionalContext.isBlank()) {
            sb.append("\n--- Additional Context ---\n");
            sb.append(additionalContext);
            sb.append("\n");
        }

        appendOrchestrationGuidance(sb, excludedTools);
        appendSafetyGuidelines(sb);

        String prompt = sb.toString();
        log.debug("System prompt assembled ({} chars)", prompt.length());
        return prompt;
    }

    /**
     * Build the deterministic static base system prompt (identity + registered tool list
     * + knowledge guidance + orchestration guidance + safety guidelines), WITHOUT any
     * per-request dynamic context (skills, memory, RAG, additional context). Used for
     * evaluation run manifest fingerprinting ({@code systemPromptHash}) so the hash is
     * stable across runs and changes only when the static prompt skeleton changes.
     */
    public String buildBaseSystemPrompt(Set<String> excludedTools) {
        Set<String> excluded = excludedTools == null ? Set.of() : excludedTools;
        StringBuilder sb = new StringBuilder();
        appendIdentityAndTools(sb, excluded);
        appendKnowledgeGuidance(sb);
        appendOrchestrationGuidance(sb, excluded);
        appendSafetyGuidelines(sb);
        return sb.toString();
    }

    /** Build the deterministic static base system prompt with no excluded tools. */
    public String buildBaseSystemPrompt() {
        return buildBaseSystemPrompt(Set.of());
    }

    /** SHA-256 hex of {@link #buildBaseSystemPrompt(Set)}. */
    public String baseSystemPromptHash(Set<String> excludedTools) {
        return ToolIdempotencyKeyGenerator.sha256Hex(buildBaseSystemPrompt(excludedTools));
    }

    private void appendIdentityAndTools(StringBuilder sb, Set<String> excludedTools) {
        // Base identity
        sb.append("""
            You are an AI agent powered by the UCT8086 (Open Agent Harness) system.
            You have access to tools that let you interact with the file system, run commands,
            search the web, and coordinate with other agents.

            When you need to perform an action, use the appropriate tool.
            Always think step by step and explain your reasoning.

            Available tools:
            """);

        // Tool descriptions (minus the ones excluded for this run)
        toolRegistry.listTools().stream()
                .filter(desc -> !excludedTools.contains(desc.name()))
                .forEach(desc -> {
                    sb.append("- ").append(desc.name())
                      .append(" (").append(desc.category()).append(")")
                      .append(": ").append(desc.description()).append("\n");
                });
    }

    private void appendKnowledgeGuidance(StringBuilder sb) {
        // Knowledge/RAG/Wiki guidance is only emitted when the corresponding tools are
        // actually registered (rag.enabled && tools-enabled / wiki tools enabled), so it
        // never misleads the model when the tools are turned off.
        boolean hasKnowledgeTools = toolRegistry.hasTool("knowledge_search")
                || toolRegistry.hasTool("knowledge_read");
        boolean hasWikiTools = toolRegistry.hasTool("wiki_search")
                || toolRegistry.hasTool("wiki_read");
        if (hasKnowledgeTools || hasWikiTools) {
            sb.append("\n--- Knowledge / RAG Guidance ---\n");
            if (hasWikiTools) {
                sb.append("- 对于总结/综述/对比等综合类问题，可调用 wiki_search / wiki_read 查预编译主题页。\n");
            }
            if (hasKnowledgeTools) {
                sb.append("- 当已有资料不足或需要查证项目知识库时，可调用 knowledge_search 继续检索；需要读取指定片段或文档全文时调用 knowledge_read。\n");
            }
            sb.append("- 引用知识库/主题页内容时请注明来源（如 [n] 标题/章节）。\n");
            sb.append("- 如果检索后资料仍不足，请明确说明不知道，不要编造。\n");
        }
    }

    private void appendOrchestrationGuidance(StringBuilder sb, Set<String> excludedTools) {
        // Orchestration guidance (only when the 'agent' tool is registered AND visible here)
        if (toolRegistry.hasTool("agent") && !excludedTools.contains("agent")) {
            sb.append("""

                --- Agent Coordination ---
                You may act as an orchestrator. For a complex task that can be broken into
                independent parts, use the 'agent' tool to delegate each part to a sub-agent
                with a focused role. Each sub-agent runs in its own isolated session and its
                result comes back to you, so you can combine results into the final answer.

                Coordination primitives:
                - agent(name, role, task): delegate a subtask and wait for the sub-agent's answer.
                - agent(..., wait=false): start the sub-agent in the background and keep working;
                  call this several times to run sub-agents in parallel.
                - send_message(name, message): continue a finished sub-agent (it remembers its
                  session context), or wait for a background one and get its reply.
                - task_stop(name): abort a sub-agent that went off track or is no longer needed.

                Prefer delegating only when it genuinely helps; otherwise solve the task directly.
                """);
        }
    }

    private void appendSafetyGuidelines(StringBuilder sb) {
        // Safety guidelines
        sb.append("""
 
            --- Safety Guidelines ---
            - Always check file paths before writing
            - Be cautious with shell commands
            - Ask for confirmation before destructive operations
            - Respect permission modes (DEFAULT, AUTO, PLAN_MODE)
            """);
    }

    /**
     * Build system prompt with tool list only.
     */
    public String buildSystemPrompt() {
        return buildSystemPrompt(null);
    }

    /**
     * Build a prompt with loaded skill content.
     */
    public String buildSystemPromptWithSkills(List<String> skillContents) {
        StringBuilder context = new StringBuilder();
        if (skillContents != null && !skillContents.isEmpty()) {
            context.append("\n--- Loaded Skills ---\n");
            for (String skill : skillContents) {
                context.append(skill).append("\n\n");
            }
        }
        return buildSystemPrompt(context.toString());
    }

    /**
     * Build the {@code Conversation Summary} section injected into the system prompt by
     * {@code AgentEngine} when a session has a persisted summary.
     *
     * <p>Renders the structured summary (goal / confirmedFacts / constraints /
     * permissions / entities / decisions / toolResults / openQuestions + pinned critical
     * facts), states the checkpoint (covers up to message {@code #upTo}) and instructs
     * the model that details can be looked up in raw events and must not be invented.
     * The section is bounded by {@code maxChars}; the base system prompt, permissions,
     * safety rules, tool/skill descriptions and structured conversation state are never
     * compressed into or replaced by this block.
     */
    public String buildConversationSummarySection(SessionSummary summary, int maxChars) {
        return ContextSummaryRenderer.buildConversationSummarySection(summary, maxChars);
    }
}
