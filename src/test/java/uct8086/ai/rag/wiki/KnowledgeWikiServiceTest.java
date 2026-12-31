package uct8086.ai.rag.wiki;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.observability.TraceRecorder;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import uct8086.ai.rag.model.KnowledgeNotFoundException;
import uct8086.ai.rag.model.KnowledgeValidationException;
import uct8086.ai.rag.model.KnowledgeWikiDetail;
import uct8086.ai.rag.model.WikiSearchHit;
import uct8086.ai.rag.model.WikiSourceRef;
import uct8086.ai.rag.persistence.KnowledgeWikiEntity;
import uct8086.ai.rag.persistence.KnowledgeWikiMapper;

class KnowledgeWikiServiceTest {

    private KnowledgeWikiMapper mapper;
    private HarnessProperties properties;
    private ObjectMapper objectMapper;
    private TraceRecorder traceRecorder;
    private KnowledgeWikiService service;

    @BeforeEach
    void setUp() {
        mapper = mock(KnowledgeWikiMapper.class);
        properties = new HarnessProperties();
        objectMapper = new ObjectMapper();
        traceRecorder = mock(TraceRecorder.class);
        service = new KnowledgeWikiService(mapper, objectMapper, properties);
        ReflectionTestUtils.setField(service, "traceRecorder", traceRecorder);
    }

    private String refsJson(WikiSourceRef... refs) {
        return service.serializeSourceRefs(List.of(refs));
    }

    private static WikiSourceRef ref(int index, String chunkId, String documentId) {
        return new WikiSourceRef(index, chunkId, documentId, "hash-" + chunkId, "Doc-" + documentId,
                "Sec-" + documentId, "docs");
    }

    private KnowledgeWikiEntity wiki(String id, Long owner, String visibility, String status,
                                     String collection, String title, String topic, String content,
                                     String sourceRefsJson) {
        KnowledgeWikiEntity e = new KnowledgeWikiEntity();
        e.setId(id);
        e.setOwnerUserId(owner);
        e.setVisibility(visibility);
        e.setStatus(status);
        e.setCollection(collection);
        e.setTitle(title);
        e.setTopic(topic);
        e.setSummary("summary-" + id);
        e.setContent(content);
        e.setSourceRefsJson(sourceRefsJson);
        e.setVersion(1);
        e.setCreatedAt(LocalDateTime.now().minusDays(1));
        e.setUpdatedAt(LocalDateTime.now());
        return e;
    }

    @Test
    void listReturnsDetailsWithParsedSourceRefsAndPassesFilters() {
        KnowledgeWikiEntity w1 = wiki("w1", 7L, "shared", "active", "docs", "Title1", "Topic1",
                "Content1", refsJson(ref(1, "c1", "d1")));
        KnowledgeWikiEntity w2 = wiki("w2", 8L, "shared", "stale", "docs", "Title2", "Topic2",
                "Content2", "not-json");
        when(mapper.findVisible(7L, null, "docs", "主题")).thenReturn(List.of(w1, w2));

        List<KnowledgeWikiDetail> details = service.list(7L, "  ", " docs ", " 主题 ");

        assertThat(details).hasSize(2);
        assertThat(details.get(0).wikiId()).isEqualTo("w1");
        assertThat(details.get(0).sourceRefs()).hasSize(1);
        assertThat(details.get(0).sourceRefs().get(0).chunkId()).isEqualTo("c1");
        assertThat(details.get(0).sourceRefs().get(0).documentId()).isEqualTo("d1");
        assertThat(details.get(1).sourceRefs()).isEmpty();
        verify(mapper).findVisible(7L, null, "docs", "主题");
        assertThat(service.list(null, null, null, null)).isEmpty();
    }

    @Test
    void getReadAndFindByTitleReturnVisiblePagesOnly() {
        KnowledgeWikiEntity w1 = wiki("w1", 7L, "shared", "active", "docs", "Title1", "Topic1",
                "Content1", refsJson(ref(1, "c1", "d1")));
        when(mapper.findVisibleById(7L, "w1")).thenReturn(w1);
        when(mapper.findVisibleById(7L, "hidden")).thenReturn(null);
        when(mapper.findVisibleByTitle(7L, "Title1")).thenReturn(w1);

        assertThat(service.get(7L, "w1").title()).isEqualTo("Title1");
        assertThat(service.read(7L, "w1").sourceRefs()).hasSize(1);
        assertThat(service.get(7L, "hidden")).isNull();
        assertThat(service.findByTitle(7L, "Title1").wikiId()).isEqualTo("w1");
        assertThat(service.get(null, "w1")).isNull();
        assertThat(service.get(7L, " ")).isNull();
        assertThat(service.findByTitle(7L, " ")).isNull();
    }

