package uct8086.ai.skills.model;

import java.nio.file.Path;
import java.util.Map;

/**
 * Represents a loaded skill.
 * Maps to OpenHarness's Skills System (on-demand .md knowledge loading).
 *
 * <p>Skills are markdown files with YAML frontmatter:
 * <pre>
 * ---
 * name: my-skill
 * description: Expert guidance for a domain
 * ---
 * # Skill content...
 * </pre>
 *
 * <p>Structured routing fields ({@code whenToUse}, {@code whenNotToUse},
 * {@code category}, {@code subcategory}) are optional. Older skills without
 * {@code whenToUse} fall back to {@code description}; missing categories fall back
 * to {@value #UNCATEGORIZED}.
 */
public record Skill(
        String name,
        String description,
        String content,
        Path sourcePath,
        Map<String, String> metadata,
        String whenToUse,
        String whenNotToUse,
        String category,
        String subcategory
) {
    /** Default category / subcategory when a skill does not declare one. */
    public static final String UNCATEGORIZED = "未分类";

    public Skill {
        description = description == null ? "" : description.trim();
        content = content == null ? "" : content;
        metadata = metadata == null ? Map.of() : Map.copyOf(metadata);
        String effectiveWhenToUse = whenToUse == null ? "" : whenToUse.trim();
        whenToUse = effectiveWhenToUse.isEmpty() ? description : effectiveWhenToUse;
        String notUse = whenNotToUse == null ? null : whenNotToUse.trim();
        whenNotToUse = (notUse == null || notUse.isEmpty()) ? null : notUse;
        String[] split = splitCategory(category, subcategory);
        category = split[0];
        subcategory = split[1];
    }

    /** Legacy 4-argument constructor (pre-v2 callers). */
    public Skill(String name, String description, String content, Path sourcePath) {
        this(name, description, content, sourcePath, Map.of());
    }

    /** Legacy 5-argument constructor (pre-v2 callers). */
    public Skill(String name, String description, String content, Path sourcePath,
                 Map<String, String> metadata) {
        this(name, description, content, sourcePath, metadata, null, null, null, null);
    }

    /**
     * Split a {@code category} / {@code subcategory} pair. Supports the shorthand
     * {@code "领域/子类"} (half- or full-width slash) and defaults blanks to
     * {@value #UNCATEGORIZED}.
     */
    public static String[] splitCategory(String category, String subcategory) {
        String cat = category == null ? "" : category.trim();
        String sub = subcategory == null ? "" : subcategory.trim();
        if (!cat.isEmpty() && (cat.indexOf('/') >= 0 || cat.indexOf('／') >= 0)) {
            String[] parts = cat.split("[/／]", 2);
            cat = parts[0].trim();
            if (sub.isEmpty() && parts.length > 1) {
                sub = parts[1].trim();
            }
        }
        if (cat.isEmpty()) {
            cat = UNCATEGORIZED;
        }
        if (sub.isEmpty()) {
            sub = UNCATEGORIZED;
        }
        return new String[]{cat, sub};
    }

    /** Whether this skill was loaded from the filesystem (system skill). */
    public boolean isSystemSkill() {
        return sourcePath != null;
    }
}
