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
        Instant startedAt,
        Instant rescoredAt,
        GateConfig gate,
        Map<String, Object> configSnapshot
) {
    public RunManifest {
        graders = graders == null ? List.of() : List.copyOf(graders);
        caseIds = caseIds == null ? List.of() : List.copyOf(caseIds);
        configSnapshot = configSnapshot == null
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(configSnapshot));
    }
}
