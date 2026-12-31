package uct8086.ai.rag.knowledge;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.observability.TraceRecorder;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import uct8086.ai.rag.chunk.TextChunker;
import uct8086.ai.rag.model.KnowledgeIngestCommand;
import uct8086.ai.rag.model.KnowledgeIngestResult;
import uct8086.ai.rag.model.KnowledgeNotFoundException;
import uct8086.ai.rag.model.KnowledgeValidationException;
import uct8086.ai.rag.persistence.KnowledgeChunkEntity;
import uct8086.ai.rag.persistence.KnowledgeDocumentEntity;
import uct8086.ai.rag.persistence.KnowledgeRepository;

class KnowledgeIngestServiceTest {

    private KnowledgeRepository repository;
    private KnowledgeVectorService vectorService;
    private HarnessProperties properties;
    private KnowledgeIngestService service;
    private TraceRecorder traceRecorder;

    @BeforeEach
    void setUp() {
        repository = mock(KnowledgeRepository.class);
        vectorService = mock(KnowledgeVectorService.class);
        properties = new HarnessProperties();
        properties.getRag().setChunkSize(40);
        properties.getRag().setChunkOverlap(8);
        properties.getRag().setParentChunkSize(120);
        TextChunker chunker = new TextChunker(properties);
        traceRecorder = mock(TraceRecorder.class);
        service = new KnowledgeIngestService(repository, vectorService, chunker,
                properties, new ObjectMapper());
        ReflectionTestUtils.setField(service, "traceRecorder", traceRecorder);
    }

    private static String longContent() {
        String sentence = "这是用于测试知识库分块的内容句子。";
        return String.join("", java.util.Collections.nCopies(12, sentence));
    }

    @Test
    void ingestWritesDocumentWhitelistedChunksAndIndexesOnlyChildren() {
        when(vectorService.index(any(), anyList())).thenReturn(true);
        Map<String, Object> metadata = new HashMap<>();
        metadata.put("source", "wiki");
        metadata.put("author", "alice");
        metadata.put("page", 3);
        metadata.put("userId", 999);
        metadata.put("visibility", "private");
        metadata.put("type", "memory");
        metadata.put("nested", Map.of("a", 1));
        String content = longContent();

        KnowledgeIngestResult result = service.ingest(7L, new KnowledgeIngestCommand(
                content, "  测试文档  ", "docs", null, metadata, null, null, null));

        assertThat(result.success()).isTrue();
        assertThat(result.deduplicated()).isFalse();
        assertThat(result.status()).isEqualTo("active");
        assertThat(result.title()).isEqualTo("测试文档");
        assertThat(result.collection()).isEqualTo("docs");
        assertThat(result.visibility()).isEqualTo("shared");
        assertThat(result.chunks()).isGreaterThan(1);
        assertThat(result.documentId()).isNotBlank();

        ArgumentCaptor<KnowledgeDocumentEntity> docCaptor = ArgumentCaptor.forClass(KnowledgeDocumentEntity.class);
        verify(repository).insertDocument(docCaptor.capture());
        KnowledgeDocumentEntity document = docCaptor.getValue();
        assertThat(document.getId()).isEqualTo(result.documentId());
        assertThat(document.getOwnerUserId()).isEqualTo(7L);
        assertThat(document.getVisibility()).isEqualTo("shared");
        assertThat(document.getCollection()).isEqualTo("docs");
        assertThat(document.getTitle()).isEqualTo("测试文档");
        assertThat(document.getSourceType()).isEqualTo("text");
        assertThat(document.getContent()).isEqualTo(content);
        assertThat(document.getContentHash()).isEqualTo(KnowledgeIngestService.sha256(content));
        assertThat(document.getVersion()).isEqualTo(1);
        assertThat(document.getStatus()).isEqualTo("active");
        assertThat(document.getChunkCount()).isEqualTo(result.chunks());
        verify(repository).updateDocument(document);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<KnowledgeChunkEntity>> chunksCaptor = ArgumentCaptor.forClass(List.class);
        verify(repository).insertChunks(chunksCaptor.capture());
        List<KnowledgeChunkEntity> allChunks = chunksCaptor.getValue();
        List<KnowledgeChunkEntity> children = allChunks.stream()
                .filter(c -> "child".equals(c.getLevel())).toList();
        List<KnowledgeChunkEntity> parents = allChunks.stream()
                .filter(c -> "parent".equals(c.getLevel())).toList();

        assertThat(children).hasSize(result.chunks());
        assertThat(parents).isNotEmpty();
        assertThat(children).allSatisfy(child -> {
            assertThat(child.getDocumentId()).isEqualTo(document.getId());
            assertThat(child.getOwnerUserId()).isEqualTo(7L);
            assertThat(child.getContentHash()).isEqualTo(KnowledgeIngestService.sha256(child.getContent()));
            assertThat(child.getEmbeddingModel()).isEqualTo("bge-m3");
            assertThat(child.getMetadataJson())
                    .contains("\"source\":\"wiki\"")
                    .contains("\"author\":\"alice\"")
                    .contains("\"page\":3")
                    .doesNotContain("userId")
                    .doesNotContain("visibility")
                    .doesNotContain("memory")
                    .doesNotContain("nested");
        });
        for (KnowledgeChunkEntity parent : parents) {
            assertThat(parent.getParentId()).isNull();
            assertThat(parent.getContent().length()).isLessThanOrEqualTo(120);
        }
        boolean linkedParent = children.stream().anyMatch(c -> c.getParentId() != null);
        assertThat(linkedParent).isTrue();
        List<String> parentIds = parents.stream().map(KnowledgeChunkEntity::getId).toList();
        assertThat(children.stream().map(KnowledgeChunkEntity::getParentId).filter(java.util.Objects::nonNull))
                .allSatisfy(pid -> assertThat(parentIds).contains(pid));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<KnowledgeChunkEntity>> vectorCaptor = ArgumentCaptor.forClass(List.class);
        verify(vectorService).index(eq(document), vectorCaptor.capture());
        assertThat(vectorCaptor.getValue()).hasSize(children.size());
        assertThat(vectorCaptor.getValue()).allSatisfy(c -> assertThat(c.getLevel()).isEqualTo("child"));
        assertThat(vectorCaptor.getValue()).extracting(KnowledgeChunkEntity::getId)
                .containsExactlyElementsOf(children.stream().map(KnowledgeChunkEntity::getId).toList());

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> attrsCaptor = ArgumentCaptor.forClass(Map.class);
        verify(traceRecorder).record(eq("knowledge_ingest"), anyString(), eq("ok"), anyLong(),
                attrsCaptor.capture());
        assertThat(attrsCaptor.getValue())
                .containsEntry("documentId", result.documentId())
                .containsEntry("title", "测试文档")
                .containsEntry("collection", "docs")
                .containsEntry("chars", content.length())
                .containsEntry("chunks", result.chunks())
                .containsEntry("contentHash", KnowledgeIngestService.sha256(content))
                .containsEntry("dedupe", false)
                .containsEntry("status", "active");
    }

