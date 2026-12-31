package uct8086.ai.eval.service;

import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.core.prompt.PromptAssembler;
import uct8086.ai.core.tool.ToolIdempotencyKeyGenerator;
import uct8086.ai.core.tool.ToolRegistry;
import uct8086.ai.eval.grader.LlmJudgeGrader;
import uct8086.ai.eval.model.EvalCase;
import uct8086.ai.eval.model.EvalRunOverrides;
import uct8086.ai.eval.model.EvalSuite;
import uct8086.ai.eval.model.GateConfig;
import uct8086.ai.eval.model.GraderDescriptor;
import uct8086.ai.eval.model.RunManifest;
import uct8086.ai.mcp.service.McpConnectionManager;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Builds a sanitized Run Manifest (model/params, prompt/tool fingerprints, code/env
 * versions, grader versions, limits and config snapshot). API keys/tokens/passwords are
 * never included.
 *
 * <p>Version fingerprints (P2 phase A):
 * <ul>
 *   <li>{@code systemPromptHash}: SHA-256 of the deterministic static base system prompt
 *       skeleton from {@link PromptAssembler#buildBaseSystemPrompt(Set)} (never includes
 *       per-request skills/memory/RAG or the user message);</li>
 *   <li>{@code toolSchemasHash}: SHA-256 of available built-in + cached MCP tool
 *       descriptions and input schemas sorted by tool name;</li>
 *   <li>{@code promptVariant} / {@code systemPromptSuffix}: optional PE name and suffix
 *       text for reproducible prompt experiments (the stored suffix is normalized and
 *       secret-redacted; {@code systemPromptSuffixHash} is the SHA-256 of the normalized
 *       pre-redaction suffix).</li>
 * </ul>
 */
@Component
public class RunManifestBuilder {

    private static final String FALLBACK_MODEL = "unknown";
    private static final int MAX_SUFFIX_CHARS = 2000;

    private final HarnessProperties properties;
    private final Environment environment;
    private final PromptAssembler promptAssembler;
    private final ToolRegistry toolRegistry;
    private final McpConnectionManager mcpConnectionManager;
    private final EvalRedactor redactor = new EvalRedactor();

    @Autowired
    public RunManifestBuilder(HarnessProperties properties, Environment environment,
                              PromptAssembler promptAssembler, ToolRegistry toolRegistry,
                              McpConnectionManager mcpConnectionManager) {
        this.properties = properties;
        this.environment = environment;
        this.promptAssembler = promptAssembler;
        this.toolRegistry = toolRegistry;
        this.mcpConnectionManager = mcpConnectionManager;
    }

    /**
     * Backward-compatible / lightweight constructor. Uses a standalone ToolRegistry and
     * PromptAssembler (no MCP) so fingerprints are still deterministic for tests.
     */
    public RunManifestBuilder(HarnessProperties properties, Environment environment) {
        this(properties, environment, null, null, null);
    }

    public RunManifest build(EvalSuite suite, List<EvalCase> selectedCases, int epochs,
                             int plannedTrials, GateConfig gate, Long createdBy,
                             Instant startedAt, List<GraderDescriptor> graders) {
        return build(suite, selectedCases, epochs, plannedTrials, gate, createdBy, createdBy,
                startedAt, graders, EvalRunOverrides.empty());
    }

    public RunManifest build(EvalSuite suite, List<EvalCase> selectedCases, int epochs,
                             int plannedTrials, GateConfig gate, Long createdBy,
                             Long evalUserId, Instant startedAt, List<GraderDescriptor> graders) {
        return build(suite, selectedCases, epochs, plannedTrials, gate, createdBy, evalUserId,
                startedAt, graders, EvalRunOverrides.empty());
    }

