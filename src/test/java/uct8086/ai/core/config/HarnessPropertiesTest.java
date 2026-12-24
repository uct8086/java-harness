package uct8086.ai.core.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.mock.env.MockEnvironment;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies query-rewrite timeout configuration defaults and property binding, while
 * existing rewrite settings keep their defaults.
 */
class HarnessPropertiesTest {

    @Test
    void rewriteTimeoutDefaultsToEightSeconds() {
        HarnessProperties properties = new HarnessProperties();

        assertThat(properties.getRewriteTimeoutMs()).isEqualTo(8000L);
    }

    @Test
    void rewriteTimeoutBindsFromConfigurationAndExistingDefaultsStayUnchanged() {
        MockEnvironment environment = new MockEnvironment()
                .withProperty("uct8086.ai.rewrite-timeout-ms", "12345");
        Binder binder = Binder.get(environment);

        HarnessProperties bound = binder.bind("uct8086.ai", Bindable.of(HarnessProperties.class)).get();

        assertThat(bound.getRewriteTimeoutMs()).isEqualTo(12345L);
        assertThat(bound.isRewriteLlmEnabled()).isTrue();
        assertThat(bound.getRewriteConfidenceThreshold()).isEqualTo(0.6);
        assertThat(bound.getRewriteHistoryMessages()).isEqualTo(6);
    }
}
