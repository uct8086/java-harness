package uct8086.ai.eval.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.List;

/** POST /api/eval/runs request body. */
@JsonIgnoreProperties(ignoreUnknown = true)
public record EvalRunRequest(
        String suiteId,
        Integer epochs,
        String name,
        String note,
        GateConfigPatch gateOverrides,
        String baselineRunId,
        List<String> caseIds,
        String agentModel,
        String judgeModel,
        Double temperature,
        String systemPromptSuffix,
        String promptVariant,
        String variantName
) {
    public EvalRunRequest {
        caseIds = caseIds == null ? List.of() : List.copyOf(caseIds);
    }

    /** Backward-compatible constructor (pre single-run override fields). */
    public EvalRunRequest(String suiteId, Integer epochs, String name, String note,
                          GateConfigPatch gateOverrides, String baselineRunId,
                          List<String> caseIds) {
        this(suiteId, epochs, name, note, gateOverrides, baselineRunId, caseIds,
                null, null, null, null, null, null);
    }
}
