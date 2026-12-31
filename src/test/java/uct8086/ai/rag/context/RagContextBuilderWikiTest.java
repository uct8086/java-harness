package uct8086.ai.rag.context;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.observability.TraceRecorder;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import uct8086.ai.rag.knowledge.KnowledgeService;
import uct8086.ai.rag.model.KnowledgeHit;
import uct8086.ai.rag.model.KnowledgeSearchOptions;
import uct8086.ai.rag.model.KnowledgeSearchResult;
import uct8086.ai.rag.model.WikiSearchHit;
import uct8086.ai.rag.model.WikiSourceRef;
import uct8086.ai.rag.persistence.KnowledgeWikiEntity;
import uct8086.ai.rag.wiki.KnowledgeWikiService;

class RagContextBuilderWikiTest {

    private KnowledgeService knowledgeService;
    private KnowledgeWikiService wikiService;
    private HarnessProperties properties;
    private TraceRecorder traceRecorder;
    private RagContextBuilder builder;

    @BeforeEach
    void setUp() {
        knowledgeService = mock(KnowledgeService.class);
        wikiService = mock(KnowledgeWikiService.class);
        properties = new HarnessProperties();
        traceRecorder = mock(TraceRecorder.class);
        builder = new RagContextBuilder(knowledgeService, properties);
        ReflectionTestUtils.setField(builder, "wikiService", wikiService);
        ReflectionTestUtils.setField(builder, "traceRecorder", traceRecorder);
    }

    private static KnowledgeWikiEntity wiki(String id, String status, String content) {
        KnowledgeWikiEntity w = new KnowledgeWikiEntity();
        w.setId(id);
        w.setOwnerUserId(7L);
        w.setVisibility("shared");
        w.setCollection("docs");
        w.setTitle("页面标题-" + id);
        w.setTopic("系统架构");
        w.setSummary("摘要-" + id);
        w.setContent(content);
        w.setStatus(status);
        w.setVersion(2);
        return w;
    }

    private static WikiSourceRef ref(int index, String chunkId, String documentId) {
        return new WikiSourceRef(index, chunkId, documentId, "hash-" + chunkId,
                "Doc-" + documentId, "Sec-" + documentId, "docs");
    }

    private static KnowledgeHit classicHit() {
        return new KnowledgeHit("cc1", "dd1", "ClassicDoc", "Sec", "classic content",
                null, 0.5, "hash-cc1", "docs", 0);
    }

    private static KnowledgeSearchResult classicResult() {
        return new KnowledgeSearchResult(List.of(classicHit()), "hybrid", 1, 1, 0, false);
    }

    @Test
    void synthesisQueryHitsWikiAndInjectsWikiBlockWithCitationsAndTrace() {
        String query = "请总结一下系统架构的演变";
        KnowledgeWikiEntity w1 = wiki("w1", "active", "架构正文内容 [1][2]");
        List<WikiSourceRef> refs = List.of(ref(1, "c1", "d1"), ref(2, "c2", "d2"));
        when(wikiService.search(7L, query, 1)).thenReturn(List.of(new WikiSearchHit(w1, refs, 0.9)));

        RagContext context = builder.build(7L, query);

        assertThat(context.isEmpty()).isFalse();
        assertThat(context.route()).isEqualTo("wiki");
        assertThat(context.strategy()).isEqualTo("wiki");
        assertThat(context.injectedChunkIds()).containsExactly("c1", "c2");
        assertThat(context.citations()).hasSize(1);
        RagCitation citation = context.citations().get(0);
        assertThat(citation.citationIndex()).isEqualTo(1);
        assertThat(citation.wikiId()).isEqualTo("w1");
        assertThat(citation.title()).isEqualTo("页面标题-w1");
        assertThat(citation.sourceRefs()).containsExactlyElementsOf(refs);
        assertThat(context.text())
                .contains("## Relevant Knowledge (Wiki)")
                .contains(RagContextBuilder.SAFETY_NOTICE)
                .contains("[1] 页面标题-w1 / topic: 系统架构 / collection: docs / score: 0.9000")
                .contains("架构正文内容 [1][2]")
                .contains("[1] 来源: Doc-d1 / Sec-d1 / documentId=d1 / chunkId=c1")
                .contains("[1] 来源: Doc-d2 / Sec-d2 / documentId=d2 / chunkId=c2")
                .contains("wiki_search / wiki_read")
                .contains("knowledge_search")
                .contains("不要编造");
        assertThat(context.text().length()).isLessThanOrEqualTo(properties.getRag().getInjectMaxChars());
        assertThat(context.estimatedTokens()).isEqualTo(Math.max(1, context.text().length() / 2));
        verifyNoInteractions(knowledgeService);
        verify(wikiService).search(7L, query, 1);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> routeCaptor = ArgumentCaptor.forClass(Map.class);
        verify(traceRecorder).record(eq("rag_route"), anyString(), eq("ok"), anyLong(),
                routeCaptor.capture());
        assertThat(routeCaptor.getValue())
                .containsEntry("route", "wiki")
                .containsEntry("reason", "wiki_hit")
                .containsEntry("wikiIds", List.of("w1"))
                .containsEntry("wikiFirst", true);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> retrieveCaptor = ArgumentCaptor.forClass(Map.class);
        verify(traceRecorder).record(eq("rag_retrieve"), anyString(), eq("ok"), anyLong(),
                retrieveCaptor.capture());
        assertThat(retrieveCaptor.getValue())
                .containsEntry("route", "wiki")
                .containsEntry("strategy", "wiki")
                .containsEntry("wikiIds", List.of("w1"))
                .containsEntry("injectedIds", List.of("c1", "c2"))
                .containsEntry("injectedChunkIds", List.of("c1", "c2"))
                .containsKey("citations")
                .containsKey("chars")
                .containsKey("estimatedTokens");
        verify(traceRecorder).record(eq("context_build"), anyString(), eq("ok"), anyLong(), anyMap());
    }

