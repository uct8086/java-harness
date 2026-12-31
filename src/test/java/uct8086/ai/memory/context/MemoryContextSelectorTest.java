package uct8086.ai.memory.context;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import uct8086.ai.core.config.HarnessProperties;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import uct8086.ai.memory.model.MemoryEntry;
import uct8086.ai.memory.model.MemorySearchOptions;
import uct8086.ai.memory.model.MemorySearchResult;
import uct8086.ai.memory.service.MemoryService;
import uct8086.ai.memory.support.MemorySanitizer;

class MemoryContextSelectorTest {

    private MemoryService memoryService;
    private MemorySanitizer sanitizer;
    private ObjectMapper objectMapper;
    private HarnessProperties properties;
    private MemoryContextSelector selector;

    @BeforeEach
    void setUp() {
        memoryService = mock(MemoryService.class);
        sanitizer = new MemorySanitizer();
        objectMapper = JsonMapper.builder().findAndAddModules().build();
        properties = new HarnessProperties();
        selector = new MemoryContextSelector(memoryService, sanitizer, objectMapper, properties);
    }

    private MemoryEntry entry(String id, String category, String kind, int importance,
                              boolean verified, int minutesAgo, String content) {
        Instant now = Instant.now();
        return new MemoryEntry(
                id, category, content, now.minusSeconds(600), now.minusSeconds(minutesAgo),
                "user", "7", kind, "active", "user_stated", null,
                importance, verified, null, null, sanitizer.hash(content),
                0, null, now.minusSeconds(600), null, null);
    }

    @Test
    void profileSummaryIsAlwaysFirstThenRelevantThenPriorityOrdered() {
        MemoryEntry summary = entry("sum", "profile", "summary", 3, false, 30,
                "用户档案：姓名：张三；生日：农历1992年正月廿一；性别：男");
        MemoryEntry relevant = entry("rel", "profile", "fact", 2, false, 20,
                "星巴克年假是 12.5 天");
        MemoryEntry high = entry("high", "general", "rule", 5, true, 40,
                "Always answer concisely");
        MemoryEntry med = entry("med", "preference", "preference", 3, false, 10,
                "Prefers Vim");
        when(memoryService.listActive(7L)).thenReturn(List.of(med, high, relevant, summary));
        when(memoryService.search(eq(7L), eq("星巴克年假"), any(MemorySearchOptions.class)))
                .thenReturn(new MemorySearchResult(List.of(relevant), "keyword", 1));

        MemoryContextSelector.Selection selection = selector.select(7L, "星巴克年假");

        assertThat(selection.entries()).extracting(MemoryEntry::id)
                .containsExactly("sum", "rel", "high", "med");
        assertThat(selection.json()).contains("\"id\":\"sum\"", "\"category\":\"profile\"",
                "\"kind\":\"summary\"", "\"importance\":3", "用户档案", "星巴克年假");
        assertThat(selection.profileSummaries()).isEqualTo(1);
        assertThat(selection.profileFactsAvailable()).isEqualTo(1);
        assertThat(selection.chars()).isEqualTo(selection.json().length());
    }

    @Test
    void profileSummaryIncludedEvenWithUnrelatedOrNullQuery() {
        MemoryEntry summary = entry("sum", "profile", "summary", 5, true, 5,
                "用户档案：姓名：张三");
        MemoryEntry other = entry("other", "general", "fact", 4, true, 2,
                "Unrelated fact");
        when(memoryService.listActive(7L)).thenReturn(List.of(other, summary));

        MemoryContextSelector.Selection selection = selector.select(7L, null);

        assertThat(selection.entries()).extracting(MemoryEntry::id)
                .containsExactly("sum", "other");
        verify(memoryService, never()).search(eq(7L), any(), any(MemorySearchOptions.class));
    }

    @Test
    void multipleProfileCategoriesAreSupported() {
        properties.getMemory().setProfileCategories("profile, user_profile");
        MemoryEntry summary = entry("sum2", "user_profile", "summary", 4, false, 5,
                "用户档案：职业：工程师");
        when(memoryService.listActive(7L)).thenReturn(List.of(summary));

        MemoryContextSelector.Selection selection = selector.select(7L, "q");

        assertThat(selection.entries()).extracting(MemoryEntry::id).containsExactly("sum2");
        assertThat(selection.profileSummaries()).isEqualTo(1);
    }

    @Test
    void enforcesMaxCountAndCharBudgetWithTruncatedContent() {
        MemoryEntry summary = entry("sum", "profile", "summary", 5, true, 1,
                "用户档案：" + "资料".repeat(80));
        MemoryEntry another = entry("other", "general", "fact", 4, true, 2,
                "其他记忆".repeat(80));
        when(memoryService.listActive(7L)).thenReturn(List.of(summary, another));

        properties.getMemory().setConsolidationExistingMax(1);
        properties.getMemory().setConsolidationExistingChars(160);
        MemoryContextSelector.Selection limitedCount = selector.select(7L, null);
        assertThat(limitedCount.entries()).hasSize(1);
        assertThat(limitedCount.entries().get(0).id()).isEqualTo("sum");
        assertThat(limitedCount.json().length()).isLessThanOrEqualTo(160);
        assertThat(limitedCount.json()).contains("…");

        properties.getMemory().setConsolidationExistingMax(10);
        properties.getMemory().setConsolidationExistingChars(80);
        MemoryContextSelector.Selection tiny = selector.select(7L, null);
        assertThat(tiny.json().length()).isLessThanOrEqualTo(80);
        assertThat(tiny.entries().size()).isLessThanOrEqualTo(1);
    }

    @Test
    void skipsSecretsAndHandlesZeroBounds() {
        MemoryEntry secret = entry("secret", "general", "fact", 5, true, 1,
                "password=supersecret");
        MemoryEntry normal = entry("normal", "general", "fact", 3, false, 2, "Normal fact");
        when(memoryService.listActive(7L)).thenReturn(List.of(secret, normal));

        MemoryContextSelector.Selection selection = selector.select(7L, null);
        assertThat(selection.json()).doesNotContain("supersecret")
                .contains("Normal fact");
        assertThat(selection.skippedSecrets()).isEqualTo(1);

        properties.getMemory().setConsolidationExistingMax(0);
        assertThat(selector.select(7L, null).entries()).isEmpty();
        properties.getMemory().setConsolidationExistingMax(10);
        properties.getMemory().setConsolidationExistingChars(0);
        assertThat(selector.select(7L, null).entries()).isEmpty();
    }

    @Test
    void relevantSearchFailureFallsBackToPrioritySelection() {
        MemoryEntry high = entry("high", "general", "fact", 5, true, 1, "High fact");
        when(memoryService.listActive(7L)).thenReturn(List.of(high));
        when(memoryService.search(eq(7L), eq("q"), any(MemorySearchOptions.class)))
                .thenThrow(new RuntimeException("search down"));

        MemoryContextSelector.Selection selection = selector.select(7L, "q");

        assertThat(selection.entries()).extracting(MemoryEntry::id).containsExactly("high");
        assertThat(selection.json()).contains("High fact");
    }
}