    @Test
    void searchUsesFulltextAndExcludesStaleOrArchivedPages() {
        KnowledgeWikiEntity active = wiki("w1", 7L, "shared", "active", "docs", "Title1", "Topic1",
                "Content1", refsJson(ref(1, "c1", "d1")));
        active.setScore(0.85);
        KnowledgeWikiEntity stale = wiki("w2", 7L, "shared", "stale", "docs", "Title2", "Topic2",
                "Content2", refsJson(ref(1, "c2", "d2")));
        when(mapper.searchFulltext(7L, "主题", 5)).thenReturn(List.of(active, stale));

        List<WikiSearchHit> hits = service.search(7L, "主题", 5);

        assertThat(hits).hasSize(1);
        assertThat(hits.get(0).wikiId()).isEqualTo("w1");
        assertThat(hits.get(0).score()).isEqualTo(0.85);
        assertThat(hits.get(0).sourceRefs()).hasSize(1);
        verify(mapper).searchFulltext(7L, "主题", 5);
        verify(mapper, never()).searchLike(anyLong(), anyList(), anyInt());
        assertThat(service.search(7L, " ", 5)).isEmpty();
        assertThat(service.search(7L, "主题", 0)).isEmpty();
    }

    @Test
    void searchFallsBackToLikeWhenFulltextEmpty() {
        KnowledgeWikiEntity entity = wiki("w1", 7L, "shared", "active", "docs", "标题", "主题",
                "总结内容", refsJson(ref(1, "c1", "d1")));
        when(mapper.searchFulltext(7L, "系统总结", 3)).thenReturn(List.of());
        when(mapper.searchLike(eq(7L), anyList(), eq(3))).thenReturn(List.of(entity));

        List<WikiSearchHit> hits = service.search(7L, "系统总结", 3);

        assertThat(hits).hasSize(1);
        assertThat(hits.get(0).score()).isGreaterThan(0.0);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<String>> kwCaptor = ArgumentCaptor.forClass(List.class);
        verify(mapper).searchLike(eq(7L), kwCaptor.capture(), eq(3));
        assertThat(kwCaptor.getValue()).contains("系统", "总结");
    }

    @Test
    void searchFallsBackToLikeWhenFulltextThrowsAndDegradesOnLikeError() {
        KnowledgeWikiEntity entity = wiki("w1", 7L, "shared", "active", "docs", "标题", "主题",
                "内容", refsJson(ref(1, "c1", "d1")));
        when(mapper.searchFulltext(7L, "query", 3)).thenThrow(new RuntimeException("ngram down"));
        when(mapper.searchLike(eq(7L), anyList(), eq(3))).thenReturn(List.of(entity));

        assertThat(service.search(7L, "query", 3)).hasSize(1);

        when(mapper.searchLike(eq(7L), anyList(), eq(3))).thenThrow(new RuntimeException("db down"));
        assertThat(service.search(7L, "query", 3)).isEmpty();
    }

    @Test
    void archiveRequiresOwnerAndMarksPageArchived() {
        KnowledgeWikiEntity owned = wiki("w1", 7L, "shared", "active", "docs", "Title1", "Topic1",
                "Content1", refsJson());
        when(mapper.selectById("w1")).thenReturn(owned);
        when(mapper.markArchived(eq("w1"), any(LocalDateTime.class))).thenReturn(1);

        assertThat(service.archive(7L, "w1")).isTrue();
        assertThat(service.delete(7L, "w1")).isTrue();
        verify(mapper, org.mockito.Mockito.times(2)).markArchived(eq("w1"), any(LocalDateTime.class));

        KnowledgeWikiEntity other = wiki("w2", 8L, "shared", "active", "docs", "Title2", "Topic2",
                "Content2", refsJson());
        when(mapper.selectById("w2")).thenReturn(other);
        assertThat(service.archive(7L, "w2")).isFalse();
        verify(mapper, never()).markArchived(eq("w2"), any(LocalDateTime.class));

        assertThat(service.archive(7L, " ")).isFalse();
        assertThat(service.archive(null, "w1")).isFalse();
    }

