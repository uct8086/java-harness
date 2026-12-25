package uct8086.ai.core.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.mock.env.MockEnvironment;
import uct8086.ai.common.enums.SandboxMode;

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

    @Test
    void agentLoopLimitsAndRetryDefaultsMatchDocumentedValues() {
        HarnessProperties defaults = new HarnessProperties();

        assertThat(defaults.getMaxTurns()).isEqualTo(50);
        assertThat(defaults.getMaxToolCalls()).isEqualTo(100);
        assertThat(defaults.getRequestMaxTokens()).isEqualTo(200000L);
        assertThat(defaults.getRequestMaxCost()).isEqualTo(5.0);
        assertThat(defaults.isRetryEnabled()).isTrue();
        assertThat(defaults.getMaxRetries()).isEqualTo(3);
        assertThat(defaults.getRetryDelayMs()).isEqualTo(1000L);
    }

    @Test
    void agentLoopLimitsAndRetryPropertiesBindFromConfiguration() {
        MockEnvironment environment = new MockEnvironment()
                .withProperty("uct8086.ai.max-turns", "5")
                .withProperty("uct8086.ai.max-tool-calls", "7")
                .withProperty("uct8086.ai.request-max-tokens", "123456")
                .withProperty("uct8086.ai.request-max-cost", "2.5")
                .withProperty("uct8086.ai.retry-enabled", "false")
                .withProperty("uct8086.ai.max-retries", "4")
                .withProperty("uct8086.ai.retry-delay-ms", "250");
        Binder binder = Binder.get(environment);

        HarnessProperties bound = binder.bind("uct8086.ai", Bindable.of(HarnessProperties.class)).get();

        assertThat(bound.getMaxTurns()).isEqualTo(5);
        assertThat(bound.getMaxToolCalls()).isEqualTo(7);
        assertThat(bound.getRequestMaxTokens()).isEqualTo(123456L);
        assertThat(bound.getRequestMaxCost()).isEqualTo(2.5);
        assertThat(bound.isRetryEnabled()).isFalse();
        assertThat(bound.getMaxRetries()).isEqualTo(4);
        assertThat(bound.getRetryDelayMs()).isEqualTo(250L);
    }

    @Test
    void sandboxAndApprovalDefaultsMatchDocumentedValues() {
        HarnessProperties defaults = new HarnessProperties();
        HarnessProperties.Sandbox sandbox = defaults.getSandbox();
        HarnessProperties.Approval approval = defaults.getApproval();

        assertThat(sandbox.getMode()).isEqualTo(SandboxMode.PROCESS);
        assertThat(sandbox.getDockerImage()).isEqualTo("eclipse-temurin:21-jre");
        assertThat(sandbox.getDockerTimeoutSeconds()).isEqualTo(120);
        assertThat(sandbox.isNetworkEnabled()).isFalse();
        assertThat(sandbox.isReadOnlyRootfs()).isTrue();
        assertThat(sandbox.getMemoryLimit()).isEqualTo("512m");
        assertThat(sandbox.getCpus()).isEqualTo("1.0");
        assertThat(sandbox.getPidsLimit()).isEqualTo(128);
        assertThat(sandbox.isFallbackToProcess()).isFalse();
        assertThat(sandbox.getDockerBinary()).isEqualTo("docker");
        assertThat(sandbox.getEnvAllowlist()).contains("PATH", "SYSTEMROOT", "COMSPEC", "PATHEXT");

        assertThat(approval.getTimeoutSeconds()).isEqualTo(60);
        assertThat(approval.isSyncAutoApprove()).isFalse();
        assertThat(approval.getMaxPending()).isEqualTo(100);
    }

    @Test
    void sandboxAndApprovalPropertiesBindFromConfiguration() {
        MockEnvironment environment = new MockEnvironment()
                .withProperty("uct8086.ai.sandbox.mode", "docker")
                .withProperty("uct8086.ai.sandbox.docker-image", "custom/image:1")
                .withProperty("uct8086.ai.sandbox.docker-timeout-seconds", "30")
                .withProperty("uct8086.ai.sandbox.network-enabled", "true")
                .withProperty("uct8086.ai.sandbox.read-only-rootfs", "false")
                .withProperty("uct8086.ai.sandbox.memory-limit", "1g")
                .withProperty("uct8086.ai.sandbox.cpus", "2.0")
                .withProperty("uct8086.ai.sandbox.pids-limit", "64")
                .withProperty("uct8086.ai.sandbox.env-allowlist[0]", "PATH")
                .withProperty("uct8086.ai.sandbox.env-allowlist[1]", "FOO")
                .withProperty("uct8086.ai.sandbox.fallback-to-process", "true")
                .withProperty("uct8086.ai.sandbox.docker-binary", "/usr/bin/docker")
                .withProperty("uct8086.ai.approval.timeout-seconds", "15")
                .withProperty("uct8086.ai.approval.sync-auto-approve", "true")
                .withProperty("uct8086.ai.approval.max-pending", "5");
        Binder binder = Binder.get(environment);

        HarnessProperties bound = binder.bind("uct8086.ai", Bindable.of(HarnessProperties.class)).get();
        HarnessProperties.Sandbox sandbox = bound.getSandbox();
        HarnessProperties.Approval approval = bound.getApproval();

        assertThat(sandbox.getMode()).isEqualTo(SandboxMode.DOCKER);
        assertThat(sandbox.getDockerImage()).isEqualTo("custom/image:1");
        assertThat(sandbox.getDockerTimeoutSeconds()).isEqualTo(30);
        assertThat(sandbox.isNetworkEnabled()).isTrue();
        assertThat(sandbox.isReadOnlyRootfs()).isFalse();
        assertThat(sandbox.getMemoryLimit()).isEqualTo("1g");
        assertThat(sandbox.getCpus()).isEqualTo("2.0");
        assertThat(sandbox.getPidsLimit()).isEqualTo(64);
        assertThat(sandbox.getEnvAllowlist()).containsExactly("PATH", "FOO");
        assertThat(sandbox.isFallbackToProcess()).isTrue();
        assertThat(sandbox.getDockerBinary()).isEqualTo("/usr/bin/docker");

        assertThat(approval.getTimeoutSeconds()).isEqualTo(15);
        assertThat(approval.isSyncAutoApprove()).isTrue();
        assertThat(approval.getMaxPending()).isEqualTo(5);
    }

    @Test
    void toolRetryJournalAndFileWriteDefaultsMatchDocumentedValues() {
        HarnessProperties defaults = new HarnessProperties();

        assertThat(defaults.isToolRetryEnabled()).isTrue();
        assertThat(defaults.getToolRetryMaxAttempts()).isEqualTo(2);
        assertThat(defaults.getToolRetryBackoffMs()).isEqualTo(200L);
        assertThat(defaults.getFileWriteMaxBytes()).isEqualTo(1024 * 1024);
        assertThat(defaults.isToolInvocationJournalEnabled()).isTrue();
        assertThat(defaults.getToolJournalMaxChars()).isEqualTo(2000);
    }

    @Test
    void toolRetryJournalAndFileWritePropertiesBindFromConfiguration() {
        MockEnvironment environment = new MockEnvironment()
                .withProperty("uct8086.ai.tool-retry-enabled", "false")
                .withProperty("uct8086.ai.tool-retry-max-attempts", "3")
                .withProperty("uct8086.ai.tool-retry-backoff-ms", "50")
                .withProperty("uct8086.ai.file-write-max-bytes", "2048")
                .withProperty("uct8086.ai.tool-invocation-journal-enabled", "false")
                .withProperty("uct8086.ai.tool-journal-max-chars", "500");
        HarnessProperties bound = Binder.get(environment)
                .bind("uct8086.ai", Bindable.of(HarnessProperties.class)).get();

        assertThat(bound.isToolRetryEnabled()).isFalse();
        assertThat(bound.getToolRetryMaxAttempts()).isEqualTo(3);
        assertThat(bound.getToolRetryBackoffMs()).isEqualTo(50L);
        assertThat(bound.getFileWriteMaxBytes()).isEqualTo(2048);
        assertThat(bound.isToolInvocationJournalEnabled()).isFalse();
        assertThat(bound.getToolJournalMaxChars()).isEqualTo(500);
    }
}
