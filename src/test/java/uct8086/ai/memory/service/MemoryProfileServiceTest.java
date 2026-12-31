package uct8086.ai.memory.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.core.env.Environment;
import org.springframework.mock.env.MockEnvironment;
import uct8086.ai.common.model.TokenUsage;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.core.cost.CostTracker;

import java.time.Instant;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import uct8086.ai.memory.model.MemoryEntry;
import uct8086.ai.memory.support.MemorySanitizer;

class MemoryProfileServiceTest {

    private MemoryService memoryService;
    private ChatModel chatModel;
    private ObjectMapper objectMapper;
    private HarnessProperties properties;
    private MemorySanitizer sanitizer;
    private CostTracker costTracker;
    private Environment environment;
    private MemoryProfileService service;

    @BeforeEach
    void setUp() {
        memoryService = mock(MemoryService.class);
        chatModel = mock(ChatModel.class);
        objectMapper = JsonMapper.builder().findAndAddModules().build();
        properties = new HarnessProperties();
        sanitizer = new MemorySanitizer();
        costTracker = mock(CostTracker.class);
        environment = new MockEnvironment()
                .withProperty("spring.ai.openai.chat.options.model", "deepseek-v4-pro");
        service = new MemoryProfileService(memoryService, chatModel, objectMapper, properties,
                sanitizer, costTracker, environment);
    }

    private MemoryEntry entry(String id, String category, String kind, int importance,
                              boolean verified, int minutesAgo, String content) {
        Instant now = Instant.now();
        return new MemoryEntry(
                id, category, content, now.minusSeconds(3600), now.minusSeconds(minutesAgo),
                "user", "7", kind, "active", "user_stated", null, importance, verified,
                null, null, sanitizer.hash(content), 0, null, now.minusSeconds(3600), null, null);
    }

    private ChatResponse response(String text) {
        ChatResponseMetadata metadata = ChatResponseMetadata.builder()
                .usage(new DefaultUsage(120, 60, 180))
                .build();
        return new ChatResponse(List.of(new Generation(new AssistantMessage(text))), metadata);
    }

    @Test
    void findActiveProfileSummaryReturnsHighestPrioritySummary() {
        MemoryEntry fact = entry("f1", "profile", "fact", 4, true, 5, "用户是男性");
        MemoryEntry oldSummary = entry("sum-old", "profile", "summary", 3, false, 20,
                "用户档案：旧版本");
        MemoryEntry newSummary = entry("sum-new", "profile", "summary", 5, true, 10,
                "用户档案：姓名：张三；性别：男");
        MemoryEntry otherCategorySummary = entry("sum-other", "general", "summary", 5, true, 1,
                "非 profile 摘要");
        when(memoryService.listActive(7L)).thenReturn(List.of(fact, oldSummary, otherCategorySummary, newSummary));

        assertThat(service.findActiveProfileSummary(7L)).isPresent()
                .get().extracting(MemoryEntry::id).isEqualTo("sum-new");
        assertThat(service.listActiveProfileSummaries(7L))
                .extracting(MemoryEntry::id).containsExactly("sum-new", "sum-old");
    }

    @Test
    void upsertProfileSummaryCreatesCanonicalSummaryWhenNoneExists() {
        MemoryEntry fact = entry("f1", "profile", "fact", 4, false, 5, "用户是男性");
        when(memoryService.listActive(7L)).thenReturn(List.of(fact));
        when(memoryService.save(eq(7L), any(MemoryEntry.class), anyString(), isNull(), anyString()))
                .thenAnswer(invocation -> invocation.getArgument(1));

        MemoryProfileService.ProfileUpsertResult result = service.upsertProfileSummary(
                7L, "  用户档案：性别：男  ", 4, "consolidator", "msg=1-2", "consolidation profileSummary");

        assertThat(result.created()).isTrue();
        assertThat(result.updated()).isFalse();
        assertThat(result.summaryId()).isNotBlank();
        ArgumentCaptor<MemoryEntry> captor = ArgumentCaptor.forClass(MemoryEntry.class);
        verify(memoryService).save(eq(7L), captor.capture(), eq("consolidator"), isNull(),
                eq("consolidation profileSummary"));
        MemoryEntry saved = captor.getValue();
        assertThat(saved.category()).isEqualTo("profile");
        assertThat(saved.kind()).isEqualTo("summary");
        assertThat(saved.importance()).isEqualTo(4);
        assertThat(saved.content()).isEqualTo("用户档案：性别：男");
        assertThat(saved.sourceType()).isEqualTo("consolidator");
        assertThat(saved.verified()).isFalse();
        assertThat(saved.sourceRef()).isEqualTo("msg=1-2");
    }

