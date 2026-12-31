package uct8086.ai.memory.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.core.env.Environment;
import org.springframework.mock.env.MockEnvironment;
import uct8086.ai.auth.mapper.UserMapper;
import uct8086.ai.common.model.TokenUsage;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.core.cost.CostTracker;
import uct8086.ai.persistence.MessageEntity;
import uct8086.ai.persistence.MessageMapper;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import uct8086.ai.memory.context.MemoryContextSelector;
import uct8086.ai.memory.model.MemoryEntry;
import uct8086.ai.memory.model.MemorySearchOptions;
import uct8086.ai.memory.model.MemorySearchResult;
import uct8086.ai.memory.support.MemorySanitizer;

class MemoryConsolidationServiceTest {

    private static final String LOCK_KEY = MemoryConsolidationService.LOCK_PREFIX + 7L;
    private static final String WATERMARK_KEY = MemoryConsolidationService.WATERMARK_PREFIX + 7L;

    private UserMapper userMapper;
    private MessageMapper messageMapper;
    private MemoryService memoryService;
    private ChatModel chatModel;
    private StringRedisTemplate redisTemplate;
    private ValueOperations<String, String> valueOps;
    private ObjectMapper objectMapper;
    private HarnessProperties properties;
    private CostTracker costTracker;
    private MemorySanitizer sanitizer;
    private MemoryContextSelector contextSelector;
    private MemoryProfileService profileService;
    private Environment environment;
    private MemoryConsolidationService service;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        userMapper = mock(UserMapper.class);
        messageMapper = mock(MessageMapper.class);
        memoryService = mock(MemoryService.class);
        chatModel = mock(ChatModel.class);
        redisTemplate = mock(StringRedisTemplate.class);
        valueOps = mock(ValueOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        objectMapper = JsonMapper.builder().findAndAddModules().build();
        properties = new HarnessProperties();
        costTracker = mock(CostTracker.class);
        sanitizer = new MemorySanitizer();
        contextSelector = new MemoryContextSelector(memoryService, sanitizer, objectMapper, properties);
        profileService = mock(MemoryProfileService.class);
        environment = new MockEnvironment()
                .withProperty("spring.ai.openai.chat.options.model", "deepseek-v4-pro");
        service = new MemoryConsolidationService(userMapper, messageMapper, memoryService,
                chatModel, redisTemplate, objectMapper, properties, costTracker, sanitizer,
                contextSelector, profileService, environment);
        when(valueOps.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenReturn(true);
    }

    private MessageEntity message(long id, String sessionId, String role, String content) {
        MessageEntity m = new MessageEntity();
        m.setId(id);
        m.setUserId(7L);
        m.setSessionId(sessionId);
        m.setRole(role);
        m.setContent(content);
        m.setCreatedAt(LocalDateTime.now());
        return m;
    }

    private List<MessageEntity> fourMessages() {
        return List.of(
                message(10, "s1", "USER", "我喜欢用中文回答"),
                message(11, "s1", "ASSISTANT", "好的，以后用中文"),
                message(12, "s1", "USER", "我的技术栈是 Java 21"),
                message(13, "s1", "ASSISTANT", "已记录"));
    }

    private void stubModelResponse(String content) {
        ChatResponse response = new ChatResponse(List.of(new Generation(new AssistantMessage(content))));
        when(chatModel.call(any(Prompt.class))).thenReturn(response);
    }

    @Test
    void skipsWhenDistributedLockIsNotAcquired() {
        when(valueOps.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenReturn(false);

        service.consolidate(7L);

        verifyNoInteractions(messageMapper, memoryService, chatModel, userMapper);
        verify(valueOps, never()).get(anyString());
    }

    @Test
    void skipsWhenFewerThanMinimumNewMessages() {
        when(messageMapper.findByUserIdAndIdGreaterThan(7L, 0L, 200))
                .thenReturn(List.of(message(10, "s1", "USER", "hi")));

        service.consolidate(7L);

        verify(messageMapper).findByUserIdAndIdGreaterThan(7L, 0L, 200);
        verifyNoInteractions(memoryService, chatModel);
        verify(valueOps, never()).set(anyString(), anyString());
    }

    @Test
    void validJsonExtractionSavesThroughMemoryServiceAndAdvancesWatermark() {
        when(valueOps.get(WATERMARK_KEY)).thenReturn("5");
        when(messageMapper.findByUserIdAndIdGreaterThan(7L, 5L, 200)).thenReturn(fourMessages());
        stubModelResponse("""
                [
                  {"category":"preference","content":"用户偏好用中文回答","kind":"preference","importance":4},
                  {"category":"profile","content":"用户的技术栈是 Java 21","kind":"fact","importance":3}
                ]
                """);

        service.consolidate(7L);

        ArgumentCaptor<MemoryEntry> entryCaptor = ArgumentCaptor.forClass(MemoryEntry.class);
        verify(memoryService, times(2)).save(eq(7L), entryCaptor.capture(),
                eq(MemoryService.ACTOR_CONSOLIDATOR), isNull(), eq("consolidation add"));
        List<MemoryEntry> saved = entryCaptor.getAllValues();
        assertThat(saved.get(0).content()).isEqualTo("用户偏好用中文回答");
        assertThat(saved.get(0).kind()).isEqualTo("preference");
        assertThat(saved.get(0).importance()).isEqualTo(4);
        assertThat(saved.get(0).sourceType()).isEqualTo("consolidator");
        assertThat(saved.get(0).verified()).isFalse();
        assertThat(saved.get(0).sourceRef()).isEqualTo("session=s1;msg=10-13");
        assertThat(saved.get(1).content()).isEqualTo("用户的技术栈是 Java 21");

        verify(valueOps).set(WATERMARK_KEY, "13");
        verify(redisTemplate).delete(LOCK_KEY);

        ArgumentCaptor<Prompt> promptCaptor = ArgumentCaptor.forClass(Prompt.class);
        verify(chatModel).call(promptCaptor.capture());
        String prompt = promptCaptor.getValue().getUserMessage().getText();
        assertThat(prompt).contains("我喜欢用中文回答", "kind", "importance", "不要提取");
        OpenAiChatOptions options = (OpenAiChatOptions) promptCaptor.getValue().getOptions();
        assertThat(options.getModel()).isEqualTo("deepseek-v4-pro");
        assertThat(options.getTemperature()).isEqualTo(0.0);
        assertThat(options.getMaxTokens()).isEqualTo(MemoryConsolidationService.MAX_TOKENS);
    }

    @Test
    void invalidJsonDegradesWithoutSavingAndStillAdvancesWatermark() {
        when(messageMapper.findByUserIdAndIdGreaterThan(7L, 0L, 200)).thenReturn(fourMessages());
        stubModelResponse("[{not: valid json}]");

        service.consolidate(7L);

        verify(memoryService, never()).save(anyLong(), any(), anyString(), any(), anyString());
        verify(valueOps).set(WATERMARK_KEY, "13");
        verify(redisTemplate).delete(LOCK_KEY);
    }

    @Test
    void llmFailureDegradesWithoutSavingAndStillAdvancesWatermark() {
        when(messageMapper.findByUserIdAndIdGreaterThan(7L, 0L, 200)).thenReturn(fourMessages());
        when(chatModel.call(any(Prompt.class))).thenThrow(new RuntimeException("llm down"));

        service.consolidate(7L);

        verify(memoryService, never()).save(anyLong(), any(), anyString(), any(), anyString());
        verify(valueOps).set(WATERMARK_KEY, "13");
        verify(redisTemplate).delete(LOCK_KEY);
    }

    @Test
    void distinctExtractedContentsAreBothSaved() {
        when(messageMapper.findByUserIdAndIdGreaterThan(7L, 0L, 200))
                .thenReturn(List.of(message(10, "s1", "USER", "回答要简洁")));
        stubModelResponse("""
                [
                  {"category":"preference","content":"用户偏好简洁回答","kind":"preference","importance":4},
                  {"category":"profile","content":"用户偏好 简洁回答","kind":"fact","importance":3}
                ]
                """);
        when(memoryService.save(eq(7L), any(MemoryEntry.class), eq("consolidator"), isNull(), anyString()))
                .thenAnswer(invocation -> invocation.getArgument(1));

        int saved = service.consolidateNow(7L);

        assertThat(saved).isEqualTo(2);
        ArgumentCaptor<MemoryEntry> entryCaptor = ArgumentCaptor.forClass(MemoryEntry.class);
        verify(memoryService, times(2)).save(eq(7L), entryCaptor.capture(),
                eq(MemoryService.ACTOR_CONSOLIDATOR), isNull(), anyString());
        verify(valueOps).set(WATERMARK_KEY, "10");
    }

    @Test
    void duplicateNormalizedContentsWithinBatchOnlySaveOnce() {
        // Both contents normalize (collapsing spaces/tabs) to "用户偏好 简洁回答", so the
        // in-batch hash dedupe skips the second entry and MemoryService.save is called once.
        when(messageMapper.findByUserIdAndIdGreaterThan(7L, 0L, 200))
                .thenReturn(List.of(message(10, "s1", "USER", "回答简洁")));
        stubModelResponse("""
                [
                  {"category":"preference","content":"用户偏好  简洁回答","kind":"preference","importance":4},
                  {"category":"profile","content":"用户偏好 \\t 简洁回答","kind":"fact","importance":3}
                ]
                """);
        when(memoryService.save(eq(7L), any(MemoryEntry.class), eq("consolidator"), isNull(), anyString()))
                .thenAnswer(invocation -> invocation.getArgument(1));

        int saved = service.consolidateNow(7L);

        assertThat(saved).isEqualTo(1);
        ArgumentCaptor<MemoryEntry> captor = ArgumentCaptor.forClass(MemoryEntry.class);
        verify(memoryService, times(1)).save(eq(7L), captor.capture(),
                eq("consolidator"), isNull(), anyString());
        assertThat(captor.getValue().content()).isEqualTo("用户偏好 简洁回答");
    }

    @Test
    void secretExtractedContentIsRejected() {
        when(messageMapper.findByUserIdAndIdGreaterThan(7L, 0L, 200)).thenReturn(fourMessages());
        stubModelResponse("""
                [{"category":"general","content":"password=supersecret","kind":"fact","importance":3}]
                """);

        service.consolidate(7L);

        verify(memoryService, never()).save(anyLong(), any(), anyString(), any(), anyString());
        verify(valueOps).set(WATERMARK_KEY, "13");
    }

    @Test
    void transcriptIsTruncatedToConfiguredBatchCharsAndWatermarkStopsAtLastIncludedMessage() {
        properties.getMemory().setConsolidationBatchChars(120);
        String content = "A".repeat(50);
        List<MessageEntity> messages = List.of(
                message(10, "s1", "USER", content),
                message(11, "s1", "ASSISTANT", content),
                message(12, "s1", "USER", content),
                message(13, "s1", "ASSISTANT", content));
        when(messageMapper.findByUserIdAndIdGreaterThan(7L, 0L, 200)).thenReturn(messages);
        stubModelResponse("[]");

        service.consolidate(7L);

        verify(valueOps).set(WATERMARK_KEY, "11");
        ArgumentCaptor<Prompt> promptCaptor = ArgumentCaptor.forClass(Prompt.class);
        verify(chatModel).call(promptCaptor.capture());
        String prompt = promptCaptor.getValue().getUserMessage().getText();
        // The first two lines fit (2 * 55 = 110 <= 120); the third would overflow.
        assertThat(prompt.split(java.util.regex.Pattern.quote(content), -1)).hasSize(3);
    }

    @Test
    void redisLockFailureDegradesAndStillProcesses() {
        when(valueOps.setIfAbsent(anyString(), anyString(), any(Duration.class)))
                .thenThrow(new RuntimeException("redis down"));
        when(messageMapper.findByUserIdAndIdGreaterThan(7L, 0L, 200)).thenReturn(fourMessages());
        stubModelResponse("[]");

        service.consolidate(7L);

        verify(messageMapper).findByUserIdAndIdGreaterThan(7L, 0L, 200);
        verify(redisTemplate, never()).delete(anyString());
        verify(valueOps).set(WATERMARK_KEY, "13");
    }

    @Test
    void llmUsageIsRecordedThroughCostTrackerWhenMetadataIsAvailable() {
        when(messageMapper.findByUserIdAndIdGreaterThan(7L, 0L, 200))
                .thenReturn(List.of(message(10, "s1", "USER", "回答简洁")));
        ChatResponseMetadata metadata = ChatResponseMetadata.builder()
                .usage(new DefaultUsage(1000, 200, 1200))
                .build();
        ChatResponse response = new ChatResponse(
                List.of(new Generation(new AssistantMessage("[]"))), metadata);
        when(chatModel.call(any(Prompt.class))).thenReturn(response);

        service.consolidateNow(7L);

        ArgumentCaptor<TokenUsage> usageCaptor = ArgumentCaptor.forClass(TokenUsage.class);
        verify(costTracker).record(eq(7L), eq("memory-consolidation"), usageCaptor.capture());
        assertThat(usageCaptor.getValue().inputTokens()).isEqualTo(1000);
        assertThat(usageCaptor.getValue().outputTokens()).isEqualTo(200);
        assertThat(usageCaptor.getValue().totalTokens()).isEqualTo(1200);
    }

    private MemoryEntry existingEntry(String id, String category, String kind, int importance,
                                      String content) {
        return new MemoryEntry(
                id, category, content, java.time.Instant.now().minusSeconds(86400),
                java.time.Instant.now().minusSeconds(60), "user", "7", kind, "active",
                "user_stated", null, importance, false, null, null,
                sanitizer.hash(content), 0, null, java.time.Instant.now().minusSeconds(86400), null, null);
    }

    @Test
    void promptIncludesExistingMemoryContextAndUpdateOpPreservesTargetId() {
        when(messageMapper.findByUserIdAndIdGreaterThan(7L, 0L, 200))
                .thenReturn(List.of(message(10, "s1", "USER", "把回答风格改成英文")));
        MemoryEntry existing = existingEntry("m1", "preference", "preference", 3, "用户偏好中文回答");
        when(memoryService.listActive(7L)).thenReturn(List.of(existing));
        when(memoryService.search(eq(7L), anyString(), any(MemorySearchOptions.class)))
                .thenReturn(MemorySearchResult.empty());
        stubModelResponse("""
                {"operations":[
                  {"op":"UPDATE","targetId":"m1","content":"用户偏好英文回答","importance":4,"reason":"偏好变更"}
                ]}
                """);
        when(memoryService.update(eq(7L), any(MemoryEntry.class), eq("consolidator"), isNull(), anyString()))
                .thenAnswer(invocation -> invocation.getArgument(1));
        when(profileService.findActiveProfileSummary(7L)).thenReturn(Optional.empty());

        int affected = service.consolidateNow(7L);

        assertThat(affected).isEqualTo(1);
        ArgumentCaptor<Prompt> promptCaptor = ArgumentCaptor.forClass(Prompt.class);
        verify(chatModel).call(promptCaptor.capture());
        String prompt = promptCaptor.getValue().getUserMessage().getText();
        assertThat(prompt).contains("\"id\":\"m1\"", "用户偏好中文回答", "profileSummary",
                "ADD", "UPDATE", "MERGE", "SUPERSEDE", "SKIP");

        ArgumentCaptor<MemoryEntry> updateCaptor = ArgumentCaptor.forClass(MemoryEntry.class);
        verify(memoryService).update(eq(7L), updateCaptor.capture(),
                eq("consolidator"), isNull(), eq("consolidation update: 偏好变更"));
        MemoryEntry updated = updateCaptor.getValue();
        assertThat(updated.id()).isEqualTo("m1");
        assertThat(updated.content()).isEqualTo("用户偏好英文回答");
        assertThat(updated.importance()).isEqualTo(4);
        assertThat(updated.category()).isEqualTo("preference");
        assertThat(updated.createdAt()).isEqualTo(existing.createdAt());
        verify(memoryService, never()).save(anyLong(), any(), anyString(), any(), anyString());
        verify(memoryService, never()).mergeDuplicate(anyLong(), anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void applyAddOpUsesConsolidationReasonAndReturnsAffectedCount() {
        when(messageMapper.findByUserIdAndIdGreaterThan(7L, 0L, 200))
                .thenReturn(List.of(message(10, "s1", "USER", "我养了一只猫")));
        stubModelResponse("""
                {"operations":[
                  {"op":"ADD","category":"fact","content":"用户养了一只猫","kind":"fact","importance":3,"reason":"新事实"}
                ]}
                """);
        when(memoryService.save(eq(7L), any(MemoryEntry.class), eq("consolidator"), isNull(), anyString()))
                .thenAnswer(invocation -> invocation.getArgument(1));

        int affected = service.consolidateNow(7L);

        assertThat(affected).isEqualTo(1);
        ArgumentCaptor<MemoryEntry> captor = ArgumentCaptor.forClass(MemoryEntry.class);
        verify(memoryService).save(eq(7L), captor.capture(), eq("consolidator"), isNull(),
                eq("consolidation add: 新事实"));
        assertThat(captor.getValue().content()).isEqualTo("用户养了一只猫");
        assertThat(captor.getValue().sourceType()).isEqualTo("consolidator");
    }

    @Test
    void invalidUpdateTargetDegradesToAddWithoutLosingContent() {
        when(messageMapper.findByUserIdAndIdGreaterThan(7L, 0L, 200))
                .thenReturn(List.of(message(10, "s1", "USER", "我喜欢喝咖啡")));
        stubModelResponse("""
                {"operations":[
                  {"op":"UPDATE","targetId":"not-a-real-id","category":"preference","content":"用户喜欢喝咖啡","kind":"preference","importance":3}
                ]}
                """);
        when(memoryService.save(eq(7L), any(MemoryEntry.class), eq("consolidator"), isNull(), anyString()))
                .thenAnswer(invocation -> invocation.getArgument(1));

        int affected = service.consolidateNow(7L);

        assertThat(affected).isEqualTo(1);
        verify(memoryService, never()).update(anyLong(), any(), anyString(), any(), anyString());
        ArgumentCaptor<MemoryEntry> captor = ArgumentCaptor.forClass(MemoryEntry.class);
        verify(memoryService).save(eq(7L), captor.capture(), eq("consolidator"), isNull(),
                eq("consolidation add (update fallback)"));
        assertThat(captor.getValue().content()).isEqualTo("用户喜欢喝咖啡");
        assertThat(captor.getValue().kind()).isEqualTo("preference");
    }

    @Test
    void supersedeOpSupersedesExistingTargetAndRemovesItFromWorkingSet() {
        when(messageMapper.findByUserIdAndIdGreaterThan(7L, 0L, 200))
                .thenReturn(List.of(message(10, "s1", "USER", "我现在在上海工作")));
        MemoryEntry existing = existingEntry("m1", "general", "fact", 3, "用户在北京工作");
        when(memoryService.listActive(7L)).thenReturn(List.of(existing));
        stubModelResponse("""
                {"operations":[
                  {"op":"SUPERSEDE","targetId":"m1","content":"用户在上海工作","importance":4},
                  {"op":"UPDATE","targetId":"m1","content":"不应执行"}
                ]}
                """);
        MemoryEntry created = existingEntry("new1", "general", "fact", 4, "用户在上海工作");
        when(memoryService.supersede(eq(7L), eq("m1"), any(MemoryEntry.class),
                eq("consolidator"), isNull(), anyString())).thenReturn(created);
        when(memoryService.save(eq(7L), any(MemoryEntry.class), eq("consolidator"), isNull(), anyString()))
                .thenAnswer(invocation -> invocation.getArgument(1));

        int affected = service.consolidateNow(7L);

        // SUPERSEDE succeeded (+1); the follow-up UPDATE on m1 has a stale target -> fallback ADD (+1).
        assertThat(affected).isEqualTo(2);
        ArgumentCaptor<MemoryEntry> supersedeCaptor = ArgumentCaptor.forClass(MemoryEntry.class);
        verify(memoryService).supersede(eq(7L), eq("m1"), supersedeCaptor.capture(),
                eq("consolidator"), isNull(), anyString());
        assertThat(supersedeCaptor.getValue().supersedesId()).isEqualTo("m1");
        assertThat(supersedeCaptor.getValue().content()).isEqualTo("用户在上海工作");
        verify(memoryService, never()).update(anyLong(), any(), anyString(), any(), anyString());
        verify(memoryService).save(eq(7L), any(MemoryEntry.class), eq("consolidator"), isNull(),
                eq("consolidation add (update fallback)"));
    }

    @Test
    void mergeOpSavesMergedContentAndMergesOtherTargetsIntoKeeper() {
        when(messageMapper.findByUserIdAndIdGreaterThan(7L, 0L, 200))
                .thenReturn(List.of(message(10, "s1", "USER", "生日是农历1992年正月廿一")));
        MemoryEntry e1 = existingEntry("m1", "profile", "fact", 3, "用户农历生日 1992 正月廿一");
        MemoryEntry e2 = existingEntry("m2", "profile", "fact", 3, "用户出生于农历正月廿一");
        when(memoryService.listActive(7L)).thenReturn(List.of(e1, e2));
        when(memoryService.save(eq(7L), any(MemoryEntry.class), eq("consolidator"), isNull(), anyString()))
                .thenAnswer(invocation -> invocation.getArgument(1));
        stubModelResponse("""
                {"operations":[
                  {"op":"MERGE","targetIds":["m1","m2"],"content":"用户农历生日：1992年正月廿一","category":"profile","kind":"fact","importance":4},
                  {"op":"ADD","content":"用户喜欢喝咖啡","category":"preference"}
                ]}
                """);
        when(memoryService.mergeDuplicate(eq(7L), anyString(), anyString(), eq("consolidator"), anyString()))
                .thenReturn(true);
        when(profileService.upsertProfileSummary(eq(7L), anyString(), any(), anyString(), anyString(), anyString()))
                .thenReturn(new MemoryProfileService.ProfileUpsertResult("sum1", true, false, 0));

        int affected = service.consolidateNow(7L);

        // MERGE: ADD keeper (+1) + 2 merged duplicates (+2); ADD (+1); profile fallback synth 0.
        assertThat(affected).isEqualTo(4);
        verify(memoryService, times(2)).mergeDuplicate(eq(7L), anyString(), anyString(),
                eq("consolidator"), anyString());
    }

    @Test
    void skipIsCountedWithoutAnyWrite() {
        when(messageMapper.findByUserIdAndIdGreaterThan(7L, 0L, 200))
                .thenReturn(List.of(message(10, "s1", "USER", "我喜欢用中文回答")));
        when(memoryService.listActive(7L)).thenReturn(List.of(
                existingEntry("m1", "preference", "preference", 4, "用户偏好中文回答")));
        stubModelResponse("""
                {"operations":[{"op":"SKIP","targetId":"m1","reason":"已存在"}]}
                """);
        when(profileService.findActiveProfileSummary(7L)).thenReturn(Optional.empty());

        int affected = service.consolidateNow(7L);

        assertThat(affected).isZero();
        verify(memoryService, never()).save(anyLong(), any(), anyString(), any(), anyString());
        verify(memoryService, never()).update(anyLong(), any(), anyString(), any(), anyString());
        verify(valueOps).set(WATERMARK_KEY, "10");
    }

    @Test
    void singleOperationFailureIsIsolatedFromOtherOperations() {
        when(messageMapper.findByUserIdAndIdGreaterThan(7L, 0L, 200))
                .thenReturn(List.of(message(10, "s1", "USER", "更新偏好并记住养猫")));
        MemoryEntry existing = existingEntry("m1", "preference", "preference", 3, "用户偏好中文");
        when(memoryService.listActive(7L)).thenReturn(List.of(existing));
        stubModelResponse("""
                {"operations":[
                  {"op":"UPDATE","targetId":"m1","content":"更新失败的内容"},
                  {"op":"ADD","content":"用户养了一只猫","category":"fact"}
                ]}
                """);
        when(memoryService.update(eq(7L), any(MemoryEntry.class), eq("consolidator"), isNull(), anyString()))
                .thenThrow(new RuntimeException("db hiccup"));
        when(memoryService.save(eq(7L), any(MemoryEntry.class), eq("consolidator"), isNull(), anyString()))
                .thenAnswer(invocation -> invocation.getArgument(1));
        when(profileService.findActiveProfileSummary(7L)).thenReturn(Optional.empty());

        int affected = service.consolidateNow(7L);

        assertThat(affected).isEqualTo(1);
        verify(memoryService).save(eq(7L), any(MemoryEntry.class), eq("consolidator"), isNull(),
                eq("consolidation add"));
        verify(valueOps).set(WATERMARK_KEY, "10");
    }

    @Test
    void profileSummaryUpsertMergesOnlyValidProfileFactSourceIds() {
        when(messageMapper.findByUserIdAndIdGreaterThan(7L, 0L, 200))
                .thenReturn(List.of(message(10, "s1", "USER", "我姓张，1992年出生")));
        MemoryEntry f1 = existingEntry("f1", "profile", "fact", 3, "用户农历生日 1992 正月廿一");
        MemoryEntry f2 = existingEntry("f2", "profile", "fact", 3, "用户是男性");
        MemoryEntry other = existingEntry("g1", "general", "fact", 3, "用户喜欢喝咖啡");
        when(memoryService.listActive(7L)).thenReturn(List.of(f1, f2, other));
        stubModelResponse("""
                {"operations":[],
                 "profileSummary":{
                   "content":"用户档案：生日：农历1992年正月廿一；性别：男",
                   "importance":5,
                   "sourceMemoryIds":["f1","f2","g1","missing","f1"],
                   "reason":"合并档案"
                 }}
                """);
        when(profileService.upsertProfileSummary(eq(7L), anyString(), eq(5), eq("consolidator"),
                anyString(), anyString()))
                .thenReturn(new MemoryProfileService.ProfileUpsertResult("sum1", true, false, 0));
        when(profileService.mergeProfileFactsIntoSummary(eq(7L), eq("sum1"), any(), any(), eq("consolidator"),
                anyString())).thenReturn(2);

        int affected = service.consolidateNow(7L);

        assertThat(affected).isEqualTo(3);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<java.util.Collection<String>> idsCaptor = ArgumentCaptor.forClass(java.util.Collection.class);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<java.util.Set<String>> allowedCaptor = ArgumentCaptor.forClass(java.util.Set.class);
        verify(profileService).mergeProfileFactsIntoSummary(eq(7L), eq("sum1"), idsCaptor.capture(),
                allowedCaptor.capture(), eq("consolidator"), anyString());
        // parseConsolidationPlan deduplicates sourceMemoryIds while preserving order.
        assertThat(idsCaptor.getValue()).containsExactly("f1", "f2", "g1", "missing");
        assertThat(allowedCaptor.getValue()).containsExactlyInAnyOrder("f1", "f2");
        verify(profileService, never()).synthesizeProfileSummary(anyLong(), anyString(), anyString());
    }

    @Test
    void profileSummaryFallbackSynthesizesWhenProfileOpHappenedAndNoSummaryReturned() {
        when(messageMapper.findByUserIdAndIdGreaterThan(7L, 0L, 200))
                .thenReturn(List.of(message(10, "s1", "USER", "我是男性，生日农历1992年正月廿一")));
        stubModelResponse("""
                {"operations":[
                  {"op":"ADD","category":"profile","content":"用户是男性","kind":"fact","importance":3},
                  {"op":"ADD","category":"profile","content":"用户农历生日 1992 正月廿一","kind":"fact","importance":3}
                ]}
                """);
        when(memoryService.save(eq(7L), any(MemoryEntry.class), eq("consolidator"), isNull(), anyString()))
                .thenAnswer(invocation -> invocation.getArgument(1));
        when(profileService.findActiveProfileSummary(7L)).thenReturn(Optional.empty());
        when(profileService.synthesizeProfileSummary(eq(7L), eq("consolidator"), anyString())).thenReturn(2);

        int affected = service.consolidateNow(7L);

        assertThat(affected).isEqualTo(4);
        verify(profileService).synthesizeProfileSummary(eq(7L), eq("consolidator"), anyString());
    }

    @Test
    void profileSummaryFallbackIsSkippedWhenSummaryExistsAndNoProfileOpHappened() {
        when(messageMapper.findByUserIdAndIdGreaterThan(7L, 0L, 200))
                .thenReturn(List.of(message(10, "s1", "USER", "我最近开始健身")));
        MemoryEntry summary = existingEntry("sum1", "profile", "summary", 5, "用户档案：姓名：张三");
        when(memoryService.listActive(7L)).thenReturn(List.of(summary));
        stubModelResponse("""
                {"operations":[{"op":"ADD","category":"general","content":"用户开始健身","kind":"fact","importance":2}]}
                """);
        when(memoryService.save(eq(7L), any(MemoryEntry.class), eq("consolidator"), isNull(), anyString()))
                .thenAnswer(invocation -> invocation.getArgument(1));
        when(profileService.findActiveProfileSummary(7L)).thenReturn(Optional.of(summary));

        service.consolidateNow(7L);

        verify(profileService, never()).synthesizeProfileSummary(anyLong(), anyString(), anyString());
    }

    @Test
    void consolidationModelOverrideIsUsedWhenConfigured() {
        properties.getMemory().setConsolidationModel("deepseek-flash");
        when(messageMapper.findByUserIdAndIdGreaterThan(7L, 0L, 200))
                .thenReturn(List.of(message(10, "s1", "USER", "hi")));
        stubModelResponse("[]");

        service.consolidateNow(7L);

        ArgumentCaptor<Prompt> promptCaptor = ArgumentCaptor.forClass(Prompt.class);
        verify(chatModel).call(promptCaptor.capture());
        OpenAiChatOptions options = (OpenAiChatOptions) promptCaptor.getValue().getOptions();
        assertThat(options.getModel()).isEqualTo("deepseek-flash");
    }
}
