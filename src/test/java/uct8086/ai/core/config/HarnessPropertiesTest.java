package uct8086.ai.core.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.mock.env.MockEnvironment;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies conversation-understanding defaults and property binding, while the legacy
 * {@code rewrite-*} settings keep their defaults and remain bindable for migration.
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

    @Test
    void conversationDefaultsMatchDocumentedValues() {
        HarnessProperties.Conversation conversation = new HarnessProperties().getConversation();

        assertThat(conversation.isEnabled()).isTrue();
        assertThat(conversation.isLlmEnabled()).isTrue();
        assertThat(conversation.getLlmModel()).isEqualTo("deepseek-flash");
        assertThat(conversation.getTemperature()).isEqualTo(0.0);
        assertThat(conversation.getMaxTokens()).isEqualTo(512);
        assertThat(conversation.getTimeoutMs()).isEqualTo(6000L);
        assertThat(conversation.getConfidenceThreshold()).isEqualTo(0.5);
        assertThat(conversation.getHistoryMessages()).isEqualTo(6);
        assertThat(conversation.isFastStandaloneSkip()).isFalse();
        assertThat(conversation.isRetrievalSubjectEnrichment()).isTrue();
        assertThat(conversation.getDomainHints()).isEmpty();
        assertThat(conversation.getDomainHintsFile()).isNull();
        assertThat(conversation.getMaxResolvedChars()).isEqualTo(512);
        assertThat(conversation.isPendingClarifyEnabled()).isTrue();
    }

    @Test
    void conversationPropertiesBindFromConfiguration() {
        MockEnvironment environment = new MockEnvironment()
                .withProperty("uct8086.ai.conversation.enabled", "false")
                .withProperty("uct8086.ai.conversation.llm-enabled", "false")
                .withProperty("uct8086.ai.conversation.llm-model", "fast-model")
                .withProperty("uct8086.ai.conversation.temperature", "0.2")
                .withProperty("uct8086.ai.conversation.max-tokens", "256")
                .withProperty("uct8086.ai.conversation.timeout-ms", "1234")
                .withProperty("uct8086.ai.conversation.confidence-threshold", "0.7")
                .withProperty("uct8086.ai.conversation.history-messages", "4")
                .withProperty("uct8086.ai.conversation.fast-standalone-skip", "true")
                .withProperty("uct8086.ai.conversation.retrieval-subject-enrichment", "false")
                .withProperty("uct8086.ai.conversation.domain-hints[0]", "HR hint")
                .withProperty("uct8086.ai.conversation.domain-hints[1]", "IT hint")
                .withProperty("uct8086.ai.conversation.domain-hints-file", "classpath:hints.txt")
                .withProperty("uct8086.ai.conversation.max-resolved-chars", "300")
                .withProperty("uct8086.ai.conversation.pending-clarify-enabled", "false");
        Binder binder = Binder.get(environment);

        HarnessProperties bound = binder.bind("uct8086.ai", Bindable.of(HarnessProperties.class)).get();
        HarnessProperties.Conversation conversation = bound.getConversation();

        assertThat(conversation.isEnabled()).isFalse();
        assertThat(conversation.isLlmEnabled()).isFalse();
        assertThat(conversation.getLlmModel()).isEqualTo("fast-model");
        assertThat(conversation.getTemperature()).isEqualTo(0.2);
        assertThat(conversation.getMaxTokens()).isEqualTo(256);
        assertThat(conversation.getTimeoutMs()).isEqualTo(1234L);
        assertThat(conversation.getConfidenceThreshold()).isEqualTo(0.7);
        assertThat(conversation.getHistoryMessages()).isEqualTo(4);
        assertThat(conversation.isFastStandaloneSkip()).isTrue();
        assertThat(conversation.isRetrievalSubjectEnrichment()).isFalse();
        assertThat(conversation.getDomainHints()).containsExactly("HR hint", "IT hint");
        assertThat(conversation.getDomainHintsFile()).isEqualTo("classpath:hints.txt");
        assertThat(conversation.getMaxResolvedChars()).isEqualTo(300);
        assertThat(conversation.isPendingClarifyEnabled()).isFalse();
    }

    @Test
    void ragRerankModelDefaultsAndBinds() {
        HarnessProperties defaults = new HarnessProperties();
        assertThat(defaults.getRag().getRerankModel()).isEqualTo("deepseek-flash");
        assertThat(defaults.getRag().getRerankTimeoutMs()).isEqualTo(8000L);

        MockEnvironment environment = new MockEnvironment()
                .withProperty("uct8086.ai.rag.rerank-model", "custom-rerank");
        HarnessProperties bound = Binder.get(environment)
                .bind("uct8086.ai", Bindable.of(HarnessProperties.class)).get();
        assertThat(bound.getRag().getRerankModel()).isEqualTo("custom-rerank");
    }

    @Test
    void evalCanaryDefaultsAreDisabledAndBind() {
        HarnessProperties defaults = new HarnessProperties();
        assertThat(defaults.getEval().getCanary().isEnabled()).isFalse();
        assertThat(defaults.getEval().getCanary().getAlertFormat()).isEqualTo("json");

        MockEnvironment environment = new MockEnvironment()
                .withProperty("uct8086.ai.eval.canary.enabled", "true")
                .withProperty("uct8086.ai.eval.canary.suite-id", "smoke-compliance")
                .withProperty("uct8086.ai.eval.canary.alert-format", "slack");
        HarnessProperties bound = Binder.get(environment)
                .bind("uct8086.ai", Bindable.of(HarnessProperties.class)).get();
        assertThat(bound.getEval().getCanary().isEnabled()).isTrue();
        assertThat(bound.getEval().getCanary().getSuiteId()).isEqualTo("smoke-compliance");
        assertThat(bound.getEval().getCanary().getAlertFormat()).isEqualTo("slack");
    }
}
