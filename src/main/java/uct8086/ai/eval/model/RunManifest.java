package uct8086.ai.eval.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Reproducibility manifest recorded for every run (sanitized config snapshot: never
 * includes API keys/passwords/tokens).
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record RunManifest(
        String suiteId,
        int suiteVersion,
        String suiteHash,
        int caseCount,
        int epochs,
        int plannedTrials,
        String agentModel,
        double temperature,
        String judgeModel,
        String judgePromptVersion,
        String appVersion,
        String gitCommit,
        String javaVersion,
        String os,
        List<GraderDescriptor> graders,
        List<String> caseIds,
        int concurrency,
        long trialTimeoutMs,
        int maxTurns,
        Long createdBy,
        Long evalUserId,
        Instant startedAt,
        Instant rescoredAt,
        GateConfig gate,
        Map<String, Object> configSnapshot,
        String systemPromptHash,
        String toolSchemasHash,
        String promptVariant,
        String systemPromptSuffix,
        String systemPromptSuffixHash
) {
    public RunManifest {
        graders = graders == null ? List.of() : List.copyOf(graders);
        caseIds = caseIds == null ? List.of() : List.copyOf(caseIds);
        configSnapshot = configSnapshot == null
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(configSnapshot));
    }

    /** Backward-compatible constructor (pre prompt/tool fingerprint manifest). */
    public RunManifest(String suiteId, int suiteVersion, String suiteHash, int caseCount, int epochs,
                       int plannedTrials, String agentModel, double temperature, String judgeModel,
                       String judgePromptVersion, String appVersion, String gitCommit,
                       String javaVersion, String os, List<GraderDescriptor> graders,
                       List<String> caseIds, int concurrency, long trialTimeoutMs, int maxTurns,
                       Long createdBy, Long evalUserId, Instant startedAt, Instant rescoredAt,
                       GateConfig gate, Map<String, Object> configSnapshot) {
        this(suiteId, suiteVersion, suiteHash, caseCount, epochs, plannedTrials, agentModel,
                temperature, judgeModel, judgePromptVersion, appVersion, gitCommit, javaVersion,
                os, graders, caseIds, concurrency, trialTimeoutMs, maxTurns, createdBy, evalUserId,
                startedAt, rescoredAt, gate, configSnapshot, null, null, null, null, null);
    }

    /** Backward-compatible constructor (pre-evalUserId manifest): evalUserId = createdBy. */
    public RunManifest(String suiteId, int suiteVersion, String suiteHash, int caseCount, int epochs,
                       int plannedTrials, String agentModel, double temperature, String judgeModel,
                       String judgePromptVersion, String appVersion, String gitCommit,
                       String javaVersion, String os, List<GraderDescriptor> graders,
                       List<String> caseIds, int concurrency, long trialTimeoutMs, int maxTurns,
                       Long createdBy, Instant startedAt, Instant rescoredAt, GateConfig gate,
                       Map<String, Object> configSnapshot) {
        this(suiteId, suiteVersion, suiteHash, caseCount, epochs, plannedTrials, agentModel,
                temperature, judgeModel, judgePromptVersion, appVersion, gitCommit, javaVersion,
                os, graders, caseIds, concurrency, trialTimeoutMs, maxTurns, createdBy, createdBy,
                startedAt, rescoredAt, gate, configSnapshot);
    }
}
