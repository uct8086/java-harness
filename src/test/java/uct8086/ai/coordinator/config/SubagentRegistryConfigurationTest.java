package uct8086.ai.coordinator.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.coordinator.model.RegistryMode;
import uct8086.ai.coordinator.registry.InMemorySubagentRegistry;
import uct8086.ai.coordinator.registry.RedisSubagentRegistry;
import uct8086.ai.coordinator.registry.SubagentRegistry;

class SubagentRegistryConfigurationTest {

    @SuppressWarnings("unchecked")
    private static ObjectProvider<StringRedisTemplate> provider(StringRedisTemplate redis) {
        ObjectProvider<StringRedisTemplate> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(redis);
        return provider;
    }

    @Test
    void memoryModeAlwaysUsesInMemoryRegistry() {
        SubagentRegistryConfiguration config = new SubagentRegistryConfiguration();
        HarnessProperties props = new HarnessProperties();
        props.getOrchestration().setRegistryMode(RegistryMode.MEMORY);
        StringRedisTemplate redis = mock(StringRedisTemplate.class);

        SubagentRegistry registry = config.subagentRegistry(props, provider(redis),
                new ObjectMapper());

        assertThat(registry).isInstanceOf(InMemorySubagentRegistry.class);
        assertThat(registry.backendMode()).isEqualTo("memory");
    }

    @Test
    void autoUsesRedisWhenReachable() {
        SubagentRegistryConfiguration config = new SubagentRegistryConfiguration();
        HarnessProperties props = new HarnessProperties();
        props.getOrchestration().setRegistryMode(RegistryMode.AUTO);
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        when(redis.hasKey(anyString())).thenReturn(false);

        SubagentRegistry registry = config.subagentRegistry(props, provider(redis),
                new ObjectMapper());
        try {
            assertThat(registry).isInstanceOf(RedisSubagentRegistry.class);
            assertThat(registry.backendMode()).isEqualTo("redis");
        } finally {
            registry.close();
        }
    }

    @Test
    void autoFallsBackToMemoryWhenRedisProbeFails() {
        SubagentRegistryConfiguration config = new SubagentRegistryConfiguration();
        HarnessProperties props = new HarnessProperties();
        props.getOrchestration().setRegistryMode(RegistryMode.AUTO);
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        when(redis.hasKey(anyString())).thenThrow(new RuntimeException("redis unreachable"));

        SubagentRegistry registry = config.subagentRegistry(props, provider(redis),
                new ObjectMapper());

        assertThat(registry).isInstanceOf(InMemorySubagentRegistry.class);
        assertThat(registry.backendMode()).isEqualTo("memory");
    }

    @Test
    void explicitRedisModeAlsoDegradesSafelyWhenUnreachable() {
        SubagentRegistryConfiguration config = new SubagentRegistryConfiguration();
        HarnessProperties props = new HarnessProperties();
        props.getOrchestration().setRegistryMode(RegistryMode.REDIS);

        SubagentRegistry registry = config.subagentRegistry(props, provider(null),
                new ObjectMapper());

        assertThat(registry).isInstanceOf(InMemorySubagentRegistry.class);
    }
}