    @Test
    void nonSynthesisQueryUsesClassicAndRecordsNotSynthesisReason() {
        String query = "如何配置服务端口";
        when(knowledgeService.search(eq(7L), eq(query), any(KnowledgeSearchOptions.class)))
                .thenReturn(classicResult());

        RagContext context = builder.build(7L, query);

        assertThat(context.route()).isEqualTo("classic");
        assertThat(context.text()).contains("## Relevant Documents").doesNotContain("Relevant Knowledge (Wiki)");
        verifyNoInteractions(wikiService);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> routeCaptor = ArgumentCaptor.forClass(Map.class);
        verify(traceRecorder).record(eq("rag_route"), anyString(), eq("ok"), anyLong(),
                routeCaptor.capture());
        assertThat(routeCaptor.getValue())
                .containsEntry("route", "classic")
                .containsEntry("reason", "not_synthesis");
    }

    @Test
    void wikiMissFallsBackToClassicWithNoWikiHitReason() {
        String query = "请综述系统整体设计";
        when(wikiService.search(7L, query, 1)).thenReturn(List.of());
        when(knowledgeService.search(eq(7L), eq(query), any(KnowledgeSearchOptions.class)))
                .thenReturn(classicResult());

        RagContext context = builder.build(7L, query);

        assertThat(context.route()).isEqualTo("classic");
        assertThat(context.text()).contains("## Relevant Documents");
        verify(wikiService).search(7L, query, 1);
        verify(knowledgeService).search(eq(7L), eq(query), any(KnowledgeSearchOptions.class));
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> routeCaptor = ArgumentCaptor.forClass(Map.class);
        verify(traceRecorder).record(eq("rag_route"), anyString(), eq("ok"), anyLong(),
                routeCaptor.capture());
        assertThat(routeCaptor.getValue())
                .containsEntry("route", "classic")
                .containsEntry("reason", "no_wiki_hit");
    }

    @Test
    void staleWikiHitIsExcludedAndFallsBackToClassic() {
        String query = "总结一下历史";
        KnowledgeWikiEntity stale = wiki("w-stale", "stale", "STALE_WIKI_CONTENT");
        when(wikiService.search(7L, query, 1))
                .thenReturn(List.of(new WikiSearchHit(stale, List.of(ref(1, "c1", "d1")), 0.9)));
        when(knowledgeService.search(eq(7L), eq(query), any(KnowledgeSearchOptions.class)))
                .thenReturn(classicResult());

        RagContext context = builder.build(7L, query);

        assertThat(context.route()).isEqualTo("classic");
        assertThat(context.text()).contains("## Relevant Documents")
                .doesNotContain("STALE_WIKI_CONTENT");
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> routeCaptor = ArgumentCaptor.forClass(Map.class);
        verify(traceRecorder).record(eq("rag_route"), anyString(), eq("ok"), anyLong(),
                routeCaptor.capture());
        assertThat(routeCaptor.getValue())
                .containsEntry("route", "classic")
                .containsEntry("reason", "no_wiki_hit");
    }

    @Test
    void wikiErrorFallsBackToClassicWithWikiErrorReason() {
        String query = "对比两个方案";
        when(wikiService.search(7L, query, 1)).thenThrow(new RuntimeException("wiki db down"));
        when(knowledgeService.search(eq(7L), eq(query), any(KnowledgeSearchOptions.class)))
                .thenReturn(classicResult());

        RagContext context = builder.build(7L, query);

        assertThat(context.route()).isEqualTo("classic");
        assertThat(context.text()).contains("## Relevant Documents");
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> routeCaptor = ArgumentCaptor.forClass(Map.class);
        verify(traceRecorder).record(eq("rag_route"), anyString(), eq("ok"), anyLong(),
                routeCaptor.capture());
        assertThat(routeCaptor.getValue())
                .containsEntry("route", "classic")
                .containsEntry("reason", "wiki_error");
    }

