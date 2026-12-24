package uct8086.ai.eval.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.List;

/** Loaded suite with computed hash and validation state. */
@JsonIgnoreProperties(ignoreUnknown = true)
public record EvalSuite(
        String id,
        int version,
        String name,
        String description,
        GateConfigPatch gate,
        List<EvalCase> cases,
        String hash,
        boolean valid,
        List<String> errors,
        String source
) {
    public EvalSuite {
        gate = gate == null ? GateConfigPatch.empty() : gate;
        cases = cases == null ? List.of() : List.copyOf(cases);
        errors = errors == null ? List.of() : List.copyOf(errors);
    }
}
