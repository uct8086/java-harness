package uct8086.ai.rag.wiki;

import com.fasterxml.jackson.databind.ObjectMapper;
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
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.test.util.ReflectionTestUtils;
import uct8086.ai.common.model.TokenUsage;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.core.cost.CostTracker;
import uct8086.ai.metrics.ChatMetrics;
import uct8086.ai.observability.TraceRecorder;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import uct8086.ai.rag.knowledge.KnowledgeService;
import uct8086.ai.rag.model.KnowledgeHit;
import uct8086.ai.rag.model.KnowledgeSearchOptions;
import uct8086.ai.rag.model.KnowledgeSearchResult;
import uct8086.ai.rag.model.KnowledgeValidationException;
import uct8086.ai.rag.model.KnowledgeWikiDetail;
import uct8086.ai.rag.model.WikiBuildCandidate;
import uct8086.ai.rag.model.WikiBuildRequest;
import uct8086.ai.rag.model.WikiBuildResult;
import uct8086.ai.rag.model.WikiSourceRef;
import uct8086.ai.rag.persistence.KnowledgeChunkEntity;
import uct8086.ai.rag.persistence.KnowledgeDocumentEntity;
import uct8086.ai.rag.persistence.KnowledgeRepository;
import uct8086.ai.rag.persistence.KnowledgeWikiEntity;

class WikiBuildServiceTest {

