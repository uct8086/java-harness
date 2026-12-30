package uct8086.ai.vector;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import uct8086.ai.core.config.HarnessProperties;

import java.util.regex.Pattern;

/**
 * Resolved, validated view of {@code uct8086.ai.vector.*} settings.
 *
 * <p>All identifiers (schema/table/index names) are validated before being interpolated
 * into DDL/SQL so custom table configuration cannot inject SQL. Missing/invalid values
 * fall back to safe defaults with a warning instead of blocking startup.
 */
public final class VectorIndexSettings {

    private static final Logger log = LoggerFactory.getLogger(VectorIndexSettings.class);

    public static final String DEFAULT_SCHEMA = "public";
    public static final String DEFAULT_TABLE = "harness_vector_index";
    public static final int DEFAULT_DIMENSIONS = 1024;
    public static final String DEFAULT_EMBEDDING_MODEL = "bge-m3";
    public static final String SOURCE_TYPE_KNOWLEDGE = "knowledge_chunk";
    public static final String SOURCE_TYPE_MEMORY = "memory";

    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,62}");

    private VectorIndexSettings() {
    }

    private static HarnessProperties.Vector cfg(HarnessProperties properties) {
        return properties == null || properties.getVector() == null
                ? new HarnessProperties.Vector() : properties.getVector();
    }

    public static boolean enabled(HarnessProperties properties) {
        return cfg(properties).isEnabled();
    }

    public static boolean embeddingEnabled(HarnessProperties properties) {
        return cfg(properties).isEmbeddingEnabled();
    }

    public static boolean autoCreateSchema(HarnessProperties properties) {
        return cfg(properties).isAutoCreateSchema();
    }

    public static String schema(HarnessProperties properties) {
        return sanitizeIdentifier(cfg(properties).getSchema(), DEFAULT_SCHEMA, "vector.schema");
    }

    public static String table(HarnessProperties properties) {
        return sanitizeIdentifier(cfg(properties).getTable(), DEFAULT_TABLE, "vector.table");
    }

    public static String fullTable(HarnessProperties properties) {
        return schema(properties) + "." + table(properties);
    }

    public static int dimensions(HarnessProperties properties) {
        HarnessProperties.Vector vector = cfg(properties);
        if (vector.getDimensions() > 0) {
            return vector.getDimensions();
        }
        if (properties != null && properties.getRag() != null
                && properties.getRag().getDimensions() > 0) {
            return properties.getRag().getDimensions();
        }
        return DEFAULT_DIMENSIONS;
    }

    public static String embeddingModel(HarnessProperties properties) {
        HarnessProperties.Vector vector = cfg(properties);
        if (vector.getEmbeddingModel() != null && !vector.getEmbeddingModel().isBlank()) {
            return vector.getEmbeddingModel().trim();
        }
        if (properties != null && properties.getRag() != null
                && properties.getRag().getEmbeddingModel() != null
                && !properties.getRag().getEmbeddingModel().isBlank()) {
            return properties.getRag().getEmbeddingModel().trim();
        }
        return DEFAULT_EMBEDDING_MODEL;
    }

    public static int defaultTopK(HarnessProperties properties) {
        int topK = cfg(properties).getDefaultTopK();
        return topK > 0 ? topK : 20;
    }

    public static double similarityThreshold(HarnessProperties properties) {
        double threshold = cfg(properties).getSimilarityThreshold();
        if (Double.isNaN(threshold) || threshold < 0.0) {
            return 0.0;
        }
        return Math.min(1.0, threshold);
    }

    public static int maxPoolSize(HarnessProperties properties) {
        int size = cfg(properties).getMaxPoolSize();
        return size > 0 ? size : 5;
    }

    public static long connectionTimeoutMs(HarnessProperties properties) {
        long timeout = cfg(properties).getConnectionTimeoutMs();
        return timeout > 0 ? timeout : 3000L;
    }

    public static int retryCount(HarnessProperties properties) {
        int retries = cfg(properties).getRetryCount();
        return Math.max(0, Math.min(5, retries));
    }

    public static long retryBackoffMs(HarnessProperties properties) {
        long backoff = cfg(properties).getRetryBackoffMs();
        return Math.max(0L, Math.min(10_000L, backoff));
    }

    /** Validate an identifier, falling back to {@code fallback} with a warning when invalid. */
    public static String sanitizeIdentifier(String value, String fallback, String settingName) {
        if (value == null || value.isBlank()) {
            return fallback;
        }
        String trimmed = value.trim();
        if (IDENTIFIER.matcher(trimmed).matches()) {
            return trimmed;
        }
        log.warn("[VECTOR-INDEX] invalid identifier for {} ('{}'); falling back to '{}'",
                settingName, trimmed, fallback);
        return fallback;
    }

    /**
     * Build a PostgreSQL index/constraint name derived from the table name, bounded to
     * PostgreSQL's 63-char identifier limit and using a hash suffix when truncated.
     */
    public static String nameFor(String table, String prefix, String suffix) {
        String safeTable = sanitizeIdentifier(table, DEFAULT_TABLE, "vector.table");
        String candidate = prefix + safeTable + "_" + suffix;
        if (candidate.length() <= 63) {
            return candidate;
        }
        String compact = prefix + Integer.toHexString(safeTable.hashCode()) + "_" + suffix;
        return compact.length() <= 63 ? compact : compact.substring(0, 63);
    }
}