    @Test
    void duplicateContentHashReturnsExistingDocumentWithoutWriting() {
        KnowledgeDocumentEntity existing = new KnowledgeDocumentEntity();
        existing.setId("d-existing");
        existing.setTitle("old title");
        existing.setStatus("active");
        existing.setChunkCount(4);
        existing.setCollection("old-docs");
        existing.setVisibility("private");
        String content = "hello duplicate";
        when(repository.findActiveDuplicate(7L, KnowledgeIngestService.sha256(content)))
                .thenReturn(existing);

        KnowledgeIngestResult result = service.ingest(7L,
                new KnowledgeIngestCommand(content, null, "new-docs", null, null, null, null, null));

        assertThat(result.success()).isTrue();
        assertThat(result.deduplicated()).isTrue();
        assertThat(result.documentId()).isEqualTo("d-existing");
        assertThat(result.chunks()).isEqualTo(4);
        assertThat(result.title()).isEqualTo("old title");
        assertThat(result.collection()).isEqualTo("old-docs");
        verify(repository, never()).insertDocument(any());
        verify(repository, never()).insertChunks(anyList());
        verifyNoInteractions(vectorService);
        verify(traceRecorder).record(eq("knowledge_ingest"), anyString(), eq("ok"), anyLong(), anyMap());
    }

    @Test
    void validationRejectsBlankOversizedInvalidVisibilityAndNullUser() {
        assertThatThrownBy(() -> service.ingest(1L, KnowledgeIngestCommand.of("   ", null)))
                .isInstanceOf(KnowledgeValidationException.class);
        assertThatThrownBy(() -> service.ingest(null, KnowledgeIngestCommand.of("abc", null)))
                .isInstanceOf(KnowledgeValidationException.class);
        assertThatThrownBy(() -> service.ingest(1L, null))
                .isInstanceOf(KnowledgeValidationException.class);
        assertThatThrownBy(() -> service.ingest(1L, new KnowledgeIngestCommand(
                "abc", null, null, "public", null, null, null, null)))
                .isInstanceOf(KnowledgeValidationException.class)
                .hasMessageContaining("visibility");

        properties.getRag().setMaxIngestChars(10);
        assertThatThrownBy(() -> service.ingest(1L, KnowledgeIngestCommand.of("0123456789ABCDEF", null)))
                .isInstanceOf(KnowledgeValidationException.class)
                .hasMessageContaining("过长");
        verifyNoInteractions(repository);
    }