    @Test
    void saveBuiltCreatesNewPageWithVersionOne() throws Exception {
        List<WikiSourceRef> refs = List.of(ref(1, "c1", "d1"));
        KnowledgeWikiDetail detail = service.saveBuilt(7L, null, null, "docs",
                " 我的 Wiki ", "主题", "摘要", "正文[1]", refs);

        assertThat(detail.wikiId()).isNotBlank();
        assertThat(detail.ownerUserId()).isEqualTo(7L);
        assertThat(detail.visibility()).isEqualTo("shared");
        assertThat(detail.collection()).isEqualTo("docs");
        assertThat(detail.title()).isEqualTo("我的 Wiki");
        assertThat(detail.topic()).isEqualTo("主题");
        assertThat(detail.summary()).isEqualTo("摘要");
        assertThat(detail.content()).isEqualTo("正文[1]");
        assertThat(detail.status()).isEqualTo("active");
        assertThat(detail.version()).isEqualTo(1);
        assertThat(detail.lastBuiltAt()).isNotNull();
        assertThat(detail.sourceRefs()).containsExactlyElementsOf(refs);

        ArgumentCaptor<KnowledgeWikiEntity> captor = ArgumentCaptor.forClass(KnowledgeWikiEntity.class);
        verify(mapper).insert(captor.capture());
        KnowledgeWikiEntity saved = captor.getValue();
        assertThat(saved.getId()).isEqualTo(detail.wikiId());
        assertThat(saved.getOwnerUserId()).isEqualTo(7L);
        assertThat(saved.getStatus()).isEqualTo("active");
        assertThat(saved.getVersion()).isEqualTo(1);
        List<?> parsedList = objectMapper.readValue(saved.getSourceRefsJson(), List.class);
        Map<?, ?> parsed = (Map<?, ?>) parsedList.get(0);
        assertThat(parsed.get("chunkId")).isEqualTo("c1");
        assertThat(parsed.get("citationIndex")).isEqualTo(1);

        assertThatThrownBy(() -> service.saveBuilt(7L, null, "public", null, "T", null, null, "C", refs))
                .isInstanceOf(KnowledgeValidationException.class);
        assertThatThrownBy(() -> service.saveBuilt(7L, null, null, null, " ", null, null, "C", refs))
                .isInstanceOf(KnowledgeValidationException.class);
        assertThatThrownBy(() -> service.saveBuilt(7L, null, null, null, "T", null, null, " ", refs))
                .isInstanceOf(KnowledgeValidationException.class);
    }

    @Test
    void saveBuiltUpdatesOwnedPageBumpsVersionAndResetsActive() {
        LocalDateTime oldCreated = LocalDateTime.now().minusDays(3);
        LocalDateTime oldBuilt = LocalDateTime.now().minusDays(2);
        KnowledgeWikiEntity existing = wiki("w1", 7L, "shared", "stale", "old", "Old", "OldTopic",
                "Old content", refsJson(ref(1, "c1", "d1")));
        existing.setVersion(2);
        existing.setCreatedAt(oldCreated);
        existing.setLastBuiltAt(oldBuilt);
        when(mapper.selectById("w1")).thenReturn(existing);
        List<WikiSourceRef> refs = List.of(ref(1, "c2", "d2"));

        KnowledgeWikiDetail detail = service.saveBuilt(7L, "w1", "private", "new",
                "New title", "New topic", "New summary", "New content", refs);

        assertThat(detail.wikiId()).isEqualTo("w1");
        assertThat(detail.version()).isEqualTo(3);
        assertThat(detail.status()).isEqualTo("active");
        assertThat(detail.visibility()).isEqualTo("private");
        assertThat(detail.collection()).isEqualTo("new");
        assertThat(detail.title()).isEqualTo("New title");
        assertThat(detail.content()).isEqualTo("New content");
        assertThat(detail.createdAt()).isEqualTo(oldCreated);
        assertThat(detail.lastBuiltAt()).isAfter(oldBuilt);
        assertThat(detail.sourceRefs()).containsExactlyElementsOf(refs);
        verify(mapper).updateById(existing);

        KnowledgeWikiEntity other = wiki("w2", 8L, "shared", "active", "docs", "T", "T",
                "C", refsJson());
        when(mapper.selectById("w2")).thenReturn(other);
        assertThatThrownBy(() -> service.saveBuilt(7L, "w2", null, null, "T", null, null, "C", refs))
                .isInstanceOf(KnowledgeValidationException.class);
        when(mapper.selectById("missing")).thenReturn(null);
        assertThatThrownBy(() -> service.saveBuilt(7L, "missing", null, null, "T", null, null, "C", refs))
                .isInstanceOf(KnowledgeNotFoundException.class);
    }

