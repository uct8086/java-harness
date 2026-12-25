package uct8086.ai.eval.service;

import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.eval.grader.LlmJudgeGrader;
import uct8086.ai.eval.model.EvalCase;
import uct8086.ai.eval.model.EvalSuite;
import uct8086.ai.eval.model.GateConfig;
import uct8086.ai.eval.model.GraderDescriptor;
import uct8086.ai.eval.model.RunManifest;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Builds a sanitized Run Manifest (model/params, prompt/code/env versions, grader
 * versions, limits and config snapshot). API keys/tokens/passwords are never included.
 */
@Component
public class RunManifestBuilder {

    private static final String FALLBACK_MODEL = "unknown";

    private final HarnessProperties properties;
    private final Environment environment;

    public RunManifestBuilder(HarnessProperties properties, Environment environment) {
        this.properties = properties;
        this.environment = environment;
    }

    public RunManifest build(EvalSuite suite, List<EvalCase> selectedCases, int epochs,
                             int plannedTrials, GateConfig gate, Long createdBy,
                             Instant startedAt, List<GraderDescriptor> graders) {
        return build(suite, selectedCases, epochs, plannedTrials, gate, createdBy, createdBy,
                startedAt, graders);
    }

    public RunManifest build(EvalSuite suite, List<EvalCase> selectedCases, int epochs,
                             int plannedTrials, GateConfig gate, Long createdBy,
                             Long evalUserId, Instant startedAt, List<GraderDescriptor> graders) {
        String agentModel = resolveAgentModel();
        String judgeModel = resolveJudgeModel(agentModel);
        Map<String, Object> snapshot = configSnapshot(judgeModel);
        return new RunManifest(
                suite.id(),
                suite.version(),
                suite.hash(),
                selectedCases.size(),
                epochs,
                plannedTrials,
                agentModel,
                properties.getTemperature(),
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
                evalUserId != null ? evalUserId : createdBy,
                startedAt,
                null,
                gate,
                snapshot);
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

    private Map<String, Object> configSnapshot(String judgeModel) {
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
        evalSnap.put("judgeModelSource", eval.getJudgeModel() == null || eval.getJudgeModel().isBlank()
                ? "main-model-fallback" : "configured");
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
