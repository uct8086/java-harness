package uct8086.ai.coordinator.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.metrics.HarnessObservabilityMetrics;
import uct8086.ai.coordinator.model.RegistryMode;
import uct8086.ai.coordinator.registry.InMemorySubagentRegistry;
import uct8086.ai.coordinator.registry.RedisSubagentRegistry;
import uct8086.ai.coordinator.registry.SubagentRegistry;

/**
 * Creates the active {@link SubagentRegistry} according to
 * {@code uct8086.ai.orchestration.registry-mode} (default {@code auto}):
 * <ul>
 *   <li>{@code memory} — always the in-memory registry;</li>
 *   <li>{@code redis} — Redis registry, falling back to memory with a warning when Redis
 *       is unreachable at startup (runtime failures also degrade per-operation);</li>
 *   <li>{@code auto} — probe Redis once at startup: use Redis when reachable, otherwise
 *       log a warning and fall back to the in-memory registry.</li>
 * </ul>
 */
@Configuration
public class SubagentRegistryConfiguration {

    private static final Logger log = LoggerFactory.getLogger(SubagentRegistryConfiguration.class);
    private static final String PROBE_KEY = "harness:subagent:__probe__";

    @Autowired(required = false)
    private HarnessObservabilityMetrics observabilityMetrics;

    @Bean(destroyMethod = "close")
    public SubagentRegistry subagentRegistry(HarnessProperties properties,
                                             ObjectProvider<StringRedisTemplate> redisTemplateProvider,
                                             ObjectMapper objectMapper) {
        RegistryMode mode = properties.getOrchestration().getRegistryMode();
        if (mode == null) {
            mode = RegistryMode.AUTO;
        }
        if (mode == RegistryMode.MEMORY) {
            log.info("[SUBAGENT] registry backend=memory (registry-mode=MEMORY; state is local only)");
            return new InMemorySubagentRegistry(observabilityMetrics);
        }
        StringRedisTemplate redisTemplate = redisTemplateProvider.getIfAvailable();
        boolean redisReachable = redisTemplate != null && probe(redisTemplate);
        if (redisReachable) {
            log.info("[SUBAGENT] registry backend=redis (registry-mode={})", mode);
            return new RedisSubagentRegistry(redisTemplate, objectMapper, properties,
                    observabilityMetrics);
        }
        if (mode == RegistryMode.REDIS) {
            log.warn("[SUBAGENT] registry-mode=REDIS but Redis is unreachable at startup; "
                    + "falling back to in-memory registry (multi-replica state sharing is DISABLED)");
        } else {
            log.warn("[SUBAGENT] registry-mode=AUTO: Redis unreachable at startup; "
                    + "falling back to in-memory registry (multi-replica state sharing is DISABLED)");
        }
        return new InMemorySubagentRegistry(observabilityMetrics);
    }

    private static boolean probe(StringRedisTemplate redisTemplate) {
        try {
            redisTemplate.hasKey(PROBE_KEY);
            return true;
        } catch (Exception e) {
            log.debug("[SUBAGENT] Redis probe failed: {}", e.getMessage());
            return false;
        }
    }
}
