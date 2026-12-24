package uct8086.ai.eval.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

@JsonIgnoreProperties(ignoreUnknown = true)
public record ConfidenceInterval(
        Double lower,
        Double upper,
        String method,
        Integer n
) {
}
