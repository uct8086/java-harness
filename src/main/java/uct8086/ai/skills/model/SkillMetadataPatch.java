package uct8086.ai.skills.model;

import uct8086.ai.skills.service.SkillNormalizer;
import uct8086.ai.skills.service.SkillRegistry;

/**
 * Partial-update patch for a user-owned skill's metadata (category routing fields).
 *
 * <p>Patch semantics: every field is optional and {@code null} means "leave the
 * existing value unchanged". An explicit empty string is a real value and is
 * normalized by {@link SkillNormalizer}:
 * <ul>
 *   <li>{@code category} / {@code subcategory} → {@value Skill#UNCATEGORIZED};</li>
 *   <li>{@code whenNotToUse} → {@code null};</li>
 *   <li>{@code whenToUse} → falls back to the effective description;</li>
 *   <li>{@code description} → empty is allowed.</li>
 * </ul>
 * {@code name}, {@code content} and {@code metadata} are not part of this patch and
 * are always preserved by {@link SkillRegistry#updateMetadata}.
 */
public record SkillMetadataPatch(
        String description,
        String whenToUse,
        String whenNotToUse,
        String category,
        String subcategory
) {
    /** Patch that leaves every field unchanged (a safe no-op). */
    public static SkillMetadataPatch empty() {
        return new SkillMetadataPatch(null, null, null, null, null);
    }
}
