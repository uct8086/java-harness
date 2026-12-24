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
        List<String> caseIds
) {
    public EvalRunRequest {
        caseIds = caseIds == null ? List.of() : List.copyOf(caseIds);
    }
}
