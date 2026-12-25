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
        String source,
        EvalFixture fixture,
        int customCaseCount,
        List<String> customCaseIds
) {
    public EvalSuite {
        gate = gate == null ? GateConfigPatch.empty() : gate;
        cases = cases == null ? List.of() : List.copyOf(cases);
        errors = errors == null ? List.of() : List.copyOf(errors);
        fixture = fixture == null ? EvalFixture.empty() : fixture;
        customCaseCount = Math.max(0, customCaseCount);
        customCaseIds = customCaseIds == null ? List.of() : List.copyOf(customCaseIds);
    }

    /** Backward-compatible constructor (pre-custom-case metadata): no custom cases. */
    public EvalSuite(String id, int version, String name, String description, GateConfigPatch gate,
                     List<EvalCase> cases, String hash, boolean valid, List<String> errors,
                     String source, EvalFixture fixture) {
        this(id, version, name, description, gate, cases, hash, valid, errors, source,
                fixture, 0, List.of());
    }

    /** Backward-compatible constructor (pre-fixture DSL): empty suite fixture. */
    public EvalSuite(String id, int version, String name, String description, GateConfigPatch gate,
                     List<EvalCase> cases, String hash, boolean valid, List<String> errors,
                     String source) {
        this(id, version, name, description, gate, cases, hash, valid, errors, source,
                EvalFixture.empty());
    }
}
