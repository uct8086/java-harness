package uct8086.ai.core.config;

import lombok.Getter;
import lombok.Setter;
import java.util.List;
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

    /** Timeout for the LLM query rewrite call in milliseconds. On timeout the rewrite
     *  falls back to the rule result instead of blocking the chat request. Default 8000. */
    @Getter
    private long rewriteTimeoutMs = 8000;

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

    /** Long-term memory settings (v1). */
    @Getter
    private final Memory memory = new Memory();

    /** Skills settings (progressive disclosure + Skill Tree + retrieve/rerank). */
    @Getter
    private final Skills skills = new Skills();

    /** Knowledge base / RAG settings (unified retrieval + Agentic tools + LLM Wiki). */
    @Getter
    private final Rag rag = new Rag();

    /** Observability / full-flow trace settings. */
    @Getter
    private final Observability observability = new Observability();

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

    /**
     * Long-term memory configuration. Maps to {@code uct8086.ai.memory.*}; defaults match
     * the values documented in {@code application.yml} and {@code docs/memory.md}.
     */
    @Getter
    @Setter
    public static class Memory {

        /** Master switch for memory injection/consolidation/maintenance. */
        private boolean enabled = true;

        /** Whether the memory_save/memory_search/memory_forget tools are registered. */
        private boolean toolsEnabled = true;

        /** Hard character budget for the injected memory block. */
        private int injectMaxChars = 3500;

        /** Maximum relevant memories requested by the context builder. */
        private int injectTopK = 8;

        /** Default topK for memory_search / MemoryService.search. */
        private int searchTopK = 5;

        /** Upper bound for model-requested memory_search topK. */
        private int toolSearchMaxTopK = 20;

        /** Default importance (1-5) when a write omits it. */
        private int defaultImportance = 3;

        /** Whether same-user active entries with the same content hash are merged. */
        private boolean dedupeEnabled = true;

        /** Whether vector retrieval is attempted before the MySQL keyword fallback. */
        private boolean vectorSearchEnabled = true;

        /** Minimum new messages before scheduled consolidation runs for a user. */
        private int consolidationMinMessages = 4;

        /** Maximum messages fetched per consolidation run. */
        private int consolidationBatchSize = 200;

        /** Maximum transcript characters sent to the extraction LLM per run. */
        private int consolidationBatchChars = 10000;

        /** Redis consolidation lock TTL in seconds. */
        private int consolidationLockSeconds = 120;

        /** Cron for scheduled consolidation (also read by the @Scheduled placeholder). */
        private String consolidationCron = "0 0 * * * *";

        /** Whether periodic duplicate-maintenance runs. */
        private boolean maintenanceEnabled = true;

        /** Cron for scheduled memory maintenance. */
        private String maintenanceCron = "0 30 3 * * *";
    }

    /**
     * Skills configuration. Maps to {@code uct8086.ai.skills.*}; defaults match
     * the values documented in {@code application.yml} and {@code docs/skills.md}.
     */
    @Getter
    @Setter
    public static class Skills {

        /** Master switch for skill injection/routing (tools are also gated by tools-enabled). */
        private boolean enabled = true;

        /** Whether retrieval/tree routing is enabled. When false, a bounded static
         *  Skill Tree directory is injected without recall/rerank. */
        private boolean progressiveDisclosure = true;

        /** Whether skill_load / skill_search tools are registered. */
        private boolean toolsEnabled = true;

        /** Skill count at or below which the full Skill Tree directory is injected
         *  directly and LLM rerank is skipped. */
        private int autoInjectThreshold = 12;

        /** Hard character budget for the injected skill directory block. */
        private int maxIndexChars = 4000;

        /** Maximum number of skill entries shown in the injected directory. */
        private int maxSkillsInPrompt = 12;

        /** Maximum characters returned by skill_load (content truncated beyond this). */
        private int maxSkillContentChars = 12000;

        /** Coarse-recall Top-K candidates (keyword + optional embedding). */
        private int recallTopK = 10;

        /** Whether LLM rerank is enabled (still degrades if the LLM is unavailable). */
        private boolean rerankEnabled = true;

        /** Whether the LLM rerank call itself is enabled. */
        private boolean rerankLlmEnabled = true;

        /** Number of skills selected by LLM rerank. */
        private int rerankTopN = 5;

        /** Timeout for the LLM rerank call in milliseconds; on timeout recall order is used. */
        private long rerankTimeoutMs = 8000;

        /** Whether embedding similarity is attempted during coarse recall. */
        private boolean embeddingEnabled = true;

        /** Weight added to the cosine similarity in the hybrid recall score. */
        private double embeddingWeight = 2.0;

        /** Default topK for skill_search when omitted. */
        private int searchDefaultTopK = 5;

        /** Upper bound for model-requested skill_search topK. */
        private int toolSearchMaxTopK = 20;
    }

    /**
     * Knowledge base / RAG configuration. Maps to {@code uct8086.ai.rag.*}; defaults match
     * the values documented in {@code application.yml} and {@code docs/rag.md}.
     */
    @Getter
    @Setter
    public static class Rag {

        /** Master switch for RAG injection and knowledge_ / wiki_ agent tools. */
        private boolean enabled = true;

        /** Whether the knowledge_search / knowledge_read agent tools are registered. */
        private boolean toolsEnabled = true;

        /** Default visibility for ingested documents: shared or private. */
        private String defaultVisibility = "shared";

        /** PostgreSQL/pgvector table storing knowledge chunk vectors. */
        private String vectorTable = "knowledge_chunk_vec";

        /** Embedding dimensions (must match the embedding model; bge-m3 = 1024). */
        private int dimensions = 1024;

        /** Whether AgentEngine auto-injects relevant knowledge into the system prompt. */
        private boolean autoInjectEnabled = true;

        /** Hard character budget for the injected knowledge block. */
        private int injectMaxChars = 4000;

        /** Maximum knowledge hits injected into the system prompt. */
        private int injectTopK = 4;

        /** Candidate count requested from vector/sparse recall before fusion. */
        private int recallTopK = 20;

        /** Minimum vector similarity accepted (0.0 = accept all). */
        private double similarityThreshold = 0.0;

        /** Whether vector + sparse (FULLTEXT/LIKE) recall are fused with RRF. */
        private boolean hybridEnabled = true;

        /** Reciprocal rank fusion constant k. */
        private double rrfK = 60.0;

        /** Whether LLM rerank is enabled (still degrades to fused order on failure). */
        private boolean rerankEnabled = true;

        /** Whether the LLM rerank call itself is enabled. */
        private boolean rerankLlmEnabled = true;

        /** Number of candidates prioritized by LLM rerank. */
        private int rerankTopN = 4;

        /** Timeout for the LLM rerank call in milliseconds. */
        private long rerankTimeoutMs = 8000;

        /** Child chunk size in characters. */
        private int chunkSize = 800;

        /** Overlap between adjacent child chunks in characters. */
        private int chunkOverlap = 120;

        /** Whether Small-to-Big parent context expansion is enabled. */
        private boolean parentChunkEnabled = true;

        /** Maximum parent context chunk size in characters. */
        private int parentChunkSize = 2000;

        /** Maximum accepted document content length for ingest. */
        private int maxIngestChars = 200000;

        /** Upper bound for search/API topK. */
        private int maxTopK = 20;

        /** Default topK for search APIs / tools when omitted. */
        private int searchDefaultTopK = 5;

        /** Upper bound for model-requested knowledge_search topK. */
        private int toolSearchMaxTopK = 20;

        /** Maximum characters returned by knowledge_read / read API. */
        private int readMaxChars = 12000;

        /** Whether knowledge_search filters out chunk ids already consumed in the session. */
        private boolean consumedDedupEnabled = true;

        /** TTL in seconds for the per-session consumed chunk id set. */
        private int consumedTtlSeconds = 1800;

        /** Maximum chunk ids kept in the per-session consumed set. */
        private int consumedMaxIds = 200;

        /** Embedding model name recorded on chunks (optional). */
        private String embeddingModel = "bge-m3";

        /** Embedding version recorded on chunks (optional). */
        private String embeddingVersion = "1";

        /** Master switch for LLM Wiki (phase B). */
        private boolean wikiEnabled = true;

        /** Whether composite/summary queries route to active wiki pages first (phase B). */
        private boolean wikiFirstEnabled = true;

        /** Keywords indicating a synthesis/composite query eligible for wiki-first routing (phase B). */
        private List<String> wikiFirstKeywords = List.of(
                "总结", "综述", "概述", "主题", "对比", "比较", "演变", "发展", "关系", "区别",
                "有哪些观点", "梳理", "归纳", "概览", "全局", "整体", "历史");

        /** Whether wiki_search / wiki_read tools are registered (phase B). */
        private boolean wikiToolsEnabled = true;

        /** Default topK for wiki_search / wiki context lookup (phase B). */
        private int wikiSearchDefaultTopK = 3;

        /** Upper bound for wiki_search topK (phase B). */
        private int wikiSearchMaxTopK = 10;

        /** Maximum wiki pages injected per prompt (phase B). */
        private int wikiMaxPages = 1;

        /** Maximum wiki characters injected per prompt (phase B). */
        private int wikiMaxChars = 2500;

        /** Maximum chunks used to build one wiki page (phase B). */
        private int wikiBuildMaxChunks = 40;

        /** Maximum source characters sent to the wiki builder LLM (phase B). */
        private int wikiBuildMaxChars = 16000;

        /** Timeout for the wiki builder LLM call in milliseconds (phase B). */
        private long wikiBuildTimeoutMs = 30000;

        /** Whether stale wiki pages are rebuilt by a scheduled job (phase B). Default true. */
        private boolean wikiAutoRefreshEnabled = true;

        /** Cron for the optional stale-wiki refresh job (phase B). */
        private String wikiRefreshCron = "0 0 4 * * *";

        /** Maximum stale wiki pages rebuilt per scheduled refresh run (phase B). */
        private int wikiRefreshMaxPages = 5;

        /** CostTracker pseudo session for wiki build usage (phase B). */
        private String wikiBuildCostSession = "rag-wiki-build";

        /** CostTracker pseudo session for RAG rerank usage. */
        private String rerankCostSession = "rag-rerank";

        /** Default batch size scanned by legacy vector_store knowledge migration. */
        private int legacyMigrationBatchSize = 100;
    }

    /**
     * Observability / trace configuration. Maps to {@code uct8086.ai.observability.*}.
     * Trace events are written best-effort to {@code harness_trace_event}; failures never
     * block business requests.
     */
    @Getter
    @Setter
    public static class Observability {

        /** Master switch for trace recording. */
        private boolean enabled = true;

        /** Whether trace events are persisted to MySQL (false = context/MDC only). */
        private boolean dbEnabled = true;

        /** Whether query/answer previews are captured in attributes (truncated by attr-max-chars). */
        private boolean captureContent = true;

        /** Maximum characters kept for each string attribute value. */
        private int attrMaxChars = 2000;
    }

}