    @Test
    void upsertProfileSummaryUpdatesExistingAndMergesExtraSummaries() {
        MemoryEntry primary = entry("sum1", "profile", "summary", 3, true, 10,
                "用户档案：旧内容");
        MemoryEntry extra = entry("sum2", "profile", "summary", 2, false, 20,
                "用户档案：更旧内容");
        when(memoryService.listActive(7L)).thenReturn(List.of(primary, extra));
        when(memoryService.update(eq(7L), any(MemoryEntry.class), eq("maintenance"), isNull(), anyString()))
                .thenAnswer(invocation -> invocation.getArgument(1));
        when(memoryService.mergeDuplicate(eq(7L), eq("sum1"), eq("sum2"), eq("maintenance"), anyString()))
                .thenReturn(true);

        MemoryProfileService.ProfileUpsertResult result = service.upsertProfileSummary(
                7L, "用户档案：姓名：张三；性别：男", 5, "maintenance", "sref", "rebuild");

        assertThat(result.created()).isFalse();
        assertThat(result.updated()).isTrue();
        assertThat(result.summaryId()).isEqualTo("sum1");
        assertThat(result.extraSummariesMerged()).isEqualTo(1);
        ArgumentCaptor<MemoryEntry> captor = ArgumentCaptor.forClass(MemoryEntry.class);
        verify(memoryService).update(eq(7L), captor.capture(), eq("maintenance"), isNull(), eq("rebuild"));
        MemoryEntry updated = captor.getValue();
        assertThat(updated.id()).isEqualTo("sum1");
        assertThat(updated.createdAt()).isEqualTo(primary.createdAt());
        assertThat(updated.content()).isEqualTo("用户档案：姓名：张三；性别：男");
        assertThat(updated.importance()).isEqualTo(5);
        assertThat(updated.verified()).isTrue();
        verify(memoryService).mergeDuplicate(eq(7L), eq("sum1"), eq("sum2"), eq("maintenance"), anyString());
    }

