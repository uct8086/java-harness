package uct8086.ai.skills.model;

/**
 * Raised when a user-owned skill does not exist for the current user
 * (or belongs to another user). Mapped to HTTP 404 by the global exception handler.
 */
public class SkillNotFoundException extends RuntimeException {

    public SkillNotFoundException(String message) {
        super(message);
    }
}