    public RunManifest build(EvalSuite suite, List<EvalCase> selectedCases, int epochs,
                             int plannedTrials, GateConfig gate, Long createdBy,
                             Long evalUserId, Instant startedAt, List<GraderDescriptor> graders,
                             EvalRunOverrides overrides) {
        EvalRunOverrides effective = overrides == null ? EvalRunOverrides.empty() : overrides;
        Long effectiveEvalUserId = evalUserId != null ? evalUserId : createdBy;
        String agentModel = effective.agentModel() != null
                ? effective.agentModel() : resolveAgentModel();
        String judgeModel = effective.judgeModel() != null
                ? effective.judgeModel() : resolveJudgeModel(agentModel);
        double temperature = effective.temperature() != null
                ? effective.temperature() : properties.getTemperature();
        String judgeModelSource = effective.judgeModel() != null
                ? "run-override"
                : (properties.getEval().getJudgeModel() == null
                        || properties.getEval().getJudgeModel().isBlank()
                        ? "main-model-fallback" : "configured");
        Map<String, Object> snapshot = configSnapshot(judgeModel, judgeModelSource,
                effective, temperature);
        String systemPromptHash = resolveSystemPromptHash();
        String toolSchemasHash = resolveToolSchemasHash(effectiveEvalUserId);
        String normalizedSuffix = normalizeSuffix(effective.systemPromptSuffix());
        String suffixHash = normalizedSuffix == null ? null
                : ToolIdempotencyKeyGenerator.sha256Hex(normalizedSuffix);
        String storedSuffix = normalizedSuffix == null ? null
                : redactor.redact(normalizedSuffix).redactedText();
        String promptVariant = trimToNull(effective.promptVariant());
        return new RunManifest(
                suite.id(),
                suite.version(),
                suite.hash(),
                selectedCases.size(),
                epochs,
                plannedTrials,
                agentModel,
                temperature,
                judgeModel,
                LlmJudgeGrader.PROMPT_VERSION,
                appVersion(),
                envOrNull("GIT_COMMIT"),
                System.getProperty("java.version"),
                System.getProperty("os.name") + " " + System.getProperty("os.version"),
                graders,
                selectedCases.stream().map(EvalCase::id).toList(),
                properties.getEval().getConcurrency(),
                properties.getEval().getTrialTimeoutMs(),
                properties.getMaxTurns(),
                createdBy,
                effectiveEvalUserId,
                startedAt,
                null,
                gate,
                snapshot,
                systemPromptHash,
                toolSchemasHash,
                promptVariant,
                storedSuffix,
                suffixHash);
    }

    /** Deterministic SHA-256 of the static base system prompt skeleton, or null if unavailable. */
    public String resolveSystemPromptHash() {
        PromptAssembler assembler = effectivePromptAssembler();
        return assembler == null ? null : assembler.baseSystemPromptHash(Set.of());
    }

    /** Deterministic SHA-256 of built-in + cached MCP tool schemas sorted by name. */
    public String resolveToolSchemasHash(Long evalUserId) {
        ToolRegistry registry = effectiveToolRegistry();
        if (registry == null) {
            return null;
        }
        List<ToolRegistry.ToolSchemaEntry> extra = new ArrayList<>();
        if (mcpConnectionManager != null && evalUserId != null) {
            try {
                for (ToolCallback callback : mcpConnectionManager.getCachedToolCallbacks(evalUserId)) {
                    if (callback == null) {
                        continue;
                    }
                    ToolDefinition definition = callback.getToolDefinition();
                    if (definition == null || definition.name() == null || definition.name().isBlank()) {
                        continue;
                    }
                    extra.add(new ToolRegistry.ToolSchemaEntry(definition.name(),
                            definition.description(), definition.inputSchema()));
                }
            } catch (Exception ignored) {
                // Fingerprinting must never fail manifest creation or trigger MCP connects.
            }
        }
        return registry.toolSchemasHash(extra);
    }

    private PromptAssembler effectivePromptAssembler() {
        if (promptAssembler != null) {
            return promptAssembler;
        }
        return new PromptAssembler(effectiveToolRegistry());
    }

    private ToolRegistry effectiveToolRegistry() {
        if (toolRegistry != null) {
            return toolRegistry;
        }
        return new ToolRegistry();
    }

    public String resolveAgentModel() {
        if (properties.getModel() != null && !properties.getModel().isBlank()) {
            return properties.getModel().trim();
        }
        String fromEnv = envOrNull("spring.ai.openai.chat.options.model");
        if (fromEnv == null) {
            fromEnv = envOrNull("SPRING_AI_MODEL");
        }
        return fromEnv == null ? FALLBACK_MODEL : fromEnv.trim();
    }