    @Test
    void synthesizeProfileSummaryCallsLlmValidatesSourceIdsAndMergesFacts() {
        MemoryEntry f1 = entry("f1", "profile", "fact", 4, true, 10, "用户农历生日 1992 正月廿一");
        MemoryEntry f2 = entry("f2", "profile", "fact", 3, false, 5, "用户是男性");
        MemoryEntry other = entry("g1", "general", "fact", 4, true, 1, "用户喜欢喝咖啡");
        when(memoryService.listActive(7L)).thenReturn(List.of(f1, f2, other));
        when(chatModel.call(any(Prompt.class))).thenReturn(response("""
                {"content":"用户档案：生日：农历1992年正月廿一；性别：男","importance":5,
                 "sourceMemoryIds":["f1","f2","unknown","f1"],"reason":"重建档案"}
                """));
        when(memoryService.save(eq(7L), any(MemoryEntry.class), anyString(), isNull(), anyString()))
                .thenAnswer(invocation -> invocation.getArgument(1));
        when(memoryService.mergeDuplicate(eq(7L), anyString(), anyString(), eq("maintenance"), anyString()))
                .thenReturn(true);

        MemoryProfileService.ProfileSynthesisResult result =
                service.synthesizeProfileSummaryResult(7L, "maintenance", "sref");

        assertThat(result.summaryUpdated()).isTrue();
        assertThat(result.factsMerged()).isEqualTo(2);
        assertThat(result.totalChanges()).isEqualTo(3);

        ArgumentCaptor<Prompt> promptCaptor = ArgumentCaptor.forClass(Prompt.class);
        verify(chatModel).call(promptCaptor.capture());
        String prompt = promptCaptor.getValue().getUserMessage().getText();
        assertThat(prompt).contains("f1", "f2", "用户农历生日 1992 正月廿一", "用户是男性",
                "sourceMemoryIds", "用户档案");
        assertThat(prompt).doesNotContain("用户喜欢喝咖啡");
        OpenAiChatOptions options = (OpenAiChatOptions) promptCaptor.getValue().getOptions();
        assertThat(options.getModel()).isEqualTo("deepseek-flash");
        assertThat(options.getTemperature()).isEqualTo(0.0);
        assertThat(options.getMaxTokens()).isEqualTo(MemoryProfileService.MAX_TOKENS);

        ArgumentCaptor<MemoryEntry> entryCaptor = ArgumentCaptor.forClass(MemoryEntry.class);
        verify(memoryService).save(eq(7L), entryCaptor.capture(), eq("maintenance"), isNull(), anyString());
        String summaryId = entryCaptor.getValue().id();
        assertThat(entryCaptor.getValue().category()).isEqualTo("profile");
        assertThat(entryCaptor.getValue().kind()).isEqualTo("summary");
        verify(memoryService).mergeDuplicate(eq(7L), eq(summaryId), eq("f1"), eq("maintenance"), anyString());
        verify(memoryService).mergeDuplicate(eq(7L), eq(summaryId), eq("f2"), eq("maintenance"), anyString());
        verify(memoryService, never()).mergeDuplicate(eq(7L), anyString(), eq("g1"), anyString(), anyString());

        ArgumentCaptor<TokenUsage> usageCaptor = ArgumentCaptor.forClass(TokenUsage.class);
        verify(costTracker).record(eq(7L), eq("memory-profile"), usageCaptor.capture());
        assertThat(usageCaptor.getValue().totalTokens()).isEqualTo(180);
    }

    @Test
    void synthesizeReturnsZeroWhenNoFactsOrLlmFailsOrOutputInvalid() {
        when(memoryService.listActive(7L)).thenReturn(List.of());
        assertThat(service.synthesizeProfileSummary(7L, "maintenance", null)).isZero();
        verifyNoInteractions(chatModel);

        MemoryEntry f1 = entry("f1", "profile", "fact", 4, true, 10, "用户是男性");
        when(memoryService.listActive(7L)).thenReturn(List.of(f1));

        when(chatModel.call(any(Prompt.class))).thenThrow(new RuntimeException("llm down"));
        assertThat(service.synthesizeProfileSummary(7L, "maintenance", null)).isZero();

        when(chatModel.call(any(Prompt.class))).thenReturn(response("not json"));
        assertThat(service.synthesizeProfileSummary(7L, "maintenance", null)).isZero();

        when(chatModel.call(any(Prompt.class))).thenReturn(response(
                "{\"content\":\"password=supersecret\",\"sourceMemoryIds\":[\"f1\"]}"));
        assertThat(service.synthesizeProfileSummary(7L, "maintenance", null)).isZero();

        when(chatModel.call(any(Prompt.class))).thenReturn(response("{\"content\":\"   \"}"));
        assertThat(service.synthesizeProfileSummary(7L, "maintenance", null)).isZero();

        verify(memoryService, never()).save(any(), any(), anyString(), any(), anyString());
        verify(memoryService, never()).update(any(), any(), anyString(), any(), anyString());
    }

