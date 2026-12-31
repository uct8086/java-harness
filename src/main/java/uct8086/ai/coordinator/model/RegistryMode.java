package uct8086.ai.coordinator.model;

/**
 * Backend selection mode for the sub-agent registry
 * ({@code uct8086.ai.orchestration.registry-mode}).
 *
 * <ul>
 *   <li>{@link #AUTO} (default) — use Redis when reachable, otherwise log a warning and
 *       fall back to the in-memory registry (single instance only).</li>
 *   <li>{@link #REDIS} — prefer Redis; if Redis is unreachable at startup or fails later,
 *       log a warning and degrade safely to the in-memory fallback instead of breaking
 *       tool execution.</li>
 *   <li>{@link #MEMORY} — always use the in-memory registry (tests / single instance).</li>
 * </ul>
 */
public enum RegistryMode {
    AUTO,
    REDIS,
    MEMORY
}
