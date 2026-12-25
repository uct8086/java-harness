package uct8086.ai.core.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.mock.env.MockEnvironment;

import static org.assertj.core.api.Assertions.assertThat;

class MemoryPropertiesTest {

    @Test
    void defaultsMatchDocumentedValues() {
        HarnessProperties.Memory memory = new HarnessProperties().getMemory();

        assertThat(memory.isEnabled()).isTrue();
        assertThat(memory.getInjectTopK()).isEqualTo(8);
        assertThat(memory.getInjectMaxChars()).isEqualTo(3500);
        assertThat(memory.getConsolidationExistingMax()).isEqualTo(60);
        assertThat(memory.getConsolidationExistingChars()).isEqualTo(8000);
        assertThat(memory.getConsolidationMaxOperations()).isEqualTo(30);
        assertThat(memory.isProfileSummaryEnabled()).isTrue();
        assertThat(memory.getProfileCategories()).isEqualTo("profile");
        assertThat(memory.getProfileSummaryMaxFacts()).isEqualTo(40);
        assertThat(memory.isSemanticDedupeEnabled()).isTrue();
        assertThat(memory.isSemanticDedupeLlmEnabled()).isTrue();
        assertThat(memory.getSemanticDedupeModel()).isEqualTo("deepseek-flash");
        assertThat(memory.getSemanticDedupeSimilarityThreshold()).isEqualTo(0.86);
        assertThat(memory.getSemanticDedupeTopK()).isEqualTo(5);
        assertThat(memory.getSemanticDedupeLlmTimeoutMs()).isEqualTo(8000);
        assertThat(memory.getConsolidationModel()).isEmpty();
        assertThat(memory.isMaintenanceSemanticEnabled()).isTrue();
        assertThat(memory.getMaintenanceSemanticMaxMemories()).isEqualTo(80);
        assertThat(memory.getMaintenanceSemanticMaxMerges()).isEqualTo(20);
        assertThat(memory.isMaintenanceReindexVectorsEnabled()).isTrue();
        assertThat(memory.getMaintenanceSemanticLexicalThreshold()).isEqualTo(0.25);
        assertThat(memory.getMaintenanceSemanticMaxCandidatePairs()).isEqualTo(35);
    }

    @Test
    void newPropertiesBindFromConfiguration() {
        MockEnvironment environment = new MockEnvironment()
                .withProperty("uct8086.ai.memory.consolidation-existing-max", "12")
                .withProperty("uct8086.ai.memory.consolidation-existing-chars", "1234")
                .withProperty("uct8086.ai.memory.consolidation-max-operations", "7")
                .withProperty("uct8086.ai.memory.profile-summary-enabled", "false")
                .withProperty("uct8086.ai.memory.profile-categories", "profile,user_profile")
                .withProperty("uct8086.ai.memory.profile-summary-max-facts", "9")
                .withProperty("uct8086.ai.memory.semantic-dedupe-enabled", "false")
                .withProperty("uct8086.ai.memory.semantic-dedupe-llm-enabled", "false")
                .withProperty("uct8086.ai.memory.semantic-dedupe-model", "custom-fast")
                .withProperty("uct8086.ai.memory.semantic-dedupe-similarity-threshold", "0.9")
                .withProperty("uct8086.ai.memory.semantic-dedupe-top-k", "3")
                .withProperty("uct8086.ai.memory.semantic-dedupe-llm-timeout-ms", "9500")
                .withProperty("uct8086.ai.memory.consolidation-model", "custom-consolidation")
                .withProperty("uct8086.ai.memory.maintenance-semantic-enabled", "false")
                .withProperty("uct8086.ai.memory.maintenance-semantic-max-memories", "15")
                .withProperty("uct8086.ai.memory.maintenance-semantic-max-merges", "4")
                .withProperty("uct8086.ai.memory.maintenance-reindex-vectors-enabled", "false")
                .withProperty("uct8086.ai.memory.maintenance-semantic-lexical-threshold", "0.3")
                .withProperty("uct8086.ai.memory.maintenance-semantic-max-candidate-pairs", "12");

        HarnessProperties bound = Binder.get(environment)
                .bind("uct8086.ai", Bindable.of(HarnessProperties.class)).get();
        HarnessProperties.Memory memory = bound.getMemory();

        assertThat(memory.getConsolidationExistingMax()).isEqualTo(12);
        assertThat(memory.getConsolidationExistingChars()).isEqualTo(1234);
        assertThat(memory.getConsolidationMaxOperations()).isEqualTo(7);
        assertThat(memory.isProfileSummaryEnabled()).isFalse();
        assertThat(memory.getProfileCategories()).isEqualTo("profile,user_profile");
        assertThat(memory.getProfileSummaryMaxFacts()).isEqualTo(9);
        assertThat(memory.isSemanticDedupeEnabled()).isFalse();
        assertThat(memory.isSemanticDedupeLlmEnabled()).isFalse();
        assertThat(memory.getSemanticDedupeModel()).isEqualTo("custom-fast");
        assertThat(memory.getSemanticDedupeSimilarityThreshold()).isEqualTo(0.9);
        assertThat(memory.getSemanticDedupeTopK()).isEqualTo(3);
        assertThat(memory.getSemanticDedupeLlmTimeoutMs()).isEqualTo(9500);
        assertThat(memory.getConsolidationModel()).isEqualTo("custom-consolidation");
        assertThat(memory.isMaintenanceSemanticEnabled()).isFalse();
        assertThat(memory.getMaintenanceSemanticMaxMemories()).isEqualTo(15);
        assertThat(memory.getMaintenanceSemanticMaxMerges()).isEqualTo(4);
        assertThat(memory.isMaintenanceReindexVectorsEnabled()).isFalse();
        assertThat(memory.getMaintenanceSemanticLexicalThreshold()).isEqualTo(0.3);
        assertThat(memory.getMaintenanceSemanticMaxCandidatePairs()).isEqualTo(12);
    }
}
