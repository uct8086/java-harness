package uct8086.ai.skills.model;

import java.util.List;
import java.util.Map;

/**
 * Result of skill routing for one user turn: the selected candidate skills,
 * the routing mode (for logging/diagnostics) and the budget-bounded directory
 * text injected into the system prompt (never full skill contents).
 */
public record SkillRoutingResult(
        List<Skill> selectedSkills,
        int totalSkills,
        String mode,
        String promptText,
        Map<String, String> rerankReasons
) {
    public SkillRoutingResult {
        selectedSkills = selectedSkills == null ? List.of() : List.copyOf(selectedSkills);
        rerankReasons = rerankReasons == null ? Map.of() : Map.copyOf(rerankReasons);
        promptText = promptText == null ? "" : promptText;
        mode = mode == null ? "" : mode;
    }

    public boolean isEmpty() {
        return selectedSkills.isEmpty() && promptText.isBlank();
    }
}