    @Test
    void markStaleByDocumentIdsMatchesDocumentOrChunkIdsAndRecordsTrace() {
        KnowledgeWikiEntity w1 = wiki("w1", 7L, "shared", "active", "docs", "W1", "T",
                "C", refsJson(ref(1, "c1", "d1")));
        KnowledgeWikiEntity w2 = wiki("w2", 7L, "shared", "active", "docs", "W2", "T",
                "C", refsJson(ref(1, "c2", "d2")));
        KnowledgeWikiEntity w3 = wiki("w3", 7L, "shared", "active", "docs", "W3", "T",
                "C", refsJson(ref(1, "c3", "d3")));
        KnowledgeWikiEntity w4 = wiki("w4", 7L, "shared", "active", "docs", "W4", "T",
                "C", "bad-json");
        when(mapper.findAllActive()).thenReturn(List.of(w1, w2, w3, w4));
        when(mapper.markStale(eq("w1"), any(LocalDateTime.class))).thenReturn(1);
        when(mapper.markStale(eq("w2"), any(LocalDateTime.class))).thenReturn(1);

        List<String> staleIds = service.markStaleByDocumentIds(List.of("d1", "c2"));

        assertThat(staleIds).containsExactly("w1", "w2");
        verify(mapper).markStale(eq("w1"), any(LocalDateTime.class));
        verify(mapper).markStale(eq("w2"), any(LocalDateTime.class));
        verify(mapper, never()).markStale(eq("w3"), any(LocalDateTime.class));
        verify(mapper, never()).markStale(eq("w4"), any(LocalDateTime.class));
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> attrsCaptor = ArgumentCaptor.forClass(Map.class);
        verify(traceRecorder).record(eq("wiki_stale"), anyString(), eq("ok"), anyLong(),
                attrsCaptor.capture());
        assertThat(attrsCaptor.getValue())
                .containsEntry("wikiIds", List.of("w1", "w2"))
                .containsEntry("reason", "documents_changed");
        @SuppressWarnings("unchecked")
        List<String> docIds = (List<String>) attrsCaptor.getValue().get("docIds");
        assertThat(docIds).contains("d1", "c2");
    }

    @Test
    void markStaleDegradesOnEmptyInputOrDatabaseFailureOrPartialFailure() {
        assertThat(service.markStaleByDocumentIds(List.of())).isEmpty();
        verifyNoInteractions(mapper);

        when(mapper.findAllActive()).thenThrow(new RuntimeException("db down"));
        assertThat(service.markStaleByDocumentIds(List.of("d1"))).isEmpty();

        KnowledgeWikiEntity w1 = wiki("w1", 7L, "shared", "active", "docs", "W1", "T",
                "C", refsJson(ref(1, "c1", "d1")));
        KnowledgeWikiEntity w2 = wiki("w2", 7L, "shared", "active", "docs", "W2", "T",
                "C", refsJson(ref(1, "c2", "d1")));
        org.mockito.Mockito.doReturn(List.of(w1, w2)).when(mapper).findAllActive();
        when(mapper.markStale(eq("w1"), any(LocalDateTime.class)))
                .thenThrow(new RuntimeException("update failed"));
        when(mapper.markStale(eq("w2"), any(LocalDateTime.class))).thenReturn(1);
        assertThat(service.markStaleByDocumentIds(List.of("d1"))).containsExactly("w2");
    }

    @Test
    void findStaleWikisFindByIdAndJsonRoundTrip() {
        KnowledgeWikiEntity stale = wiki("w1", 7L, "shared", "stale", "docs", "T", "T", "C", refsJson());
        when(mapper.findStaleLimited(50)).thenReturn(List.of(stale));

        assertThat(service.findStaleWikis(999)).containsExactly(stale);
        verify(mapper).findStaleLimited(50);
        assertThat(service.findById("w1")).isNull();
        when(mapper.selectById("w1")).thenReturn(stale);
        assertThat(service.findById("w1")).isSameAs(stale);
        assertThat(service.findById(" ")).isNull();

        List<WikiSourceRef> refs = List.of(ref(1, "c1", "d1"), ref(2, "c2", "d2"));
        String json = service.serializeSourceRefs(refs);
        assertThat(service.parseSourceRefs(json)).containsExactlyElementsOf(refs);
        assertThat(service.parseSourceRefs(null)).isEmpty();
        assertThat(service.parseSourceRefs("{bad")).isEmpty();
    }
}