    @Test
    void vectorIndexingFailureMarksDocumentFailed() {
        when(vectorService.index(any(), anyList())).thenReturn(false);

        KnowledgeIngestResult result = service.ingest(7L,
                KnowledgeIngestCommand.of(longContent(), null));

        assertThat(result.success()).isFalse();
        assertThat(result.status()).isEqualTo("failed");
        assertThat(result.error()).isNotBlank();
        assertThat(result.chunks()).isGreaterThan(0);
        ArgumentCaptor<KnowledgeDocumentEntity> captor = ArgumentCaptor.forClass(KnowledgeDocumentEntity.class);
        verify(repository).updateDocument(captor.capture());
        assertThat(captor.getValue().getStatus()).isEqualTo("failed");
        assertThat(captor.getValue().getChunkCount()).isEqualTo(result.chunks());
        verify(traceRecorder).record(eq("knowledge_ingest"), anyString(), eq("error"), anyLong(), anyMap());
    }

    @Test
    void deleteSoftDeletesDocumentClearsChunksDeletesVectorsAndNotifiesHook() {
        KnowledgeIngestService withHook = serviceWithHook();
        KnowledgeDocumentEntity document = documentOwnedBy(7L);
        List<KnowledgeChunkEntity> chunks = List.of(
                chunk("p1", "parent", null),
                chunk("c1", "child", "p1"),
                chunk("c2", "child", "p1"));
        when(repository.findDocumentById("d1")).thenReturn(document);
        when(repository.findChunksByDocumentId("d1")).thenReturn(chunks);
        when(sharedHook.markStaleByDocumentIds(List.of("d1"))).thenReturn(List.of("wiki-1"));

        boolean deleted = withHook.deleteDocument(7L, "d1");

        assertThat(deleted).isTrue();
        verify(repository).markDocumentDeleted(eq("d1"), any(LocalDateTime.class));
        verify(repository).deleteChunksByDocumentId("d1");
        verify(vectorService).deleteChunks(List.of("c1", "c2"));
        verify(sharedHook).markStaleByDocumentIds(List.of("d1"));
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> attrsCaptor = ArgumentCaptor.forClass(Map.class);
        verify(traceRecorder).record(eq("knowledge_delete"), anyString(), eq("ok"), anyLong(),
                attrsCaptor.capture());
        assertThat(attrsCaptor.getValue())
                .containsEntry("documentId", "d1")
                .containsEntry("chunksRemoved", 3)
                .containsEntry("vectorsRemoved", 2)
                .containsEntry("wikiStaleIds", List.of("wiki-1"));
    }

    @Test
    void deleteRefusesDocumentOwnedByAnotherUser() {
        KnowledgeDocumentEntity document = documentOwnedBy(8L);
        when(repository.findDocumentById("d1")).thenReturn(document);

        assertThat(service.deleteDocument(7L, "d1")).isFalse();

        verify(repository, never()).markDocumentDeleted(anyString(), any());
        verify(repository, never()).deleteChunksByDocumentId(anyString());
        verifyNoInteractions(vectorService);
    }