    @Test
    void synthesisWithEmptySourceIdsUpdatesSummaryWithoutMergingFacts() {
        MemoryEntry f1 = entry("f1", "profile", "fact", 4, true, 10, "用户是男性");
        when(memoryService.listActive(7L)).thenReturn(List.of(f1));
        when(chatModel.call(any(Prompt.class))).thenReturn(response(
                "{\"content\":\"用户档案：性别：男\",\"importance\":5,\"sourceMemoryIds\":[]}"));
        when(memoryService.save(eq(7L), any(MemoryEntry.class), anyString(), isNull(), anyString()))
                .thenAnswer(invocation -> invocation.getArgument(1));

        MemoryProfileService.ProfileSynthesisResult result =
                service.synthesizeProfileSummaryResult(7L, "maintenance", null);

        assertThat(result.summaryUpdated()).isTrue();
        assertThat(result.factsMerged()).isZero();
        assertThat(result.totalChanges()).isEqualTo(1);
        verify(memoryService, never()).mergeDuplicate(any(), anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void mergeProfileFactsIgnoresInvalidAndDuplicateIdsAndIsolatesFailures() {
        when(memoryService.mergeDuplicate(eq(7L), eq("sum1"), eq("f1"), eq("maintenance"), anyString()))
                .thenReturn(true);
        when(memoryService.mergeDuplicate(eq(7L), eq("sum1"), eq("f2"), eq("maintenance"), anyString()))
                .thenThrow(new RuntimeException("db hiccup"));

        int merged = service.mergeProfileFactsIntoSummary(7L, "sum1",
                List.of("sum1", "f1", "f1", "f2", "not-allowed", " "),
                Set.of("f1", "f2"), "maintenance", "merged into profile summary");

        assertThat(merged).isEqualTo(1);
        verify(memoryService, times(1)).mergeDuplicate(eq(7L), eq("sum1"), eq("f1"),
                eq("maintenance"), anyString());
        verify(memoryService, never()).mergeDuplicate(eq(7L), anyString(), eq("sum1"), anyString(), anyString());
        verify(memoryService, never()).mergeDuplicate(eq(7L), anyString(), eq("not-allowed"), anyString(), anyString());
    }

    @Test
    void profileSummaryDisabledMakesUpsertNoop() {
        properties.getMemory().setProfileSummaryEnabled(false);

        MemoryProfileService.ProfileUpsertResult result = service.upsertProfileSummary(
                7L, "用户档案：性别：男", 5, "consolidator", null, "x");

        assertThat(result.summaryId()).isNull();
        verifyNoInteractions(memoryService, chatModel);
    }

    @Test
    void previewSynthesisReturnsLlmProposalWithoutAnyWrite() {
        MemoryEntry f1 = entry("f1", "profile", "fact", 4, true, 10, "用户是男性");
        MemoryEntry f2 = entry("f2", "profile", "fact", 3, false, 5, "用户是工程师");
        when(memoryService.listActive(7L)).thenReturn(List.of(f1, f2));
        when(chatModel.call(any(Prompt.class))).thenReturn(response("""
                {"content":"用户档案：性别：男；职业：工程师","importance":5,
                 "sourceMemoryIds":["f1","f2","ghost"],"reason":"预览"}
                """));

        MemoryProfileService.ProfileSynthesisPreview preview = service.previewSynthesis(7L);

        assertThat(preview).isNotNull();
        assertThat(preview.content()).isEqualTo("用户档案：性别：男；职业：工程师");
        assertThat(preview.importance()).isEqualTo(5);
        assertThat(preview.sourceMemoryIds()).containsExactly("f1", "f2");
        assertThat(preview.reason()).isEqualTo("预览");
        verify(memoryService, never()).save(any(), any(), anyString(), any(), anyString());
        verify(memoryService, never()).update(any(), any(), anyString(), any(), anyString());
        verify(memoryService, never()).mergeDuplicate(any(), anyString(), anyString(), anyString(), anyString());
    }
}
