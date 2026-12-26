package uct8086.ai.core.context;

/**
 * One deterministic key fact extracted from archived conversation text / previous summary /
 * structured state slots.
 *
 * @param type      one of {@code NUMBER}, {@code DATE}, {@code PERMISSION},
 *                  {@code CONSTRAINT}, {@code ID}, {@code PATH}, {@code SLOT}
 * @param value     original (redacted) text snippet
 * @param normalized normalized form used for containment matching
 * @param canonical  optional canonical form (e.g. {@code yyyy-MM-dd} for dates)
 */
public record ContextKeyFact(String type, String value, String normalized, String canonical) {

    public ContextKeyFact {
        value = value == null ? "" : value.trim();
        normalized = normalized == null ? "" : normalized;
        canonical = canonical == null || canonical.isBlank() ? null : canonical;
    }

    public boolean critical() {
        return ContextKeyFactExtractor.CRITICAL_TYPES.contains(type);
    }
}
