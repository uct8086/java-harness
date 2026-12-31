package uct8086.ai.memory.support;

import uct8086.ai.core.config.HarnessProperties;

import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import uct8086.ai.memory.model.MemoryEntry;
import uct8086.ai.memory.model.MemoryKind;

/**
 * Shared rules for profile categories and profile summary classification, so consolidation,
 * maintenance, profile synthesis and context injection agree on what counts as a profile
 * fact/summary and what counts as "the same topic" for semantic merging.
 *
 * <p>Pure helpers with no Spring dependencies.
 */
public final class MemoryProfileRules {

    private MemoryProfileRules() {
    }

    /**
     * Parse {@code uct8086.ai.memory.profile-categories} (comma-separated, case-insensitive,
     * trimmed, deduplicated, lowercased). Falls back to {@code {"profile"}} when blank.
     */
    public static Set<String> profileCategories(HarnessProperties properties) {
        String raw = properties == null || properties.getMemory() == null
                ? null : properties.getMemory().getProfileCategories();
        return parseCategories(raw);
    }

    public static Set<String> parseCategories(String raw) {
        Set<String> categories = new LinkedHashSet<>();
        if (raw != null) {
            for (String part : raw.split("[,，]")) {
                if (part == null) {
                    continue;
                }
                String trimmed = part.trim().toLowerCase(Locale.ROOT);
                if (!trimmed.isEmpty()) {
                    categories.add(trimmed);
                }
            }
        }
        if (categories.isEmpty()) {
            categories.add("profile");
        }
        return categories;
    }

    public static boolean isProfileCategory(String category, Set<String> categories) {
        if (category == null || category.isBlank() || categories == null) {
            return false;
        }
        return categories.contains(category.trim().toLowerCase(Locale.ROOT));
    }

    public static boolean isProfileSummary(MemoryEntry entry, Set<String> categories) {
        return entry != null
                && isProfileCategory(entry.category(), categories)
                && MemoryKind.SUMMARY.value().equals(MemoryKind.normalize(entry.kind(), MemoryKind.FACT));
    }

    public static boolean isProfileFact(MemoryEntry entry, Set<String> categories) {
        return entry != null
                && isProfileCategory(entry.category(), categories)
                && !MemoryKind.SUMMARY.value().equals(MemoryKind.normalize(entry.kind(), MemoryKind.FACT));
    }

    /**
     * Same-topic rule for semantic dedupe/merge: equal category (case-insensitive), or both
     * entries belong to configured profile categories (profile facts share one topic).
     */
    public static boolean isSameTopic(MemoryEntry a, MemoryEntry b, Set<String> profileCategories) {
        if (a == null || b == null) {
            return false;
        }
        String ca = a.category() == null ? "general" : a.category().trim();
        String cb = b.category() == null ? "general" : b.category().trim();
        if (ca.equalsIgnoreCase(cb)) {
            return true;
        }
        return isProfileCategory(ca, profileCategories) && isProfileCategory(cb, profileCategories);
    }
}
