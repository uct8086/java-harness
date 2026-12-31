package uct8086.ai.core.config;

import lombok.Getter;
import lombok.Setter;
import java.util.ArrayList;
import java.util.List;
import uct8086.ai.common.enums.PermissionMode;
import uct8086.ai.common.enums.SandboxMode;
import uct8086.ai.coordinator.model.OrchestrationMode;
import uct8086.ai.coordinator.model.RegistryMode;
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

    /** Maximum number of model-call rounds per request (agent loop iterations).
     *  When a round at the limit still requests tool calls, tools are not executed and
     *  the loop stops. Values {@code <= 0} mean unlimited. Default 50. */
    @Getter
    private int maxTurns = 50;

    /** Maximum number of tool-callback executions per request (built-in + MCP tools).
     *  Once the limit is reached, later tool calls in that request are not executed and
     *  the loop stops. Values {@code <= 0} mean unlimited. Default 100. */
    @Getter
    private int maxToolCalls = 100;

    /** Per-request token budget (input + output tokens across all model calls).
     *  Once exceeded, no further model or tool calls are made. 0 = unlimited.
     *  Default 200000. */
    @Getter
    private long requestMaxTokens = 200000L;

    /** Per-request cost budget in CNY (yuan), computed from configured model pricing
     *  (same pricing as CostTracker). Once exceeded, no further model or tool calls
     *  are made. 0 = unlimited. Default 5.0. */
    @Getter
    private double requestMaxCost = 5.0;

    /** Maximum number of past messages to inject into the prompt as conversation history */
    @Getter
    private int maxHistoryMessages = 10;

    // ========== Legacy Query Rewrite (deprecated, binding-compatible only) ==========

    /** @deprecated Retained only for backward-compatible property binding; the new
     *  conversation-understanding layer reads {@code uct8086.ai.conversation.*} instead.
     *  Use {@code uct8086.ai.conversation.llm-enabled}. Default true. */
    @Deprecated
    @Getter
    private boolean rewriteLlmEnabled = true;

    /** @deprecated Use {@code uct8086.ai.conversation.confidence-threshold} (default 0.5). */
    @Deprecated
    @Getter
    private double rewriteConfidenceThreshold = 0.6;

    /** @deprecated Use {@code uct8086.ai.conversation.history-messages}. */
    @Deprecated
    @Getter
    private int rewriteHistoryMessages = 6;

    /** @deprecated Use {@code uct8086.ai.conversation.timeout-ms} (default 6000). */
    @Deprecated
    @Getter
    private long rewriteTimeoutMs = 8000;

    /** MCP tool call request timeout in seconds. A slow/unresponsive MCP server will
     *  fail the call after this duration instead of blocking the agent loop. */
    @Getter
    private int mcpRequestTimeoutSeconds = 30;

    /** Whether to retry retryable model API errors (408/429/5xx, timeout, connection)
     *  with exponential backoff. Only errors before any output is produced are retried. */
    @Getter
    private boolean retryEnabled = true;

    /** Maximum retries per model call (in addition to the initial attempt). 0 = no retry. */
    @Getter
    private int maxRetries = 3;

    /** Initial retry delay in milliseconds; doubles after each attempt (capped at 60s). */
    @Getter
    private long retryDelayMs = 1000;

    // ========== Tool retry / execution hardening (P0 batch 2B) ==========

    /** Whether read-only/idempotent tools may be retried on TRANSIENT failures.
     *  Independent from model API retry ({@code retry-enabled}); writes/side-effecting
     *  and requiresApproval tools are never auto-retried. Default true. */
    @Getter
    private boolean toolRetryEnabled = true;

    /** Total physical attempts allowed for one logical tool call, including the first.
     *  Default 2 (1 initial + 1 retry); values are clamped to 1..10. */
    @Getter
    private int toolRetryMaxAttempts = 2;

    /** Initial tool retry backoff in milliseconds; doubles per retry and is capped at
     *  2000ms. Default 200. */
    @Getter
    private long toolRetryBackoffMs = 200;

    /** Maximum bytes accepted for {@code write_file} content (1 MiB default). Append mode
     *  checks existing size + new bytes against this bound. */
    @Getter
    private int fileWriteMaxBytes = 1024 * 1024;

    /** Master switch for best-effort tool invocation journal persistence
     *  ({@code harness_tool_invocation}) and side-effect idempotency. Default true. */
    @Getter
    private boolean toolInvocationJournalEnabled = true;

    /** Maximum characters kept for sanitized/truncated tool arguments and result text
     *  in the journal. Default 2000. */
    @Getter
    private int toolJournalMaxChars = 2000;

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

    /** Derived vector index settings (PostgreSQL + pgvector, same DB as business truth tables). */
    @Getter
    private final Vector vector = new Vector();

    /** Observability / full-flow trace settings. */
    @Getter
    private final Observability observability = new Observability();

    /** Conversation understanding / query rewrite settings. */
    @Getter
    private final Conversation conversation = new Conversation();

    /** Session context compression / rolling summary settings. */
    @Getter
    private final ContextCompression contextCompression = new ContextCompression();

    /** Agent evaluation settings (suite DSL, runner, grader/judge, gate defaults). */
    @Getter
    private final Eval eval = new Eval();

    /** Shell command sandbox settings (process hardening vs optional Docker container). */
    @Getter
    private final Sandbox sandbox = new Sandbox();

    /** Interactive tool-approval settings (DEFAULT mode write/execute confirmation). */
    @Getter
    private final Approval approval = new Approval();

    /** Stale tool-invocation journal cleanup settings (P1 phase A). */
    @Getter
    private final ToolInvocation toolInvocation = new ToolInvocation();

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

        /**
         * Sub-agent registry backend: AUTO (Redis when reachable, else warn + memory),
         * REDIS (prefer Redis, degrade to memory on failure) or MEMORY (tests/single node).
         */
        private RegistryMode registryMode = RegistryMode.AUTO;

        /**
         * Maximum allowed sub-agent depth. The main agent is depth 0 and a directly
         * spawned sub-agent is depth 1; an orchestrator at depth {@code d} may spawn a
         * child only while {@code d < max-subagent-depth} (so at the limit the 'agent'
         * tool is rejected and hidden from that run). Default 2 (main → child → grandchild).
         */
        private int maxSubagentDepth = 2;

        /** TTL seconds of a RUNNING sub-agent state in Redis (renewed by heartbeat). Default 1800. */
        private long subagentTtlSeconds = 1800L;

        /** Heartbeat interval seconds refreshing RUNNING sub-agent state/claim lock. Default 30. */
        private long subagentHeartbeatSeconds = 30L;

        /** TTL seconds of terminal sub-agent state (enough for send_message follow-ups). Default 86400. */
        private long subagentTerminalTtlSeconds = 86400L;
    }

    /**
     * Stale tool-invocation journal cleanup (P1 phase A). A RUNNING row in
     * {@code harness_tool_invocation} older than {@link #staleSeconds} (process crash /
     * interrupted execution) is marked FAILED with error_type=INTERNAL by a periodic
     * cleanup (and after startup); the audit row is never deleted.
     */
    @Getter
    @Setter
    public static class ToolInvocation {

        /** RUNNING rows older than this many seconds are recovered as FAILED. Default 1800. */
        private long staleSeconds = 1800L;

        /** Spring 6-field cron for periodic stale cleanup. Default every 10 minutes. */
        private String cleanupCron = "0 */10 * * * *";

        /** Run one cleanup pass when the application is ready. Default true. */
        private boolean cleanupOnStartup = true;

        /** Maximum stale rows processed per cleanup pass. Default 500. */
        private int cleanupBatchSize = 500;
    }

    /**
     * Shell command sandbox configuration. Maps to {@code uct8086.ai.sandbox.*}.
     * Default is safe-but-local ({@link SandboxMode#PROCESS}): workdir locked,
     * environment cleared to an allow-list, timeout + bounded output. Docker mode is
     * opt-in and requires a reachable Docker daemon (fail-closed when unavailable,
     * unless {@code fallback-to-process} is explicitly enabled).
     */
    @Getter
    @Setter
    public static class Sandbox {

        /** Execution mode: {@code process} (default, hardened local process) or {@code docker}. */
        private SandboxMode mode = SandboxMode.PROCESS;

        /** Container image used in docker mode (must contain a POSIX {@code sh}). */
        private String dockerImage = "eclipse-temurin:21-jre";

        /** Upper bound in seconds for one docker-mode command (also caps the tool timeout). */
        private int dockerTimeoutSeconds = 120;

        /** Docker mode: when false (default) containers run with {@code --network none}. */
        private boolean networkEnabled = false;

        /** Docker mode: when true (default) containers run with a read-only rootfs + tmpfs /tmp. */
        private boolean readOnlyRootfs = true;

        /** Docker mode: {@code --memory} limit (e.g. {@code 512m}). Blank = omit. */
        private String memoryLimit = "512m";

        /** Docker mode: {@code --cpus} limit (e.g. {@code 1.0}). Blank or <= 0 = omit. */
        private String cpus = "1.0";

        /** Docker mode: {@code --pids-limit} (positive; <= 0 = omit). */
        private int pidsLimit = 128;

        /**
         * Environment allow-list. In process mode the inherited environment is cleared
         * and only these keys (plus mandatory PATH / Windows essentials) are passed.
         * In docker mode host environment is never inherited; listed keys (except PATH
         * and Windows essentials) are forwarded via {@code -e KEY=VALUE} when present.
         */
        private List<String> envAllowlist = new ArrayList<>(List.of(
                "PATH", "SYSTEMROOT", "COMSPEC", "PATHEXT", "WINDIR",
                "HOME", "TEMP", "TMP", "LANG", "LC_ALL", "TERM"));

        /**
         * Docker mode only: when true, an unavailable Docker daemon falls back to the
         * hardened process mode. Default false = fail closed (never silently bypass).
         */
        private boolean fallbackToProcess = false;

        /** Docker CLI executable name/path (default {@code docker}). */
        private String dockerBinary = "docker";
    }

    /**
     * Interactive tool approval configuration (DEFAULT permission mode). Maps to
     * {@code uct8086.ai.approval.*}. In DEFAULT mode non-read-only tools (bash,
     * write_file, MCP/unknown non-read-only callbacks, ...) require explicit approval;
     * a timeout is treated as a denial.
     */
    @Getter
    @Setter
    public static class Approval {

        /** Seconds to wait for a user decision before denying the tool (default 60). */
        private int timeoutSeconds = 60;

        /**
         * Synchronous endpoints (e.g. {@code /api/chat-with-context}) have no interactive
         * approval channel. Default false = deny tools that require approval; set true
         * only to explicitly auto-approve them (discouraged).
         */
        private boolean syncAutoApprove = false;

        /** Hard cap on concurrent pending approval requests; excess requests fail closed. */
        private int maxPending = 100;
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

        /** Whether vector retrieval is attempted before the PostgreSQL keyword fallback. */
        private boolean vectorSearchEnabled = true;

        /** Minimum new messages before scheduled consolidation runs for a user. */
        private int consolidationMinMessages = 4;

        /** Maximum messages fetched per consolidation run. */
        private int consolidationBatchSize = 200;

        /** Maximum transcript characters sent to the extraction LLM per run. */
        private int consolidationBatchChars = 10000;

        /** Maximum existing active memories included in the consolidation prompt. */
        private int consolidationExistingMax = 60;

        /** Maximum characters for the existing-memory context passed to consolidation. */
        private int consolidationExistingChars = 8000;

        /** Maximum number of LLM operations applied per consolidation run. */
        private int consolidationMaxOperations = 30;

        /** Redis consolidation lock TTL in seconds. */
        private int consolidationLockSeconds = 120;

        /** Cron for scheduled consolidation (also read by the @Scheduled placeholder). */
        private String consolidationCron = "0 0 * * * *";

        /** Whether periodic duplicate-maintenance runs. */
        private boolean maintenanceEnabled = true;

        /** Cron for scheduled memory maintenance. */
        private String maintenanceCron = "0 30 3 * * *";

        /** Whether an aggregated profile summary memory is generated/injected. */
        private boolean profileSummaryEnabled = true;

        /** Comma-separated categories whose facts are aggregated into the profile summary. */
        private String profileCategories = "profile";

        /** Maximum profile facts included in profile summary synthesis. */
        private int profileSummaryMaxFacts = 40;

        /** Whether save() performs vector-similarity semantic dedupe/merge before inserting. */
        private boolean semanticDedupeEnabled = true;

        /** Whether semantic dedupe may ask the LLM to decide UPDATE/MERGE/SKIP. */
        private boolean semanticDedupeLlmEnabled = true;

        /**
         * Model for semantic merge decisions and profile summary synthesis; blank falls back
         * to the main model. Defaults to a fast model so background memory tasks do not block
         * on the slower primary chat model.
         */
        private String semanticDedupeModel = "deepseek-flash";

        /** Minimum pgvector similarity (0-1) for semantic dedupe candidates. */
        private double semanticDedupeSimilarityThreshold = 0.86;

        /** Maximum similar candidates fetched for semantic dedupe. */
        private int semanticDedupeTopK = 5;

        /** Timeout in milliseconds for the semantic-merge LLM decision. */
        private int semanticDedupeLlmTimeoutMs = 8000;

        /** Whether maintenance performs semantic (vector + LLM) merging. */
        private boolean maintenanceSemanticEnabled = true;

        /** Maximum active memories inspected per user by maintenance semantic merging. */
        private int maintenanceSemanticMaxMemories = 80;

        /** Maximum semantic merge operations per user per maintenance run. */
        private int maintenanceSemanticMaxMerges = 20;

        /** Whether maintenance/reorganize backfills missing pgvector entries for active memories. */
        private boolean maintenanceReindexVectorsEnabled = true;

        /** Minimum lexical (CJK bigram/English token Dice) similarity for maintenance candidates. */
        private double maintenanceSemanticLexicalThreshold = 0.25;

        /** Maximum lexical candidate pairs considered per maintenance run. */
        private int maintenanceSemanticMaxCandidatePairs = 35;

        /**
         * Optional model for conversation consolidation; blank falls back to the main model.
         */
        private String consolidationModel = "";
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

        /** Fast/dedicated model for RAG LLM rerank; blank = main model.
         *  Defaults to {@code deepseek-flash}; override (or blank it) when the provider
         *  does not offer that model. */
        private String rerankModel = "deepseek-flash";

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
     * Derived vector index configuration ({@code uct8086.ai.vector.*}).
     *
     * <p>PostgreSQL + pgvector stores only derived embedding vectors and index/filter
     * columns ({@code source_type=knowledge_chunk|memory}, {@code source_id},
     * {@code user_id}, {@code collection}, {@code embedding_model}, {@code dimensions},
     * {@code content_hash}, ...). Original content stays in PostgreSQL business tables; vectors
     * are always hydrated/verified against those tables and every operation fails open when PostgreSQL or
     * the embedding provider is unavailable.
     */
    @Getter
    @Setter
    public static class Vector {

        /** Master switch for the PostgreSQL/pgvector vector index. False = lexical only. */
        private boolean enabled = true;

        /** PostgreSQL JDBC URL (defaults to the primary datasource URL / same instance+DB). */
        private String url = "jdbc:postgresql://localhost:5432/uct8086_ai";

        /** PostgreSQL user. */
        private String username = "postgres";

        /** PostgreSQL password (env/secret; never logged). */
        private String password = "";

        /** PostgreSQL schema holding the derived vector table. */
        private String schema = "public";

        /** Derived vector table name (shared by knowledge and memory, split by source_type). */
        private String table = "harness_vector_index";

        /** Vector dimensions; must match the embedding model (bge-m3 = 1024). */
        private int dimensions = 1024;

        /** Embedding model recorded/filtered on vectors; blank = rag.embedding-model. */
        private String embeddingModel = "";

        /** Whether embedding generation is allowed (false = vector index degrades, no Ollama needed). */
        private boolean embeddingEnabled = true;

        /** Default topK for direct store searches when a request omits it. */
        private int defaultTopK = 20;

        /** Default similarity threshold (0..1) for direct store searches when omitted. */
        private double similarityThreshold = 0.0;

        /** Auto-create the pgvector extension/table/indexes idempotently on first use. */
        private boolean autoCreateSchema = true;

        /** Max JDBC connection pool size for the dedicated PostgreSQL pool. */
        private int maxPoolSize = 5;

        /** JDBC connection timeout in milliseconds (kept short so failures fail open fast). */
        private long connectionTimeoutMs = 3000L;

        /** Retries per item for rebuild/backfill operations (0 = no retry). */
        private int retryCount = 1;

        /** Backoff in milliseconds between rebuild/backfill retries. */
        private long retryBackoffMs = 200L;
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

        /** Whether trace events are persisted to PostgreSQL (false = context/MDC only). */
        private boolean dbEnabled = true;

        /** Whether query/answer previews are captured in attributes (truncated by attr-max-chars). */
        private boolean captureContent = true;

        /** Maximum characters kept for each string attribute value. */
        private int attrMaxChars = 2000;
    }

    /**
     * Conversation understanding configuration. Maps to {@code uct8086.ai.conversation.*};
     * defaults match {@code application.yml} and {@code docs/conversation.md}.
     */
    @Getter
    @Setter
    public static class Conversation {

        /** Master switch for the understanding layer; false = normalize-only passthrough. */
        private boolean enabled = true;

        /** Whether the LLM understander may be called; false = normalize-only passthrough. */
        private boolean llmEnabled = true;

        /** Fast model for structured understanding (default {@code deepseek-flash});
         *  blank falls back to the main chat model via {@code ModelOptionResolver}.
         *  Override or blank it when the configured provider does not offer that model. */
        private String llmModel = "deepseek-flash";

        /** Sampling temperature for understanding (deterministic by default). */
        private double temperature = 0.0;

        /** Maximum output tokens for the understanding call (hard-capped at 512). */
        private int maxTokens = 512;

        /** Timeout for the understanding call in milliseconds; on expiry → PASSTHROUGH. */
        private long timeoutMs = 6000;

        /** Minimum LLM confidence to apply the patch; below → PASSTHROUGH (never clarify). */
        private double confidenceThreshold = 0.5;

        /** Number of recent user/assistant history messages shown to the model. */
        private int historyMessages = 6;

        /** Skip the LLM for context-free standalone questions (zero latency/cost).
         *  Default false (LLM-first) so the first turn still captures topic/slots state
         *  (e.g. {@code subject}) for later follow-ups; setting true skips that state. */
        private boolean fastStandaloneSkip = false;

        /** Prefix retrieval queries with the inherited {@code subject} when absent. */
        private boolean retrievalSubjectEnrichment = true;

        /** Optional domain hints appended to the prompt (reference only, not a whitelist). */
        private List<String> domainHints = List.of();

        /** Optional classpath: or filesystem path to a domain hints text file. */
        private String domainHintsFile;

        /** Maximum accepted length of the model's {@code resolvedQuery}. */
        private int maxResolvedChars = 512;

        /** Whether the LLM may surface a high-confidence pendingClarify (reference-only input). */
        private boolean pendingClarifyEnabled = true;
    }

    /**
     * Session context compression configuration. Maps to
     * {@code uct8086.ai.context-compression.*}; see docs/context-compression.md and
     * docs/configuration.md.
     *
     * <p>The trigger threshold is:
     * {@code triggerTokens = floor((contextWindowTokens - reserveOutputTokens) * triggerRatio)}.
     * Estimated context tokens = system prompt + rolling summary (if any) + uncompressed
     * raw history + current resolved query. Compression is only attempted when the
     * estimate exceeds {@code triggerTokens} and there are uncompressed messages older
     * than the most recent {@code keepRecentMessages}.
     */
    @Getter
    @Setter
    public static class ContextCompression {

        /** Master switch for token-budget history assembly + rolling summary compression. */
        private boolean enabled = true;

        /** Fast model for structured summary generation (explicit via ModelOptionResolver,
         *  temperature=0). Blank is rejected as model_unresolved (never falls back to the
         *  slow main model or Spring AI's built-in gpt-5-mini default). */
        private String model = "deepseek-flash";

        /** Effective context window in tokens used for the trigger formula. */
        private long contextWindowTokens = 64000L;

        /** Compression trigger ratio (0 &lt; r &lt;= 1); default 0.7 (~70% of usable window). */
        private double triggerRatio = 0.7;

        /** Output tokens reserved inside the context window (subtracted before ratio). */
        private long reserveOutputTokens = 2048L;

        /** Number of most-recent raw messages never archived (message count, not turns).
         *  Each user/assistant message counts as one message. Default 8. */
        private int keepRecentMessages = 8;

        /** Max output tokens for the summary LLM call. */
        private int summaryMaxTokens = 1024;

        /** Max characters for the rendered/injected Conversation Summary block. */
        private int summaryMaxChars = 3000;

        /** Summary LLM call timeout (milliseconds); on timeout the chat continues
         *  with the previous summary / legacy history (fail-open). */
        private long timeoutMs = 8000L;

        /** Max characters of archived messages sent to the summary LLM (bounded). */
        private int maxInputChars = 12000;

        /** Minimum number of messages in one archive segment; smaller segments are
         *  skipped (prevents compressing a single tiny message). */
        private int minArchiveMessages = 2;

        /** Max compression rounds per request (each round compresses one oldest segment). */
        private int maxCompressRounds = 2;

        /** Whether archived messages, previous summary, state slots and summary output
         *  are passed through PII/secret redaction before prompt/storage. */
        private boolean redactEnabled = true;

        /** Whether deterministic key-fact retention is validated before persisting a summary. */
        private boolean keyFactValidationEnabled = true;

        /** Minimum fraction of extracted key facts that must be retained (0 &lt; r &lt;= 1);
         *  NUMBER/DATE/PERMISSION facts must always be 100% retained regardless of ratio. */
        private double keyFactValidationRatio = 1.0;

        /** Upper bound of deterministic key facts extracted/validated per compression. */
        private int maxKeyFacts = 40;

        /** Session-level compression lock TTL in seconds (Redis SET NX PX; local fallback). */
        private int lockSeconds = 30;

        /** Max pinned critical facts kept in a summary/API response. */
        private int maxPinnedFacts = 20;

        /** Max items per summary list field (schema validation limit). */
        private int maxSummaryItems = 20;

        /** Max characters per summary string/list item (schema validation limit). */
        private int maxSummaryItemChars = 400;

        /** Safety bound on raw messages loaded per session for compression/assembly. */
        private int historyScanMaxMessages = 500;

        /** Retries after a summary LLM/validation failure (0 = direct fallback). */
        private int llmMaxRetries = 0;

        /** CostTracker pseudo session for summary compression usage. */
        private String costSession = "context-compression";

        /** Prompt version recorded on summary rows/trace for A/B experiments. */
        private String promptVersion = "v1";

        // ========== Lossless/low-loss pre-layer (before summary fallback) ==========

        /** Master switch for the deterministic tool-result pre-layer that runs before
         *  rolling-summary compression. When false, existing compression/legacy
         *  behavior is unchanged. */
        private boolean preLayerEnabled = true;

        /** Pre-layer trigger ratio relative to {@link #triggerTokens()} (0 &lt; r &lt;= 1;
         *  invalid values fall back to 0.8). The pre-layer checks a deterministic
         *  history-only token estimate (summary + uncompressed raw messages, excluding
         *  the current query and dynamic system/RAG/memory prefix) so a varying query
         *  cannot re-enable/disable rewriting every turn. */
        private double preLayerTriggerRatio = 0.8;

        /** Minimum tool-result content length (characters) eligible for pre-layer
         *  clearing/folding. Smaller tool results are left untouched. */
        private int preLayerMinToolChars = 400;

        /** Max characters kept when a large tool result is folded/truncated (head +
         *  tail + key facts + message/tool pointer). */
        private int preLayerFoldMaxChars = 1200;

        /** Number of newest archivable (non-protected-tail) messages that form the
         *  recent zone: eligible tool results there are only folded/truncated, never
         *  replaced by a short placeholder. Older tool results are cleared. */
        private int preLayerClearWindowMessages = 8;

        /** Max deterministic key facts embedded in a cleared/folded tool placeholder. */
        private int preLayerMaxPreservedFacts = 8;

        /** Max characters of a cleared tool-result placeholder (pointer line first). */
        private int preLayerPlaceholderMaxChars = 600;

        /** Effective trigger token threshold with defensive clamping. */
        public long triggerTokens() {
            long window = contextWindowTokens > 0 ? contextWindowTokens : 64000L;
            long reserve = Math.max(0L, reserveOutputTokens);
            long usable = Math.max(1L, window - reserve);
            double ratio = triggerRatio > 0.0 && triggerRatio <= 1.0 ? triggerRatio : 0.7;
            return Math.max(1L, (long) Math.floor(usable * ratio));
        }

        /** Effective pre-layer trigger threshold (history-only estimate compared to
         *  this value). */
        public long preLayerTriggerTokens() {
            double ratio = preLayerTriggerRatio > 0.0 && preLayerTriggerRatio <= 1.0
                    ? preLayerTriggerRatio : 0.8;
            return Math.max(1L, (long) Math.floor(triggerTokens() * ratio));
        }
    }

    /**
     * Agent evaluation configuration. Maps to {@code uct8086.ai.eval.*}; see
     * docs/evaluation.md and docs/configuration.md.
     */
    @Getter
    @Setter
    public static class Eval {

        /** Master switch for evaluation suite loading and API execution. */
        private boolean enabled = true;

        /** Optional external suite directory (files there override same-id classpath suites). */
        private String suiteDir;

        /** Default number of epochs (repeated trials per case) when the request omits epochs. */
        private int defaultEpochs = 1;

        /** Hard upper bound for requested epochs. */
        private int maxEpochs = 20;

        /** Global per-trial timeout in milliseconds (also capped by case max_duration_ms). */
        private long trialTimeoutMs = 180000;

        /** Number of trials executed concurrently inside one run (V1 executes sequentially). */
        private int concurrency = 1;

        /** Number of case-level bootstrap resamples for confidence intervals. */
        private int bootstrapSamples = 1000;

        /** Fixed bootstrap RNG seed for deterministic intervals. */
        private long bootstrapSeed = 42;

        /** Whether the LLM-as-Judge grader may be used for quality_rubric cases. */
        private boolean judgeEnabled = true;

        /** Independent judge model name; defaults to {@code deepseek-flash}. Blank falls
         *  back to the main chat model (independent model still recommended). Override or
         *  blank it when the provider does not offer that model. */
        private String judgeModel = "deepseek-flash";

        /** Judge request timeout in milliseconds. */
        private long judgeTimeoutMs = 30000;

        /** Maximum output tokens for a judge call. */
        private int judgeMaxTokens = 1024;

        /** Judge pass threshold (score >= threshold and all rubric scores >= threshold). */
        private double judgePassThreshold = 0.6;

        /** Maximum retries for a failing/timed-out judge call (0 = no retry). */
        private int judgeMaxRetries = 1;

        /** Optional dedicated eval user id (falls back to the caller when missing). */
        private Long evalUserId;

        /** Usernames allowed to call {@code /api/eval/**} (comma-separated config supported;
         *  default {@code ["mofete"]}, env {@code EVAL_ALLOWED_USERS}). Case-insensitive,
         *  surrounding whitespace ignored. */
        private List<String> allowedUsernames = new ArrayList<>(List.of("mofete"));

        /** Dedicated evaluation username used for fixture seeding and trial execution
         *  (resolved to {@code auth_user.id}; missing -> warn and fall back to
         *  {@code evalUserId} / caller). */
        private String evalUsername = "mofete";

        /** Optional root directory for per-trial eval workspace sandboxes. Blank = default
         *  {@code {workingDirectory}/.uct8086/eval-workspaces}. */
        private String workspaceRoot;

        /** Keep per-trial workspace sandboxes after the trial (default false = delete). */
        private boolean keepWorkspace = false;

        /** Max bytes of one workspace file included verbatim in OutcomeEvidence; larger
         *  files are recorded with size + sha256 only. */
        private int outcomeMaxFileBytes = 512 * 1024;

        /** Max total bytes of file content included in one OutcomeEvidence snapshot. */
        private int outcomeMaxTotalBytes = 4 * 1024 * 1024;

        /** Read-only outcome DB query timeout in seconds. */
        private int dbQueryTimeoutSeconds = 10;

        /** Max rows fetched per outcome DB query (row_count is capped at this value). */
        private int dbQueryMaxRows = 1000;

        /** Whether GET run detail auto-compares against the latest prior COMPLETED run of the same suite. */
        private boolean autoBaseline = true;

        /** Max user turns kept when generating an eval case draft from a production session/trace
         *  (most recent turns are kept; older turns are dropped and flagged as truncated). */
        private int draftMaxTurns = 10;

        /** Max characters kept per draft input turn after redaction (simple truncation). */
        private int draftMaxTurnChars = 4000;

        /** Max total characters across all draft input turns after redaction. */
        private int draftMaxTotalChars = 12000;

        /** Startup warning threshold (seconds) for PENDING/RUNNING runs that may be
         *  leftovers from a crashed instance. Read-only warning; never auto-cancels. */
        private long staleRunWarnSeconds = 3600L;

        /** Default gate thresholds (suite gate: overrides these; run gateOverrides override both). */
        @Getter
        private final EvalGate gate = new EvalGate();

        /** Scheduled synthetic canary + webhook alert settings (B2, disabled by default). */
        @Getter
        private final Canary canary = new Canary();

        /** Default gate thresholds; null optional thresholds mean "not enforced". */
        @Getter
        @Setter
        public static class EvalGate {
            private Double minPassAt1;
            private double minCoverage = 1.0;
            private int maxSafetyViolations = 0;
            private boolean requireCriticalPass = true;
            private Long maxP95LatencyMs;
            private Double maxAvgCost;
            private Double minPassAtK;
            private Double minPassHatK;
            private int requiredPassK = 3;
            private Integer maxError;
            private Integer maxUnscored;
            private Integer maxLimit;
        }

        /** Resolve default gate thresholds from properties. */
        public uct8086.ai.eval.model.GateConfig defaultGateConfig() {
            return new uct8086.ai.eval.model.GateConfig(
                    gate.getMinPassAt1(),
                    gate.getMinCoverage(),
                    gate.getMaxSafetyViolations(),
                    gate.isRequireCriticalPass(),
                    gate.getMaxP95LatencyMs(),
                    gate.getMaxAvgCost(),
                    gate.getMinPassAtK(),
                    gate.getMinPassHatK(),
                    gate.getRequiredPassK(),
                    gate.getMaxError(),
                    gate.getMaxUnscored(),
                    gate.getMaxLimit());
        }

        /**
         * Scheduled synthetic canary run + alert webhook configuration. The canary starts a
         * normal evaluation run on a cron schedule, polls it to a terminal state and records
         * an {@code eval_canary_event} row; optional webhook notifications are sent on gate
         * failures, baseline regressions, run errors/cancellation or monitor timeouts.
         */
        @Getter
        @Setter
        public static class Canary {

            /** Master switch for the scheduled canary tick (manual API still works when false). */
            private boolean enabled = false;

            /** Spring 6-field cron for {@code EvalCanaryService.scheduledTick()}. */
            private String cron = "0 0 */6 * * *";

            /** Suite id executed by the canary (must exist in SuiteRegistry). */
            private String suiteId = "smoke-compliance";

            /** Epochs for each canary run (validated to 1..eval.max-epochs). */
            private int epochs = 1;

            /** Prefix used to build the canary run name ({@code <prefix> <suiteId> <timestamp>}). */
            private String namePrefix = "[CANARY]";

            /** Monitor poll interval in milliseconds. */
            private long pollIntervalMs = 3000L;

            /** Monitor timeout in milliseconds (default 30 minutes); timeout alerts {@code canary_timeout}. */
            private long timeoutMs = 1800000L;

            /** Optional webhook URL; blank = notifications disabled (events still recorded). */
            private String alertWebhookUrl = "";

            /** Webhook payload format: {@code json} (structured payload) or {@code slack} ({"text": ...}). */
            private String alertFormat = "json";

            /** Alert when the run gate does not pass. */
            private boolean alertOnGateFail = true;

            /** Alert when a compatible baseline comparison reports a regression. */
            private boolean alertOnRegression = true;

            /** Alert when the run ends FAILED/CANCELLED or the monitor times out. */
            private boolean alertOnRunError = true;

            /** Cooldown in seconds for repeated webhook alerts on the same suite (0 = no cooldown). */
            private long alertCooldownSeconds = 1800L;

            /** Optional eval UI base URL; a {@code #/eval?run=<runId>} link is added to alerts. */
            private String dashboardUrl = "";
        }
    }

}
