package uct8086.ai.memory;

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
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import uct8086.ai.auth.mapper.UserMapper;
import uct8086.ai.common.model.TokenUsage;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.core.cost.CostTracker;
import uct8086.ai.persistence.MessageEntity;
import uct8086.ai.persistence.MessageMapper;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;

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
        service = new MemoryConsolidationService(userMapper, messageMapper, memoryService,
                chatModel, redisTemplate, objectMapper, properties, costTracker, sanitizer);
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
                eq(MemoryService.ACTOR_CONSOLIDATOR), isNull(), eq("auto consolidation"));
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
        assertThat(prompt).contains("用户偏好用中文回答", "kind", "importance", "不要提取");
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
}
