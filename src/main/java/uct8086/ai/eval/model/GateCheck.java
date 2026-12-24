package uct8086.ai.eval.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

@JsonIgnoreProperties(ignoreUnknown = true)
public record GateCheck(
        String name,
        Object threshold,
        Object actual,
        boolean passed,
        String message
) {
}
