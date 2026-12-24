package uct8086.ai.eval.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.List;

@JsonIgnoreProperties(ignoreUnknown = true)
public record GateResult(
        boolean passed,
        List<String> reasons,
        List<GateCheck> checks,
        GateConfig config
) {
    public GateResult {
        reasons = reasons == null ? List.of() : List.copyOf(reasons);
        checks = checks == null ? List.of() : List.copyOf(checks);
    }
}