    public String resolveJudgeModel(String agentModel) {
        String configured = properties.getEval().getJudgeModel();
        return configured != null && !configured.isBlank() ? configured.trim() : agentModel;
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String normalizeSuffix(String value) {
        String suffix = trimToNull(value);
        if (suffix == null) {
            return null;
        }
        return suffix.length() > MAX_SUFFIX_CHARS ? suffix.substring(0, MAX_SUFFIX_CHARS) : suffix;
    }

    private Map<String, Object> configSnapshot(String judgeModel, String judgeModelSource,
                                               EvalRunOverrides overrides, double temperature) {
        HarnessProperties.Eval eval = properties.getEval();
        Map<String, Object> root = new LinkedHashMap<>();
        Map<String, Object> conversation = new LinkedHashMap<>();
        conversation.put("enabled", properties.getConversation().isEnabled());
        conversation.put("llmEnabled", properties.getConversation().isLlmEnabled());
        conversation.put("llmModel", properties.getConversation().getLlmModel());
        conversation.put("temperature", properties.getConversation().getTemperature());
        conversation.put("maxTokens", properties.getConversation().getMaxTokens());
        conversation.put("timeoutMs", properties.getConversation().getTimeoutMs());
        conversation.put("confidenceThreshold", properties.getConversation().getConfidenceThreshold());
        conversation.put("historyMessages", properties.getConversation().getHistoryMessages());
        conversation.put("fastStandaloneSkip", properties.getConversation().isFastStandaloneSkip());
        conversation.put("retrievalSubjectEnrichment", properties.getConversation().isRetrievalSubjectEnrichment());
        root.put("conversation", conversation);

        Map<String, Object> memory = new LinkedHashMap<>();
        memory.put("enabled", properties.getMemory().isEnabled());
        memory.put("toolsEnabled", properties.getMemory().isToolsEnabled());
        memory.put("injectMaxChars", properties.getMemory().getInjectMaxChars());
        memory.put("injectTopK", properties.getMemory().getInjectTopK());
        memory.put("vectorSearchEnabled", properties.getMemory().isVectorSearchEnabled());
        root.put("memory", memory);

        Map<String, Object> rag = new LinkedHashMap<>();
        rag.put("enabled", properties.getRag().isEnabled());
        rag.put("toolsEnabled", properties.getRag().isToolsEnabled());
        rag.put("autoInjectEnabled", properties.getRag().isAutoInjectEnabled());
        rag.put("injectTopK", properties.getRag().getInjectTopK());
        rag.put("hybridEnabled", properties.getRag().isHybridEnabled());
        rag.put("rerankEnabled", properties.getRag().isRerankEnabled());
        rag.put("rerankModel", properties.getRag().getRerankModel());
        rag.put("wikiEnabled", properties.getRag().isWikiEnabled());
        root.put("rag", rag);

        Map<String, Object> observability = new LinkedHashMap<>();
        observability.put("enabled", properties.getObservability().isEnabled());
        observability.put("dbEnabled", properties.getObservability().isDbEnabled());
        observability.put("captureContent", properties.getObservability().isCaptureContent());
        observability.put("attrMaxChars", properties.getObservability().getAttrMaxChars());
        root.put("observability", observability);

        Map<String, Object> evalSnap = new LinkedHashMap<>();
        evalSnap.put("judgeEnabled", eval.isJudgeEnabled());
        evalSnap.put("judgeModel", judgeModel);
        evalSnap.put("judgeModelSource", judgeModelSource);
        evalSnap.put("judgeTimeoutMs", eval.getJudgeTimeoutMs());
        evalSnap.put("judgeMaxTokens", eval.getJudgeMaxTokens());
        evalSnap.put("judgePassThreshold", eval.getJudgePassThreshold());
        evalSnap.put("judgeMaxRetries", eval.getJudgeMaxRetries());
        evalSnap.put("bootstrapSamples", eval.getBootstrapSamples());
        evalSnap.put("bootstrapSeed", eval.getBootstrapSeed());
        evalSnap.put("autoBaseline", eval.isAutoBaseline());
        evalSnap.put("suiteDir", eval.getSuiteDir());
        evalSnap.put("evalUsername", eval.getEvalUsername());
        evalSnap.put("allowedUsernames", eval.getAllowedUsernames());
        evalSnap.put("keepWorkspace", eval.isKeepWorkspace());
        evalSnap.put("outcomeMaxFileBytes", eval.getOutcomeMaxFileBytes());
        evalSnap.put("outcomeMaxTotalBytes", eval.getOutcomeMaxTotalBytes());
        // Run-scoped overrides recorded in the snapshot for auditability (no secrets).
        Map<String, Object> runOverrides = new LinkedHashMap<>();
        runOverrides.put("agentModel", overrides.agentModel());
        runOverrides.put("temperature", overrides.temperature() != null
                ? overrides.temperature() : temperature);
        runOverrides.put("judgeModel", overrides.judgeModel());
        runOverrides.put("promptVariant", trimToNull(overrides.promptVariant()));
        runOverrides.put("systemPromptSuffix", overrides.systemPromptSuffix() == null ? null
                : redactor.redact(normalizeSuffix(overrides.systemPromptSuffix())).redactedText());
        evalSnap.put("runOverrides", runOverrides);
        // Deliberately no API keys/tokens/passwords.
        root.put("eval", evalSnap);
        root.put("orchestrationMode", properties.getOrchestration().getMode().name());
        root.put("permissionMode", properties.getPermissionMode().name());
        return root;
    }

    private String appVersion() {
        Package pkg = RunManifestBuilder.class.getPackage();
        if (pkg != null && pkg.getImplementationVersion() != null) {
            return pkg.getImplementationVersion();
        }
        String env = envOrNull("APP_VERSION");
        return env == null ? "1.0.0" : env;
    }

    private String envOrNull(String key) {
        if (environment == null || key == null) {
            return null;
        }
        try {
            String value = environment.getProperty(key);
            return value == null || value.isBlank() ? null : value;
        } catch (Exception e) {
            return null;
        }
    }
}