    @Test
    void reindexDeletesOldChunksAndVectorsRebuildsAndBumpsVersion() {
        KnowledgeIngestService withHook = serviceWithHook();
        KnowledgeDocumentEntity document = documentOwnedBy(7L);
        document.setVersion(2);
        document.setContent(longContent());
        document.setTitle("reindex doc");
        KnowledgeChunkEntity oldParent = chunk("p-old", "parent", null);
        KnowledgeChunkEntity oldChild1 = chunk("c-old-1", "child", "p-old");
        oldChild1.setMetadataJson("{\"source\":\"old-meta\"}");
        KnowledgeChunkEntity oldChild2 = chunk("c-old-2", "child", "p-old");
        when(repository.findDocumentById("d1")).thenReturn(document);
        when(repository.findChunksByDocumentId("d1"))
                .thenReturn(List.of(oldParent, oldChild1, oldChild2));
        when(vectorService.index(any(), anyList())).thenReturn(true);
        when(sharedHook.markStaleByDocumentIds(List.of("d1"))).thenReturn(List.of("wiki-1"));

        KnowledgeIngestResult result = withHook.reindexDocument(7L, "d1");

        assertThat(result.success()).isTrue();
        assertThat(result.documentId()).isEqualTo("d1");
        assertThat(result.status()).isEqualTo("active");
        assertThat(result.chunks()).isGreaterThan(0);
        verify(vectorService).deleteChunks(List.of("c-old-1", "c-old-2"));
        verify(repository).deleteChunksByDocumentId("d1");
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<KnowledgeChunkEntity>> chunksCaptor = ArgumentCaptor.forClass(List.class);
        verify(repository).insertChunks(chunksCaptor.capture());
        List<KnowledgeChunkEntity> newChildren = chunksCaptor.getValue().stream()
                .filter(c -> "child".equals(c.getLevel())).toList();
        assertThat(newChildren).isNotEmpty();
        assertThat(newChildren).allSatisfy(c -> {
            assertThat(c.getId()).isNotIn("c-old-1", "c-old-2");
            assertThat(c.getMetadataJson()).contains("old-meta");
        });
        verify(vectorService).index(eq(document), anyList());
        assertThat(document.getVersion()).isEqualTo(3);
        assertThat(document.getStatus()).isEqualTo("active");
        assertThat(document.getChunkCount()).isEqualTo(result.chunks());
        verify(sharedHook).markStaleByDocumentIds(List.of("d1"));
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> attrsCaptor = ArgumentCaptor.forClass(Map.class);
        verify(traceRecorder).record(eq("knowledge_reindex"), anyString(), eq("ok"), anyLong(),
                attrsCaptor.capture());
        assertThat(attrsCaptor.getValue())
                .containsEntry("documentId", "d1")
                .containsEntry("version", 3)
                .containsEntry("chunksRemoved", 3)
                .containsEntry("vectorsRemoved", 2)
                .containsEntry("wikiStaleIds", List.of("wiki-1"));
    }

    @Test
    void reindexRejectsMissingOrUnauthorizedDocument() {
        when(repository.findDocumentById("missing")).thenReturn(null);
        assertThatThrownBy(() -> service.reindexDocument(7L, "missing"))
                .isInstanceOf(KnowledgeNotFoundException.class);
        assertThatThrownBy(() -> service.reindexDocument(7L, " "))
                .isInstanceOf(KnowledgeValidationException.class);

        KnowledgeDocumentEntity other = documentOwnedBy(8L);
        other.setContent("content");
        when(repository.findDocumentById("other")).thenReturn(other);
        assertThatThrownBy(() -> service.reindexDocument(7L, "other"))
                .isInstanceOf(KnowledgeValidationException.class)
                .hasMessageContaining("无权");
    }

    @Test
    void metadataSanitizerKeepsOnlyWhitelistedScalarValuesAndNormalizesContent() {
        Map<String, Object> raw = new HashMap<>();
        raw.put("source", "  wiki ");
        raw.put("author", "bob");
        raw.put("tags", List.of("a", "b"));
        raw.put("longText", "x".repeat(600));
        raw.put("keywords", "x".repeat(600));
        raw.put("userId", 7L);
        raw.put("collection", "hack");
        raw.put("documentId", "hack");
        raw.put("status", "deleted");

        Map<String, Object> safe = KnowledgeIngestService.sanitizeMetadata(raw);

        assertThat(safe).containsEntry("source", "wiki").containsEntry("author", "bob");
        assertThat(safe.get("keywords")).isEqualTo("x".repeat(500));
        assertThat(safe).doesNotContainKeys("tags", "userId", "collection", "documentId", "status", "longText");
        assertThat(KnowledgeIngestService.sanitizeMetadata(null)).isEmpty();

        assertThat(KnowledgeIngestService.normalizeContent("\uFEFFa  \r\nb\r\n\r\n\r\nc \r\n"))
                .isEqualTo("a\nb\n\nc");
        assertThat(KnowledgeIngestService.inferTitle("# 标题行\n正文", null)).isEqualTo("标题行");
        assertThat(KnowledgeIngestService.inferTitle("正文", "  ")).isEqualTo("正文");
        assertThat(KnowledgeIngestService.inferTitle("", null)).isEqualTo("Untitled");
        assertThat(KnowledgeIngestService.sha256("abc")).hasSize(64);
    }