    @Test
    void bothWikiAndClassicEmptyReturnRouteNone() {
        String query = "总结全部内容";
        when(wikiService.search(7L, query, 1)).thenReturn(List.of());
        when(knowledgeService.search(eq(7L), eq(query), any(KnowledgeSearchOptions.class)))
                .thenReturn(KnowledgeSearchResult.empty());

        RagContext context = builder.build(7L, query);

        assertThat(context.isEmpty()).isTrue();
        assertThat(context.route()).isEqualTo("none");
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> routeCaptor = ArgumentCaptor.forClass(Map.class);
        verify(traceRecorder).record(eq("rag_route"), anyString(), eq("ok"), anyLong(),
                routeCaptor.capture());
        assertThat(routeCaptor.getValue())
                .containsEntry("route", "none")
                .containsEntry("reason", "no_wiki_hit");
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> retrieveCaptor = ArgumentCaptor.forClass(Map.class);
        verify(traceRecorder).record(eq("rag_retrieve"), anyString(), eq("skipped"), anyLong(),
                retrieveCaptor.capture());
        assertThat(retrieveCaptor.getValue()).containsEntry("route", "none");
    }

    @Test
    void wikiContentIsTruncatedToWikiMaxCharsAndTotalBudget() {
        properties.getRag().setWikiMaxChars(200);
        properties.getRag().setInjectMaxChars(600);
        String query = "总结系统";
        KnowledgeWikiEntity w1 = wiki("w1", "active", "A".repeat(400) + "TAIL_MARKER");
        when(wikiService.search(7L, query, 1))
                .thenReturn(List.of(new WikiSearchHit(w1, List.of(ref(1, "c1", "d1")), 0.8)));

        RagContext context = builder.build(7L, query);

        assertThat(context.route()).isEqualTo("wiki");
        assertThat(context.citations()).hasSize(1);
        assertThat(context.text().length()).isLessThanOrEqualTo(600);
        assertThat(context.text()).contains("…").doesNotContain("TAIL_MARKER");
    }

    @Test
    void wikiMaxPagesLimitsInjectedPages() {
        properties.getRag().setWikiMaxPages(1);
        String query = "概览所有主题";
        KnowledgeWikiEntity w1 = wiki("w1", "active", "first page content");
        KnowledgeWikiEntity w2 = wiki("w2", "active", "SECOND_PAGE_CONTENT");
        when(wikiService.search(7L, query, 1)).thenReturn(List.of(
                new WikiSearchHit(w1, List.of(ref(1, "c1", "d1")), 0.9),
                new WikiSearchHit(w2, List.of(ref(1, "c2", "d2")), 0.8)));

        RagContext context = builder.build(7L, query);

        verify(wikiService).search(7L, query, 1);
        assertThat(context.citations()).hasSize(1);
        assertThat(context.text()).contains("first page content")
                .doesNotContain("SECOND_PAGE_CONTENT");
    }

    @Test
    void wikiFooterOmitsToolHintWhenToolsDisabled() {
        properties.getRag().setToolsEnabled(false);
        String query = "总结系统";
        when(wikiService.search(7L, query, 1)).thenReturn(List.of(
                new WikiSearchHit(wiki("w1", "active", "wiki body"),
                        List.of(ref(1, "c1", "d1")), 0.9)));

        RagContext context = builder.build(7L, query);

        assertThat(context.route()).isEqualTo("wiki");
        assertThat(context.text())
                .contains("引用资料时请注明来源")
                .contains("不要编造")
                .doesNotContain("wiki_search")
                .doesNotContain("knowledge_search");
    }

    @Test
    void wikiFirstDisabledUsesClassic() {
        properties.getRag().setWikiFirstEnabled(false);
        String query = "总结系统";
        when(knowledgeService.search(eq(7L), eq(query), any(KnowledgeSearchOptions.class)))
                .thenReturn(classicResult());

        RagContext context = builder.build(7L, query);

        assertThat(context.route()).isEqualTo("classic");
        verifyNoInteractions(wikiService);
    }

    @Test
    void synthesisQueryDetectionUsesConfiguredKeywords() {
        List<String> defaults = properties.getRag().getWikiFirstKeywords();
        assertThat(RagContextBuilder.isSynthesisQuery("请帮我总结一下架构", defaults)).isTrue();
        assertThat(RagContextBuilder.isSynthesisQuery("对比方案A和方案B", defaults)).isTrue();
        assertThat(RagContextBuilder.isSynthesisQuery("怎么配置端口", defaults)).isFalse();
        assertThat(RagContextBuilder.isSynthesisQuery(" ", defaults)).isFalse();
        assertThat(RagContextBuilder.isSynthesisQuery(null, defaults)).isFalse();
        assertThat(RagContextBuilder.isSynthesisQuery("请帮我总结", List.of())).isFalse();
        assertThat(RagContextBuilder.isSynthesisQuery("theme overview", List.of("OVERVIEW"))).isTrue();
    }
}