    private KnowledgeRepository repository;
    private KnowledgeService knowledgeService;
    private KnowledgeWikiService wikiService;
    private ChatModel chatModel;
    private HarnessProperties properties;
    private ObjectMapper objectMapper;
    private CostTracker costTracker;
    private TraceRecorder traceRecorder;
    private ChatMetrics chatMetrics;
    private WikiBuildService service;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        repository = mock(KnowledgeRepository.class);
        knowledgeService = mock(KnowledgeService.class);
        wikiService = mock(KnowledgeWikiService.class);
        chatModel = mock(ChatModel.class);
        properties = new HarnessProperties();
        objectMapper = new ObjectMapper();
        costTracker = mock(CostTracker.class);
        traceRecorder = mock(TraceRecorder.class);
        chatMetrics = mock(ChatMetrics.class);
        service = new WikiBuildService(repository, knowledgeService, wikiService, chatModel,
                properties, objectMapper, costTracker);
        ReflectionTestUtils.setField(service, "traceRecorder", traceRecorder);
        ReflectionTestUtils.setField(service, "chatMetrics", chatMetrics);
    }

    private static ChatResponse response(String text, int input, int output) {
        return new ChatResponse(
                List.of(new Generation(new AssistantMessage(text))),
                ChatResponseMetadata.builder()
                        .usage(new DefaultUsage(input, output))
                        .build());
    }

    private static KnowledgeDocumentEntity doc(String id) {
        KnowledgeDocumentEntity d = new KnowledgeDocumentEntity();
        d.setId(id);
        d.setOwnerUserId(7L);
        d.setVisibility("shared");
        d.setCollection("docs");
        d.setTitle("Doc-" + id);
        d.setStatus("active");
        return d;
    }

    private static KnowledgeChunkEntity chunk(String id, String docId, String content) {
        KnowledgeChunkEntity c = new KnowledgeChunkEntity();
        c.setId(id);
        c.setDocumentId(docId);
        c.setOwnerUserId(7L);
        c.setLevel("child");
        c.setChunkIndex(0);
        c.setContent(content);
        c.setContentHash("hash-" + id);
        c.setSectionPath("Sec-" + id);
        c.setStatus("active");
        return c;
    }

    private static KnowledgeWikiDetail detail(String id, int version, List<WikiSourceRef> refs) {
        LocalDateTime now = LocalDateTime.now();
        return new KnowledgeWikiDetail(id, 7L, "shared", "docs", "架构总览", "架构",
                "摘要", "正文", refs, "active", version, now, now, now);
    }

    private void stubChunkSources() {
        when(repository.findVisibleChunksByIds(eq(7L), anyCollection(), any(), any()))
                .thenReturn(List.of(
                        chunk("c1", "d1", "hello c1 content"),
                        chunk("c2", "d2", "hello c2 content")));
        when(repository.findVisibleDocumentsByIds(eq(7L), anyCollection()))
                .thenReturn(List.of(doc("d1"), doc("d2")));
    }

    private void stubNewSave(String wikiId, List<WikiSourceRef> refs) {
        when(wikiService.saveBuilt(eq(7L), isNull(), any(), any(), any(), any(), any(), any(), anyList()))
                .thenReturn(detail(wikiId, 1, refs));
    }

    @Test
    void buildFromChunkIdsPersistsWikiRecordsUsageAndTrace() {
        stubChunkSources();
        when(chatModel.call(any(Prompt.class))).thenReturn(response(
                "{\"title\":\"架构总览\",\"topic\":\"架构\",\"summary\":\"一句话摘要\","
                        + "\"content\":\"架构正文[1]\",\"sourceChunkIds\":[\"c2\",\"c1\"]}", 100, 50));
        List<WikiSourceRef> expectedRefs = List.of(
                new WikiSourceRef(1, "c2", "d2", "hash-c2", "Doc-d2", "Sec-c2", "docs"),
                new WikiSourceRef(2, "c1", "d1", "hash-c1", "Doc-d1", "Sec-c1", "docs"));
        stubNewSave("w-new", expectedRefs);

        WikiBuildResult result = service.build(7L, new WikiBuildRequest(
                null, "架构", null, "docs", null, List.of("c1", "c2"), null), "api");

        assertThat(result.success()).isTrue();
        assertThat(result.wiki().wikiId()).isEqualTo("w-new");
        assertThat(result.sourceChunkIds()).containsExactly("c2", "c1");
        assertThat(result.inputTokens()).isEqualTo(100L);
        assertThat(result.outputTokens()).isEqualTo(50L);
        assertThat(result.cost()).isGreaterThan(0.0);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<WikiSourceRef>> refsCaptor = ArgumentCaptor.forClass(List.class);
        verify(wikiService).saveBuilt(eq(7L), isNull(), eq("shared"), eq("docs"),
                eq("架构总览"), eq("架构"), eq("一句话摘要"), eq("架构正文[1]"),
                refsCaptor.capture());
        assertThat(refsCaptor.getValue()).containsExactlyElementsOf(expectedRefs);
        verify(costTracker).record(eq(7L), eq("rag-wiki-build"), any(TokenUsage.class));
        verify(chatMetrics).recordWikiBuild(eq(true), anyLong());
        verify(knowledgeService, never()).search(any(), anyString(), any());

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> attrsCaptor = ArgumentCaptor.forClass(Map.class);
        verify(traceRecorder).record(eq("wiki_build"), anyString(), eq("ok"), anyLong(),
                attrsCaptor.capture());
        assertThat(attrsCaptor.getValue())
                .containsEntry("wikiId", "w-new")
                .containsEntry("topic", "架构")
                .containsEntry("collection", "docs")
                .containsEntry("sourceChunkIds", List.of("c2", "c1"))
                .containsEntry("version", 1)
                .containsEntry("inputTokens", 100L)
                .containsEntry("outputTokens", 50L)
                .containsEntry("status", "ok");

        ArgumentCaptor<Prompt> promptCaptor = ArgumentCaptor.forClass(Prompt.class);
        verify(chatModel).call(promptCaptor.capture());
        String userPrompt = promptCaptor.getValue().getUserMessage().getText();
        assertThat(userPrompt)
                .contains("架构")
                .contains("chunkId=c1")
                .contains("chunkId=c2")
                .contains("hello c1 content");
    }

    @Test
    void buildFromDocumentIdsUsesActiveChildren() {
        when(repository.findVisibleDocumentsByIds(eq(7L), anyCollection()))
                .thenReturn(List.of(doc("d1")));
        when(repository.findChildChunksByDocumentId("d1"))
                .thenReturn(List.of(chunk("c1", "d1", "document child content")));
        when(chatModel.call(any(Prompt.class))).thenReturn(response(
                "{\"title\":\"Doc Wiki\",\"content\":\"内容[1]\",\"sourceChunkIds\":[\"c1\"]}", 10, 5));
        stubNewSave("w-doc", List.of());

        WikiBuildResult result = service.build(7L, new WikiBuildRequest(
                null, "文档主题", null, null, List.of("d1"), null, null), "api");

        assertThat(result.success()).isTrue();
        verify(repository).findChildChunksByDocumentId("d1");
        ArgumentCaptor<Prompt> promptCaptor = ArgumentCaptor.forClass(Prompt.class);
        verify(chatModel).call(promptCaptor.capture());
        assertThat(promptCaptor.getValue().getUserMessage().getText()).contains("document child content");
    }

    @Test
    void buildFromTopicUsesKnowledgeSearchAndCollectionFallback() {
        KnowledgeHit hit = new KnowledgeHit("c1", "d1", "Doc-d1", "Sec-c1", "topic content",
                null, 0.9, "hash-c1", "docs", 0);
        when(knowledgeService.search(eq(7L), eq("总结主题"), any(KnowledgeSearchOptions.class)))
                .thenReturn(new KnowledgeSearchResult(List.of(hit), "hybrid", 1, 1, 0, false));
        when(chatModel.call(any(Prompt.class))).thenReturn(response(
                "{\"title\":\"主题页\",\"content\":\"总结[1]\",\"sourceChunkIds\":[\"c1\"]}", 10, 5));
        stubNewSave("w-topic", List.of());

        WikiBuildResult result = service.build(7L, new WikiBuildRequest(
                null, "总结主题", null, "docs", null, null, null), "api");

        assertThat(result.success()).isTrue();
        ArgumentCaptor<KnowledgeSearchOptions> optionsCaptor =
                ArgumentCaptor.forClass(KnowledgeSearchOptions.class);
        verify(knowledgeService).search(eq(7L), eq("总结主题"), optionsCaptor.capture());
        assertThat(optionsCaptor.getValue().collection()).isEqualTo("docs");
        assertThat(optionsCaptor.getValue().rerankEnabled()).isFalse();
        assertThat(optionsCaptor.getValue().parentChunkEnabled()).isFalse();
        assertThat(optionsCaptor.getValue().topK()).isGreaterThan(0);

        // Topic miss + collection: newest visible docs in the collection are used.
        WikiBuildService second = new WikiBuildService(repository, knowledgeService, wikiService,
                chatModel, properties, objectMapper, costTracker);
        ReflectionTestUtils.setField(second, "traceRecorder", traceRecorder);
        when(knowledgeService.search(eq(7L), eq("fallback topic"), any(KnowledgeSearchOptions.class)))
                .thenReturn(KnowledgeSearchResult.empty());
        when(repository.listVisibleDocuments(7L, "docs", 0, 10)).thenReturn(List.of(doc("d1")));
        when(repository.findChildChunksByDocumentId("d1"))
                .thenReturn(List.of(chunk("c2", "d1", "fallback child content")));
        when(chatModel.call(any(Prompt.class))).thenReturn(response(
                "{\"title\":\"回退页\",\"content\":\"回退[1]\",\"sourceChunkIds\":[\"c2\"]}", 1, 1));
        when(wikiService.saveBuilt(eq(7L), isNull(), any(), any(), any(), any(), any(), any(), anyList()))
                .thenReturn(detail("w-fallback", 1, List.of()));

        WikiBuildResult fallback = second.build(7L, new WikiBuildRequest(
                null, "fallback topic", null, "docs", null, null, null), "api");

        assertThat(fallback.success()).isTrue();
        verify(repository).listVisibleDocuments(7L, "docs", 0, 10);
    }

    @Test
    void buildNoSourcesThrowsValidationWithoutCallingLlm() {
        when(knowledgeService.search(eq(7L), eq("nothing"), any(KnowledgeSearchOptions.class)))
                .thenReturn(KnowledgeSearchResult.empty());

        assertThatThrownBy(() -> service.build(7L,
                new WikiBuildRequest(null, "nothing", null, null, null, null, null), "api"))
                .isInstanceOf(KnowledgeValidationException.class)
                .hasMessageContaining("知识源");
        verifyNoInteractions(chatModel);
        verify(wikiService, never()).saveBuilt(anyLong(), any(), any(), any(), any(), any(), any(), any(), anyList());
        verify(traceRecorder).record(eq("wiki_build"), anyString(), eq("error"), anyLong(), anyMap());
        verify(chatMetrics).recordWikiBuild(eq(false), anyLong());

        when(repository.findVisibleChunksByIds(eq(7L), anyCollection(), any(), any()))
                .thenReturn(List.of());
        assertThatThrownBy(() -> service.build(7L,
                new WikiBuildRequest(null, "t", null, null, null, List.of("missing"), null), "api"))
                .isInstanceOf(KnowledgeValidationException.class);
    }

    @Test
    void buildTruncatesSourcesToMaxChunksAndMaxChars() {
        properties.getRag().setWikiBuildMaxChunks(1);
        properties.getRag().setWikiBuildMaxChars(10);
        when(repository.findVisibleChunksByIds(eq(7L), anyCollection(), any(), any()))
                .thenReturn(List.of(
                        chunk("c1", "d1", "0123456789TAIL_MARKER"),
                        chunk("c2", "d2", "second chunk")));
        when(repository.findVisibleDocumentsByIds(eq(7L), anyCollection()))
                .thenReturn(List.of(doc("d1"), doc("d2")));
        when(chatModel.call(any(Prompt.class))).thenReturn(response(
                "{\"title\":\"T\",\"content\":\"C[1]\",\"sourceChunkIds\":[\"c1\"]}", 1, 1));
        stubNewSave("w", List.of());

        service.build(7L, new WikiBuildRequest(null, "t", null, null, null,
                List.of("c1", "c2"), null), "api");

        ArgumentCaptor<Prompt> promptCaptor = ArgumentCaptor.forClass(Prompt.class);
        verify(chatModel).call(promptCaptor.capture());
        String userPrompt = promptCaptor.getValue().getUserMessage().getText();
        assertThat(userPrompt)
                .contains("0123456789")
                .doesNotContain("TAIL_MARKER")
                .doesNotContain("chunkId=c2");
    }

    @Test
    void invalidLlmOutputsFailStrictValidationWithoutPersisting() {
        stubChunkSources();
        String[] outputs = {
                "not json at all",
                "{\"title\":\"T\",\"content\":\"C\",\"sourceChunkIds\":[\"cX\"]}",
                "{\"title\":\"T\",\"content\":\"C\",\"sourceChunkIds\":[]}",
                "{\"title\":\"\",\"content\":\"C\",\"sourceChunkIds\":[\"c1\"]}",
                "{\"title\":\"T\",\"content\":\"  \",\"sourceChunkIds\":[\"c1\"]}",
                "{\"title\":\"T\",\"content\":\"C\"}",
                "{\"title\":\"T\",\"content\":\"C\",\"sourceChunkIds\":[\"c1\",\"bogus\"]}"
        };
        ChatResponse[] responses = new ChatResponse[outputs.length];
        for (int i = 0; i < outputs.length; i++) {
            responses[i] = response(outputs[i], 0, 0);
        }
        when(chatModel.call(any(Prompt.class))).thenReturn(responses[0], java.util.Arrays.copyOfRange(responses, 1, responses.length));
        WikiBuildRequest request = new WikiBuildRequest(null, "t", null, null, null,
                List.of("c1"), null);

        for (int i = 0; i < outputs.length; i++) {
            WikiBuildResult result = service.build(7L, request, "api");
            assertThat(result.success()).as("case %d", i).isFalse();
            assertThat(result.wiki()).isNull();
            assertThat(result.error()).isNotBlank();
            assertThat(result.status()).isEqualTo("failed");
        }
        verify(wikiService, never()).saveBuilt(anyLong(), any(), any(), any(), any(),
                any(), any(), any(), anyList());
        verify(chatModel, times(outputs.length)).call(any(Prompt.class));
        verify(traceRecorder, times(outputs.length))
                .record(eq("wiki_build"), anyString(), eq("error"), anyLong(), anyMap());
        verify(chatMetrics, times(outputs.length)).recordWikiBuild(eq(false), anyLong());
    }

    @Test
    void llmExceptionAndTimeoutReturnFailureWithoutPersisting() {
        stubChunkSources();
        WikiBuildRequest request = new WikiBuildRequest(null, "t", null, null, null,
                List.of("c1"), null);
        when(chatModel.call(any(Prompt.class))).thenThrow(new RuntimeException("llm down"));

        WikiBuildResult failed = service.build(7L, request, "api");
        assertThat(failed.success()).isFalse();
        assertThat(failed.error()).contains("llm down");
        verify(wikiService, never()).saveBuilt(anyLong(), any(), any(), any(), any(),
                any(), any(), any(), anyList());

        properties.getRag().setWikiBuildTimeoutMs(20);
        when(chatModel.call(any(Prompt.class))).thenAnswer(invocation -> {
            Thread.sleep(400);
            return response("{\"title\":\"T\",\"content\":\"C\",\"sourceChunkIds\":[\"c1\"]}", 1, 1);
        });
        WikiBuildResult timeout = service.build(7L, request, "api");
        assertThat(timeout.success()).isFalse();
        assertThat(timeout.error()).contains("超时");
        verify(wikiService, never()).saveBuilt(anyLong(), any(), any(), any(), any(),
                any(), any(), any(), anyList());
    }

    @Test
    void updateAndRebuildReuseExistingSourceRefsAndBumpVersion() {
        KnowledgeWikiEntity existing = new KnowledgeWikiEntity();
        existing.setId("w1");
        existing.setOwnerUserId(7L);
        existing.setVisibility("shared");
        existing.setCollection("docs");
        existing.setTitle("旧标题");
        existing.setTopic("旧主题");
        existing.setContent("旧内容");
        existing.setStatus("stale");
        existing.setVersion(2);
        String refsJson = "[{\"citationIndex\":1,\"chunkId\":\"c1\",\"documentId\":\"d1\","
                + "\"contentHash\":\"hash-c1\",\"title\":\"Doc-d1\",\"sectionPath\":\"Sec-c1\","
                + "\"collection\":\"docs\"}]";
        existing.setSourceRefsJson(refsJson);
        List<WikiSourceRef> existingRefs = List.of(
                new WikiSourceRef(1, "c1", "d1", "hash-c1", "Doc-d1", "Sec-c1", "docs"));
        when(wikiService.findById("w1")).thenReturn(existing);
        when(wikiService.parseSourceRefs(refsJson)).thenReturn(existingRefs);
        when(repository.findVisibleChunksByIds(eq(7L), anyCollection(), any(), any()))
                .thenReturn(List.of(chunk("c1", "d1", "existing chunk content")));
        when(repository.findVisibleDocumentsByIds(eq(7L), anyCollection()))
                .thenReturn(List.of(doc("d1")));
        when(chatModel.call(any(Prompt.class))).thenReturn(response(
                "{\"title\":\"更新标题\",\"topic\":\"新主题\",\"content\":\"更新[1]\","
                        + "\"sourceChunkIds\":[\"c1\"]}", 20, 10));
        when(wikiService.saveBuilt(eq(7L), eq("w1"), any(), any(), any(), any(), any(), any(), anyList()))
                .thenReturn(detail("w1", 3, existingRefs));

        WikiBuildResult updated = service.build(7L, new WikiBuildRequest(
                "w1", "新主题", "旧标题", "docs", null, null, "private"), "api");

        assertThat(updated.success()).isTrue();
        assertThat(updated.wiki().version()).isEqualTo(3);
        verify(wikiService).saveBuilt(eq(7L), eq("w1"), eq("private"), eq("docs"),
                eq("更新标题"), eq("新主题"), any(), eq("更新[1]"), anyList());

        // Override source refs on rebuild.
        when(repository.findVisibleDocumentsByIds(eq(7L), anyCollection()))
                .thenReturn(List.of(doc("d2")));
        when(repository.findChildChunksByDocumentId("d2"))
                .thenReturn(List.of(chunk("c2", "d2", "override doc child")));
        when(chatModel.call(any(Prompt.class))).thenReturn(response(
                "{\"title\":\"重建标题\",\"content\":\"重建[1]\",\"sourceChunkIds\":[\"c2\"]}", 5, 3));
        when(wikiService.saveBuilt(eq(7L), eq("w1"), any(), any(), any(), any(), any(), any(), anyList()))
                .thenReturn(detail("w1", 4, List.of()));

        WikiBuildResult rebuilt = service.rebuild(7L, "w1", new WikiBuildRequest(
                null, null, null, null, List.of("d2"), null, null));

        assertThat(rebuilt.success()).isTrue();
        verify(repository).findChildChunksByDocumentId("d2");
    }

    @Test
    void updateRejectsOtherOwnerAndLlmFailurePreservesOldPage() {
        KnowledgeWikiEntity other = new KnowledgeWikiEntity();
        other.setId("w-other");
        other.setOwnerUserId(8L);
        other.setStatus("active");
        when(wikiService.findById("w-other")).thenReturn(other);
        assertThatThrownBy(() -> service.build(7L, new WikiBuildRequest(
                "w-other", "t", null, null, null, null, null), "api"))
                .isInstanceOf(KnowledgeValidationException.class)
                .hasMessageContaining("无权");
        verifyNoInteractions(chatModel);

        KnowledgeWikiEntity owned = new KnowledgeWikiEntity();
        owned.setId("w-owned");
        owned.setOwnerUserId(7L);
        owned.setStatus("active");
        owned.setCollection("docs");
        owned.setSourceRefsJson("[{\"citationIndex\":1,\"chunkId\":\"c1\",\"documentId\":\"d1\","
                + "\"contentHash\":\"hash-c1\",\"title\":\"Doc-d1\",\"sectionPath\":\"Sec-c1\","
                + "\"collection\":\"docs\"}]");
        when(wikiService.findById("w-owned")).thenReturn(owned);
        when(wikiService.parseSourceRefs(owned.getSourceRefsJson())).thenReturn(List.of(
                new WikiSourceRef(1, "c1", "d1", "hash-c1", "Doc-d1", "Sec-c1", "docs")));
        when(repository.findVisibleChunksByIds(eq(7L), anyCollection(), any(), any()))
                .thenReturn(List.of(chunk("c1", "d1", "existing chunk content")));
        when(repository.findVisibleDocumentsByIds(eq(7L), anyCollection()))
                .thenReturn(List.of(doc("d1")));
        when(chatModel.call(any(Prompt.class))).thenThrow(new RuntimeException("llm down"));

        WikiBuildResult result = service.build(7L, new WikiBuildRequest(
                "w-owned", "some topic", null, "docs", null, null, null), "api");
        assertThat(result.success()).isFalse();
        assertThat(result.error()).contains("llm down");
        verify(wikiService, never()).saveBuilt(anyLong(), any(), any(), any(), any(),
                any(), any(), any(), anyList());
    }

    @Test
    @SuppressWarnings("unchecked")
    void scheduledRefreshRespectsSwitchAndRedisLock() {
        assertThat(properties.getRag().isWikiAutoRefreshEnabled()).isTrue();

        properties.getRag().setWikiAutoRefreshEnabled(false);
        service.scheduledRefresh();
        verifyNoInteractions(wikiService);

        properties.getRag().setWikiAutoRefreshEnabled(true);
        when(wikiService.findStaleWikis(5)).thenReturn(List.of());
        service.scheduledRefresh();
        verify(wikiService).findStaleWikis(5);
        assertThat(service.refreshStaleWikis(5)).isZero();

        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(valueOps);
        when(valueOps.setIfAbsent(eq("harness:wiki:refresh:w1"), eq("1"), any(Duration.class)))
                .thenReturn(false);
        ReflectionTestUtils.setField(service, "redisTemplate", redis);
        KnowledgeWikiEntity stale = new KnowledgeWikiEntity();
        stale.setId("w1");
        stale.setOwnerUserId(7L);
        stale.setStatus("stale");
        when(wikiService.findStaleWikis(5)).thenReturn(List.of(stale));

        assertThat(service.refreshStaleWikis(5)).isZero();
        verifyNoInteractions(chatModel);

        // Lock unavailable (Redis error) -> best-effort rebuild attempt, validation failure swallowed.
        when(valueOps.setIfAbsent(anyString(), anyString(), any(Duration.class)))
                .thenThrow(new RuntimeException("redis down"));
        when(wikiService.findById("w1")).thenReturn(stale);
        when(wikiService.parseSourceRefs(null)).thenReturn(List.of());
        assertThat(service.refreshStaleWikis(5)).isZero();
    }

    @Test
    void parseResponseDedupesSourceIdsAndAcceptsFencedJson() {
        List<WikiBuildCandidate> candidates = List.of(
                new WikiBuildCandidate("c1", "d1", "T1", null, "A", "h1", null),
                new WikiBuildCandidate("c2", "d2", "T2", null, "B", "h2", null));
        String raw = "```json\n{\"title\":\"T\",\"topic\":\"Tp\",\"summary\":\"S\","
                + "\"content\":\"C[1]\",\"sourceChunkIds\":[\"c1\",\"c1\",\"c2\"]}\n```";
        assertThat(service.parseResponse(raw, candidates)).isPresent().get().satisfies(parsed -> {
            assertThat(parsed.title()).isEqualTo("T");
            assertThat(parsed.topic()).isEqualTo("Tp");
            assertThat(parsed.content()).isEqualTo("C[1]");
            assertThat(parsed.sourceChunkIds()).containsExactly("c1", "c2");
        });
        assertThat(service.parseResponse("", candidates)).isEmpty();
        assertThat(service.parseResponse("[1,2]", candidates)).isEmpty();
        assertThat(service.parseResponse("{\"title\":\"T\",\"content\":\"C\",\"sourceChunkIds\":[\"c1\",\"nope\"]}",
                candidates)).isEmpty();
    }
}