    @Test
    void legacyIngestWritesOwnerlessSharedDocumentAndUsesLegacySource() {
        when(vectorService.index(any(), anyList())).thenReturn(true);
        Map<String, Object> metadata = new HashMap<>();
        metadata.put("source", "legacy-wiki");
        metadata.put("userId", 999);
        metadata.put("visibility", "private");
        String content = longContent();

        KnowledgeIngestResult result = service.ingestLegacy(new KnowledgeIngestCommand(
                content, "Legacy Title", "docs", "private", metadata, null, "src-ref", null));

        assertThat(result.success()).isTrue();
        assertThat(result.visibility()).isEqualTo("shared");
        assertThat(result.title()).isEqualTo("Legacy Title");
        ArgumentCaptor<KnowledgeDocumentEntity> docCaptor =
                ArgumentCaptor.forClass(KnowledgeDocumentEntity.class);
        verify(repository).insertDocument(docCaptor.capture());
        KnowledgeDocumentEntity document = docCaptor.getValue();
        assertThat(document.getOwnerUserId()).isNull();
        assertThat(document.getVisibility()).isEqualTo("shared");
        assertThat(document.getSourceType()).isEqualTo("legacy");
        assertThat(document.getSourceRef()).isEqualTo("src-ref");
        assertThat(document.getTitle()).isEqualTo("Legacy Title");
        verify(repository).findActiveByContentHash(KnowledgeIngestService.sha256(content));
        verify(repository, never()).findActiveDuplicate(anyLong(), anyString());

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<KnowledgeChunkEntity>> chunksCaptor =
                ArgumentCaptor.forClass(List.class);
        verify(repository).insertChunks(chunksCaptor.capture());
        assertThat(chunksCaptor.getValue()).allSatisfy(chunk ->
                assertThat(chunk.getOwnerUserId()).isNull());
        List<KnowledgeChunkEntity> childChunks = chunksCaptor.getValue().stream()
                .filter(c -> "child".equals(c.getLevel())).toList();
        assertThat(childChunks).isNotEmpty();
        assertThat(childChunks).allSatisfy(chunk -> assertThat(chunk.getMetadataJson())
                .contains("\"source\":\"legacy-wiki\"")
                .doesNotContain("userId")
                .doesNotContain("visibility"));
    }

    @Test
    void legacyIngestDedupesAgainstAnyActiveDocumentHash() {
        KnowledgeDocumentEntity existing = new KnowledgeDocumentEntity();
        existing.setId("doc-existing");
        existing.setTitle("Existing Title");
        existing.setStatus("active");
        existing.setChunkCount(3);
        existing.setCollection("old-docs");
        existing.setVisibility("shared");
        String content = "duplicate legacy content";
        when(repository.findActiveByContentHash(KnowledgeIngestService.sha256(content)))
                .thenReturn(existing);

        KnowledgeIngestResult result = service.ingestLegacy(new KnowledgeIngestCommand(
                content, null, null, null, null, null, null, null));

        assertThat(result.success()).isTrue();
        assertThat(result.deduplicated()).isTrue();
        assertThat(result.documentId()).isEqualTo("doc-existing");
        verify(repository, never()).insertDocument(any());
        verify(repository, never()).insertChunks(anyList());
        verifyNoInteractions(vectorService);
    }

    // ========== helpers ==========

    private KnowledgeIngestService serviceWithHook() {
        KnowledgeIngestService withHook = new KnowledgeIngestService(repository, vectorService,
                new TextChunker(properties), properties, new ObjectMapper());
        ReflectionTestUtils.setField(withHook, "staleHooks", List.of(sharedHook));
        ReflectionTestUtils.setField(withHook, "traceRecorder", traceRecorder);
        return withHook;
    }

    private final KnowledgeStaleHook sharedHook = mock(KnowledgeStaleHook.class);

    private static KnowledgeDocumentEntity documentOwnedBy(long owner) {
        KnowledgeDocumentEntity document = new KnowledgeDocumentEntity();
        document.setId("d1");
        document.setOwnerUserId(owner);
        document.setVisibility("shared");
        document.setCollection("docs");
        document.setTitle("doc");
        document.setStatus("active");
        document.setVersion(1);
        return document;
    }

    private static KnowledgeChunkEntity chunk(String id, String level, String parentId) {
        KnowledgeChunkEntity chunk = new KnowledgeChunkEntity();
        chunk.setId(id);
        chunk.setDocumentId("d1");
        chunk.setOwnerUserId(7L);
        chunk.setLevel(level);
        chunk.setParentId(parentId);
        chunk.setChunkIndex(0);
        chunk.setContent("content-" + id);
        chunk.setStatus("active");
        return chunk;
    }
}
