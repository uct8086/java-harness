package uct8086.ai.core.config;

import lombok.Getter;
import lombok.Setter;
import uct8086.ai.common.enums.PermissionMode;
import uct8086.ai.coordinator.OrchestrationMode;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Configuration properties for the harness.
 * Maps to OpenHarness's multi-layer config system.
 */
@Setter
@ConfigurationProperties(prefix = "uct8086.ai")
public class HarnessProperties {

    /** Permission mode for the agent */
    @Getter
    private PermissionMode permissionMode = PermissionMode.DEFAULT;

    /** Maximum number of agent loop iterations */
    @Getter
    private int maxTurns = 50;

    /** Maximum number of past messages to inject into the prompt as conversation history */
    @Getter
    private int maxHistoryMessages = 10;

    // ========== Query Rewrite (rule fast path + LLM fallback) ==========

    /** Whether the LLM fallback query rewriter is enabled. When false, only rule-based
     *  rewriting runs (the chat model is never called for rewriting). Default true. */
    @Getter
    private boolean rewriteLlmEnabled = true;

    /** Minimum confidence accepted from the LLM rewrite. Below this threshold the
     *  rewrite is not applied: the raw query and previous state are kept and a
     *  pendingClarify question is produced. Default 0.6. */
    @Getter
    private double rewriteConfidenceThreshold = 0.6;

    /** Number of recent history messages (user/assistant) passed to the LLM query
     *  rewriter. Default 6. */
    @Getter
    private int rewriteHistoryMessages = 6;

    /** MCP tool call request timeout in seconds. A slow/unresponsive MCP server will
     *  fail the call after this duration instead of blocking the agent loop. */
    @Getter
    private int mcpRequestTimeoutSeconds = 30;

    /** Whether to enable API retry with exponential backoff */
    private boolean retryEnabled = true;

    /** Maximum API retry attempts */
    private int maxRetries = 3;

    /** Initial retry delay in milliseconds */
    private long retryDelayMs = 1000;

    /** Whether to enable parallel tool execution */
    private boolean parallelToolExecution = true;

    /** Whether to enable context compression (auto-compact) */
    private boolean contextCompression = true;

    /** Token threshold for triggering context compression */
    private int compressionThreshold = 100000;

    /** System prompt template (null = use default) */
    @Getter
    private String systemPrompt;

    /** Model to use */
    @Getter
    private String model;

    /** Multi-agent orchestration settings (maps to OpenHarness's Coordinator Mode) */
    @Getter
    private final Orchestration orchestration = new Orchestration();

    // ========== Command sandbox (allow-list) ==========

    /** Whether to enforce a command allow-list for shell tools (e.g. bash). When enabled,
     *  only commands whose first token (executable name) is in {@link #commandAllowlist}
     *  are permitted; everything else is denied before the dangerous-command checks. */
    @Getter
    private boolean commandAllowlistEnabled = false;

    /** Comma-separated allow-list of executable names permitted for shell tools.
     *  Only consulted when {@link #commandAllowlistEnabled} is true. */
    @Getter
    private String commandAllowlist = "";

    /** Temperature for the model */
    @Getter
    private double temperature = 0.7;

    /** Working directory for file operations. Null until resolved at runtime (see {@link #getWorkingDirectory()}). */
    private String workingDirectory;

    /** Path to the memory file (MEMORY.md). Defaults to <workingDirectory>/.uct8086/MEMORY.md */
    @Getter
    private String memoryFile;

    // ========== Cost / Budget Alerting ==========

    /** Whether to enable cost alerting (warn when budget threshold exceeded) */
    @Getter
    private boolean costAlertEnabled = true;

    /** Warning threshold for session cost in CNY (yuan). Logs WARN when exceeded. Default 5.0 */
    @Getter
    private double sessionCostWarnThreshold = 5.0;

    /** Hard limit for session cost in CNY (yuan). Logs ERROR + throws if exceeded. 0 = disabled */
    @Getter
    private double sessionCostHardLimit = 0.0;

    /** Hard limit for a user's total accumulated cost in CNY (yuan). When exceeded, the
     *  user is circuit-broken (requests rejected). 0 = disabled */
    @Getter
    private double userCostHardLimit = 0.01;

    /** Warning threshold for total accumulated cost across all sessions in CNY. Default 100.0 */
    @Getter
    private double totalCostWarnThreshold = 100.0;

    /** Whether cost circuit breaker is enabled (reject requests when hard limits exceeded) */
    @Getter
    private boolean costBreakerEnabled = true;

    /** Input price per 1M tokens (USD). Overrides TokenUsage default */
    @Getter
    private Double inputPricePerM;

    /** Output price per 1M tokens (USD). Overrides TokenUsage default */
    @Getter
    private Double outputPricePerM;

    // Getters and Setters

    public String getWorkingDirectory() {
        // Resolve lazily so containerized deployments get the correct runtime cwd
        // rather than a value frozen at bean-instantiation time.
        return workingDirectory != null && !workingDirectory.isBlank()
                ? workingDirectory
                : System.getProperty("user.dir");
    }

    /**
     * Multi-agent orchestration settings. Maps to OpenHarness's Coordinator
     * Mode, which decides who holds the orchestration decision rights.
     */
    @Getter
    @Setter
    public static class Orchestration {
        /**
         * Orchestration topology:
         * LOCAL — single agent, orchestration tools are not registered;
         * COORDINATOR — star topology, only the main agent can spawn sub-agents;
         * SWARM — recursive topology, sub-agents can spawn further agents too.
         */
        private OrchestrationMode mode = OrchestrationMode.COORDINATOR;
    }

}
