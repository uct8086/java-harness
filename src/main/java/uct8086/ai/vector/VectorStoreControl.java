package uct8086.ai.vector;

/**
 * Lifecycle/availability view exposed by the derived vector store so callers can
 * distinguish a disabled vector index (skip silently) from an unavailable one.
 */
public interface VectorStoreControl {

    /** True when the vector index is enabled by configuration. */
    boolean isEnabled();

    /** True when the vector index is enabled and has an embedding provider configured. */
    boolean isAvailable();

    /** True once the pgvector schema has been verified/initialized (or creation is disabled). */
    boolean isSchemaReady();
}
