package uct8086.ai.rag.knowledge;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.observability.TraceRecorder;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import uct8086.ai.rag.chunk.TextChunker;
import uct8086.ai.rag.model.KnowledgeIngestCommand;
import uct8086.ai.rag.model.KnowledgeIngestResult;
import uct8086.ai.rag.model.KnowledgeNotFoundException;
import uct8086.ai.rag.model.KnowledgeValidationException;
import uct8086.ai.rag.persistence.KnowledgeChunkEntity;
import uct8086.ai.rag.persistence.KnowledgeDocumentEntity;
import uct8086.ai.rag.persistence.KnowledgeRepository;

/**
 * Ingest pipeline for the knowledge base (phase A).
 *
 * <p>Responsibilities: validate/normalize content, compute content hash, infer title,
 * assign owner/visibility/collection, whitelist client metadata, split into parent/child
 * chunks, persist document + chunks in MySQL (truth source), batch-index child chunks in
 * the knowledge vector store, enforce duplicate-hash idempotency, record failure status,
 * and support soft-delete + reindex (with a wiki-stale hook for phase B).
 */
@Service
public class KnowledgeIngestService {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeIngestService.class);

    public static final String STATUS_ACTIVE = "active";
    public static final String STATUS_INDEXING = "indexing";
    public static final String STATUS_FAILED = "failed";
    public static final String STATUS_DELETED = "deleted";

    public static final String VISIBILITY_SHARED = "shared";
    public static final String VISIBILITY_PRIVATE = "private";

    /** Client metadata keys allowed to be persisted on chunks; everything else is dropped. */
    public static final Set<String> ALLOWED_METADATA_KEYS = Set.of(
            "source", "author", "tags", "category", "url", "language", "page",
            "section", "keywords", "publishedAt", "license", "fileName", "mimeType");
    private static final int MAX_METADATA_KEYS = 20;
    private static final int MAX_METADATA_VALUE_CHARS = 500;

    private final KnowledgeRepository repository;
    private final KnowledgeVectorService vectorService;
    private final TextChunker textChunker;
    private final HarnessProperties properties;
    private final ObjectMapper objectMapper;

    @Autowired(required = false)
    private List<KnowledgeStaleHook> staleHooks = List.of();

    @Autowired(required = false)
    private TraceRecorder traceRecorder;

    public KnowledgeIngestService(KnowledgeRepository repository,
                                  KnowledgeVectorService vectorService,
                                  TextChunker textChunker,
                                  HarnessProperties properties,
                                  ObjectMapper objectMapper) {
        this.repository = repository;
        this.vectorService = vectorService;
        this.textChunker = textChunker;
        this.properties = properties;
        this.objectMapper = objectMapper;
    }

    // ========== Ingest ==========

    /**
     * Ingest a document for {@code userId}. Synchronous; returns the outcome including
     * the document id and indexed chunk count. Throws {@link KnowledgeValidationException}
     * for invalid input.
     */
    @Transactional
    public KnowledgeIngestResult ingest(Long userId, KnowledgeIngestCommand command) {
        long start = System.currentTimeMillis();
        try {
            return doIngest(userId, command, start, false);
        } catch (RuntimeException e) {
            traceIngestFailure(command, start, e, false);
            throw e;
        }
    }

    /**
     * Ingest a historical/shared document without an owner ({@code owner_user_id=NULL},
     * {@code visibility=shared}). Used by {@link LegacyKnowledgeMigrator} to move legacy
     * {@code vector_store} knowledge rows into the MySQL truth source + knowledge vector
     * table. Dedupe checks any active document with the same content hash (any owner).
     */
    @Transactional
    public KnowledgeIngestResult ingestLegacy(KnowledgeIngestCommand command) {
        long start = System.currentTimeMillis();
        try {
            return doIngest(null, command, start, true);
        } catch (RuntimeException e) {
            traceIngestFailure(command, start, e, true);
            throw e;
        }
    }

    private void traceIngestFailure(KnowledgeIngestCommand command, long start,
                                    RuntimeException e, boolean legacy) {
        Map<String, Object> attrs = new LinkedHashMap<>();
        attrs.put("status", STATUS_FAILED);
        attrs.put("error", e.getMessage());
        attrs.put("contentChars", command != null && command.content() != null
                ? command.content().length() : 0);
        if (legacy) {
            attrs.put("legacy", true);
        }
        trace("knowledge_ingest", legacy ? "ingest.legacy" : "ingest", "error", start, attrs);
    }

    private KnowledgeIngestResult doIngest(Long userId, KnowledgeIngestCommand command,
                                           long start, boolean legacy) {
        if (!legacy && userId == null) {
            throw new KnowledgeValidationException("userId 不能为空");
        }
        if (command == null) {
            throw new KnowledgeValidationException("请求体不能为空");
        }
        String content = normalizeContent(command.content());
        if (content == null || content.isEmpty()) {
            throw new KnowledgeValidationException("知识内容不能为空");
        }
        HarnessProperties.Rag cfg = properties.getRag();
        int maxChars = cfg.getMaxIngestChars() > 0 ? cfg.getMaxIngestChars() : 200000;
        if (content.length() > maxChars) {
            throw new KnowledgeValidationException("知识内容过长: " + content.length()
                    + " 字符，上限 " + maxChars);
        }

        String contentHash = sha256(content);
        String visibility = legacy ? VISIBILITY_SHARED
                : normalizeVisibility(command.visibility(), cfg.getDefaultVisibility());
        String collection = normalizeCollection(command.collection());
        String title = inferTitle(content, command.title());
        String sourceType = normalizeSourceType(command.sourceType());
        if (legacy && (command.sourceType() == null || command.sourceType().isBlank())) {
            sourceType = "legacy";
        }
        String sourceRef = truncateToNull(command.sourceRef(), 512);
        String mimeType = truncateToNull(command.mimeType(), 128);
        Map<String, Object> safeMetadata = sanitizeMetadata(command.metadata());

        // Idempotency: same owner + same content hash + active document -> return existing.
        // Legacy ingestion dedupes against any active document (any owner), because
        // historical knowledge is global/shared.
        KnowledgeDocumentEntity existing = legacy
                ? repository.findActiveByContentHash(contentHash)
                : repository.findActiveDuplicate(userId, contentHash);
        if (existing != null) {
            log.info("[KNOWLEDGE-INGEST] duplicate content userId={} hash={} existingId={}",
                    userId, contentHash.substring(0, 12), existing.getId());
            KnowledgeIngestResult result = new KnowledgeIngestResult(
                    true,
                    existing.getId(),
                    existing.getChunkCount() == null ? 0 : existing.getChunkCount(),
                    existing.getTitle(),
                    true,
                    existing.getStatus() == null ? STATUS_ACTIVE : existing.getStatus(),
                    null,
                    existing.getCollection(),
                    existing.getVisibility() == null ? visibility : existing.getVisibility());
            Map<String, Object> attrs = ingestAttributes(result, content.length(), contentHash);
            attrs.put("dedupe", true);
            if (legacy) {
                attrs.put("legacy", true);
            }
            trace("knowledge_ingest", "ingest.duplicate", "ok", start, attrs);
            return result;
        }

        LocalDateTime now = LocalDateTime.now();
        KnowledgeDocumentEntity document = new KnowledgeDocumentEntity();
        document.setId(UUID.randomUUID().toString());
        document.setOwnerUserId(legacy ? null : userId);
        document.setVisibility(visibility);
        document.setCollection(collection);
        document.setTitle(title);
        document.setSourceType(sourceType);
        document.setSourceRef(sourceRef);
        document.setMimeType(mimeType);
        document.setContent(content);
        document.setContentHash(contentHash);
        document.setVersion(1);
        document.setStatus(STATUS_INDEXING);
        document.setChunkCount(0);
        document.setCreatedAt(now);
        document.setUpdatedAt(now);
        repository.insertDocument(document);

        BuildChunksResult built = buildChunks(document, content, title, safeMetadata, now);
        repository.insertChunks(built.allChunks());

        boolean indexed = vectorService.index(document, built.childChunks());
        document.setChunkCount(built.childChunks().size());
        document.setStatus(indexed ? STATUS_ACTIVE : STATUS_FAILED);
        document.setUpdatedAt(LocalDateTime.now());
        repository.updateDocument(document);

        log.info("[KNOWLEDGE-INGEST] userId={} legacy={} documentId={} chunks={} parents={} status={} collection={} visibility={}",
                userId, legacy, document.getId(), built.childChunks().size(), built.parentChunks().size(),
                document.getStatus(), collection, visibility);
        if (!indexed) {
            Map<String, Object> attrs = new LinkedHashMap<>();
            attrs.put("documentId", document.getId());
            attrs.put("title", title);
            attrs.put("collection", collection);
            attrs.put("chars", content.length());
            attrs.put("chunks", built.childChunks().size());
            attrs.put("contentHash", contentHash);
            attrs.put("dedupe", false);
            attrs.put("status", STATUS_FAILED);
            attrs.put("error", "向量索引失败");
            trace("knowledge_ingest", "ingest", "error", start, attrs);
            return new KnowledgeIngestResult(false, document.getId(), built.childChunks().size(),
                    title, false, STATUS_FAILED,
                    "向量索引失败（文档与分块已保存，可稍后重建索引）",
                    collection, visibility);
        }
        KnowledgeIngestResult result = new KnowledgeIngestResult(true, document.getId(), built.childChunks().size(),
                title, false, STATUS_ACTIVE, null, collection, visibility);
        Map<String, Object> attrs = ingestAttributes(result, content.length(), contentHash);
        attrs.put("dedupe", false);
        if (legacy) {
            attrs.put("legacy", true);
        }
        trace("knowledge_ingest", legacy ? "ingest.legacy" : "ingest", "ok", start, attrs);
        return result;
    }

    // ========== Delete ==========

    /**
     * Soft-delete a document (owner or legacy owner-less shared docs), remove its chunks
     * and vectors, and notify wiki-stale hooks. Returns {@code false} when not found,
     * already deleted or not manageable by {@code userId}.
     */
    @Transactional
    public boolean deleteDocument(Long userId, String documentId) {
        long start = System.currentTimeMillis();
        if (userId == null || documentId == null || documentId.isBlank()) {
            trace("knowledge_delete", "delete", "skipped", start, deleteAttributes(documentId, 0, 0, List.of(), "invalid_argument"));
            return false;
        }
        KnowledgeDocumentEntity document = repository.findDocumentById(documentId);
        if (document == null || STATUS_DELETED.equalsIgnoreCase(document.getStatus())
                || document.getDeletedAt() != null) {
            trace("knowledge_delete", "delete", "skipped", start, deleteAttributes(documentId, 0, 0, List.of(), "not_found"));
            return false;
        }
        if (!canManage(document, userId)) {
            log.warn("[KNOWLEDGE-DELETE] userId={} documentId={} not permitted (owner={})",
                    userId, documentId, document.getOwnerUserId());
            trace("knowledge_delete", "delete", "skipped", start, deleteAttributes(documentId, 0, 0, List.of(), "forbidden"));
            return false;
        }
        List<KnowledgeChunkEntity> chunks = repository.findChunksByDocumentId(documentId);
        List<String> childIds = childChunkIds(chunks);
        LocalDateTime now = LocalDateTime.now();
        repository.markDocumentDeleted(documentId, now);
        repository.deleteChunksByDocumentId(documentId);
        if (!childIds.isEmpty()) {
            vectorService.deleteChunks(childIds);
        }
        List<String> staleWikiIds = notifyStale(List.of(documentId));
        log.info("[KNOWLEDGE-DELETE] userId={} documentId={} removedChunks={} removedVectors={}",
                userId, documentId, chunks.size(), childIds.size());
        Map<String, Object> attrs = deleteAttributes(documentId, chunks.size(), childIds.size(),
                staleWikiIds, null);
        attrs.put("status", STATUS_DELETED);
        trace("knowledge_delete", "delete", "ok", start, attrs);
        return true;
    }

    // ========== Reindex ==========

    /**
     * Rebuild chunks and vectors for an existing document (version + 1). Owner (or legacy
     * owner-less shared doc) may reindex. Throws {@link KnowledgeNotFoundException} when
     * not found and {@link KnowledgeValidationException} when not permitted.
     */
    @Transactional
    public KnowledgeIngestResult reindexDocument(Long userId, String documentId) {
        long start = System.currentTimeMillis();
        try {
            return doReindexDocument(userId, documentId, start);
        } catch (RuntimeException e) {
            Map<String, Object> attrs = new LinkedHashMap<>();
            attrs.put("documentId", documentId);
            attrs.put("status", STATUS_FAILED);
            attrs.put("error", e.getMessage());
            trace("knowledge_reindex", "reindex", "error", start, attrs);
            throw e;
        }
    }

    private KnowledgeIngestResult doReindexDocument(Long userId, String documentId, long start) {
        if (userId == null) {
            throw new KnowledgeValidationException("userId 不能为空");
        }
        if (documentId == null || documentId.isBlank()) {
            throw new KnowledgeValidationException("documentId 不能为空");
        }
        KnowledgeDocumentEntity document = repository.findDocumentById(documentId);
        if (document == null || STATUS_DELETED.equalsIgnoreCase(document.getStatus())
                || document.getDeletedAt() != null) {
            throw new KnowledgeNotFoundException("知识文档不存在: " + documentId);
        }
        if (!canManage(document, userId)) {
            throw new KnowledgeValidationException("无权操作该知识文档: " + documentId);
        }
        HarnessProperties.Rag cfg = properties.getRag();
        String content = normalizeContent(document.getContent());
        if (content == null || content.isEmpty()) {
            throw new KnowledgeValidationException("知识文档内容为空，无法重建索引: " + documentId);
        }
        LocalDateTime now = LocalDateTime.now();

        List<KnowledgeChunkEntity> oldChunks = repository.findChunksByDocumentId(documentId);
        List<String> oldChildIds = childChunkIds(oldChunks);
        int removedChunks = oldChunks == null ? 0 : oldChunks.size();
        int removedVectors = oldChildIds.size();
        if (!oldChildIds.isEmpty()) {
            vectorService.deleteChunks(oldChildIds);
        }
        repository.deleteChunksByDocumentId(documentId);

        Map<String, Object> safeMetadata = sanitizeMetadata(readFirstChildMetadata(oldChunks));
        String title = inferTitle(content, document.getTitle());
        int version = (document.getVersion() == null ? 1 : document.getVersion()) + 1;
        document.setTitle(title);
        document.setVersion(version);
        document.setStatus(STATUS_INDEXING);
        document.setUpdatedAt(now);
        repository.updateDocument(document);

        BuildChunksResult built = buildChunks(document, content, title, safeMetadata, now);
        repository.insertChunks(built.allChunks());

        boolean indexed = vectorService.index(document, built.childChunks());
        document.setChunkCount(built.childChunks().size());
        document.setStatus(indexed ? STATUS_ACTIVE : STATUS_FAILED);
        document.setUpdatedAt(LocalDateTime.now());
        repository.updateDocument(document);
        List<String> staleWikiIds = notifyStale(List.of(documentId));

        log.info("[KNOWLEDGE-REINDEX] userId={} documentId={} version={} chunks={} status={}",
                userId, documentId, version, built.childChunks().size(), document.getStatus());
        if (!indexed) {
            Map<String, Object> attrs = reindexAttributes(documentId, version, removedChunks, removedVectors,
                    built.childChunks().size(), staleWikiIds, STATUS_FAILED, "向量索引失败");
            trace("knowledge_reindex", "reindex", "error", start, attrs);
            return new KnowledgeIngestResult(false, documentId, built.childChunks().size(),
                    title, false, STATUS_FAILED,
                    "向量索引失败（文档与分块已保存，可稍后重建索引）",
                    document.getCollection(), document.getVisibility());
        }
        Map<String, Object> attrs = reindexAttributes(documentId, version, removedChunks, removedVectors,
                built.childChunks().size(), staleWikiIds, STATUS_ACTIVE, null);
        trace("knowledge_reindex", "reindex", "ok", start, attrs);
        return new KnowledgeIngestResult(true, documentId, built.childChunks().size(),
                title, false, STATUS_ACTIVE, null, document.getCollection(), document.getVisibility());
    }

    // ========== Chunk building ==========

    private record BuildChunksResult(List<KnowledgeChunkEntity> parentChunks,
                                     List<KnowledgeChunkEntity> childChunks) {
        List<KnowledgeChunkEntity> allChunks() {
            List<KnowledgeChunkEntity> all = new ArrayList<>(parentChunks);
            all.addAll(childChunks);
            return all;
        }
    }

    private BuildChunksResult buildChunks(KnowledgeDocumentEntity document, String content,
                                          String title, Map<String, Object> safeMetadata, LocalDateTime now) {
        HarnessProperties.Rag cfg = properties.getRag();
        TextChunker.ChunkResult split = textChunker.split(content, title);
        List<KnowledgeChunkEntity> parents = new ArrayList<>();
        List<String> parentIds = new ArrayList<>();
        String parentMetadataJson = "{\"level\":\"parent\"}";
        for (int p = 0; p < split.parentContents().size(); p++) {
            String parentContent = split.parentContents().get(p);
            if (parentContent == null || parentContent.isBlank()) {
                parentIds.add(null);
                continue;
            }
            KnowledgeChunkEntity parent = new KnowledgeChunkEntity();
            parent.setId(UUID.randomUUID().toString());
            parent.setDocumentId(document.getId());
            parent.setOwnerUserId(document.getOwnerUserId());
            parent.setChunkIndex(p);
            parent.setParentId(null);
            parent.setLevel("parent");
            parent.setContent(parentContent);
            parent.setContentHash(sha256(parentContent));
            parent.setCharCount(parentContent.length());
            parent.setTokenEstimate(Math.max(1, parentContent.length() / 2));
            parent.setTitle(document.getTitle());
            parent.setSectionPath(sectionPathForParent(split.chunks(), p));
            parent.setMetadataJson(parentMetadataJson);
            parent.setStatus(STATUS_ACTIVE);
            parent.setCreatedAt(now);
            parent.setUpdatedAt(now);
            parents.add(parent);
            parentIds.add(parent.getId());
        }

        String metadataJson = toJson(safeMetadata);
        List<KnowledgeChunkEntity> children = new ArrayList<>();
        for (TextChunker.Chunk chunk : split.chunks()) {
            String parentId = chunk.parentIndex() >= 0 && chunk.parentIndex() < parentIds.size()
                    ? parentIds.get(chunk.parentIndex()) : null;
            KnowledgeChunkEntity child = new KnowledgeChunkEntity();
            child.setId(UUID.randomUUID().toString());
            child.setDocumentId(document.getId());
            child.setOwnerUserId(document.getOwnerUserId());
            child.setChunkIndex(chunk.index());
            child.setParentId(parentId);
            child.setLevel("child");
            child.setContent(chunk.content());
            child.setContentHash(sha256(chunk.content()));
            child.setCharCount(chunk.charCount());
            child.setTokenEstimate(chunk.tokenEstimate());
            child.setTitle(chunk.title() != null && !chunk.title().isBlank() ? chunk.title() : title);
            child.setSectionPath(chunk.sectionPath());
            child.setMetadataJson(metadataJson);
            child.setEmbeddingModel(cfg.getEmbeddingModel());
            child.setEmbeddingVersion(cfg.getEmbeddingVersion());
            child.setStatus(STATUS_ACTIVE);
            child.setCreatedAt(now);
            child.setUpdatedAt(now);
            children.add(child);
        }
        if (children.isEmpty()) {
            // Defensive fallback: never lose content when the chunker returns nothing.
            KnowledgeChunkEntity child = new KnowledgeChunkEntity();
            child.setId(UUID.randomUUID().toString());
            child.setDocumentId(document.getId());
            child.setOwnerUserId(document.getOwnerUserId());
            child.setChunkIndex(0);
            child.setLevel("child");
            child.setContent(content);
            child.setContentHash(sha256(content));
            child.setCharCount(content.length());
            child.setTokenEstimate(Math.max(1, content.length() / 2));
            child.setTitle(title);
            child.setMetadataJson(metadataJson);
            child.setEmbeddingModel(cfg.getEmbeddingModel());
            child.setEmbeddingVersion(cfg.getEmbeddingVersion());
            child.setStatus(STATUS_ACTIVE);
            child.setCreatedAt(now);
            child.setUpdatedAt(now);
            children.add(child);
        }
        return new BuildChunksResult(parents, children);
    }

    private static String sectionPathForParent(List<TextChunker.Chunk> chunks, int parentIndex) {
        for (TextChunker.Chunk chunk : chunks) {
            if (chunk.parentIndex() == parentIndex && chunk.sectionPath() != null) {
                return chunk.sectionPath();
            }
        }
        return null;
    }

    private static List<String> childChunkIds(List<KnowledgeChunkEntity> chunks) {
        if (chunks == null) {
            return List.of();
        }
        return chunks.stream()
                .filter(c -> c != null && c.getId() != null
                        && (c.getLevel() == null || "child".equalsIgnoreCase(c.getLevel())))
                .map(KnowledgeChunkEntity::getId)
                .distinct()
                .toList();
    }

    private Map<String, Object> readFirstChildMetadata(List<KnowledgeChunkEntity> chunks) {
        if (chunks == null || objectMapper == null) {
            return Map.of();
        }
        for (KnowledgeChunkEntity chunk : chunks) {
            if (chunk == null || chunk.getMetadataJson() == null || chunk.getMetadataJson().isBlank()) {
                continue;
            }
            if (chunk.getLevel() != null && !"child".equalsIgnoreCase(chunk.getLevel())) {
                continue;
            }
            try {
                Map<String, Object> parsed = objectMapper.readValue(chunk.getMetadataJson(),
                        new TypeReference<Map<String, Object>>() {});
                return parsed == null ? Map.of() : parsed;
            } catch (Exception e) {
                log.debug("[KNOWLEDGE-REINDEX] failed to parse chunk metadata_json: {}", e.getMessage());
                return Map.of();
            }
        }
        return Map.of();
    }

    private List<String> notifyStale(List<String> documentIds) {
        List<String> staleWikiIds = new ArrayList<>();
        if (staleHooks == null || staleHooks.isEmpty()) {
            return staleWikiIds;
        }
        for (KnowledgeStaleHook hook : staleHooks) {
            try {
                List<String> ids = hook.markStaleByDocumentIds(documentIds);
                if (ids != null) {
                    for (String id : ids) {
                        if (id != null && !id.isBlank() && !staleWikiIds.contains(id)) {
                            staleWikiIds.add(id);
                        }
                    }
                }
            } catch (Exception e) {
                log.warn("[KNOWLEDGE-INGEST] wiki stale hook failed for {}: {}", documentIds, e.getMessage());
            }
        }
        return staleWikiIds;
    }

    private void trace(String stage, String name, String status, long start, Map<String, Object> attributes) {
        if (traceRecorder == null) {
            return;
        }
        long duration = Math.max(0, System.currentTimeMillis() - start);
        Map<String, Object> attrs = attributes == null
                ? new LinkedHashMap<>() : new LinkedHashMap<>(attributes);
        attrs.putIfAbsent("durationMs", duration);
        traceRecorder.record(stage, name, status, duration, attrs);
    }

    private static Map<String, Object> ingestAttributes(KnowledgeIngestResult result,
                                                        int chars, String contentHash) {
        Map<String, Object> attrs = new LinkedHashMap<>();
        attrs.put("documentId", result.documentId());
        attrs.put("title", result.title());
        attrs.put("collection", result.collection());
        attrs.put("visibility", result.visibility());
        attrs.put("chars", chars);
        attrs.put("chunks", result.chunks());
        attrs.put("contentHash", contentHash);
        attrs.put("status", result.status());
        return attrs;
    }

    private static Map<String, Object> deleteAttributes(String documentId, int chunksRemoved,
                                                        int vectorsRemoved, List<String> wikiStaleIds,
                                                        String reason) {
        Map<String, Object> attrs = new LinkedHashMap<>();
        attrs.put("documentId", documentId);
        attrs.put("chunksRemoved", chunksRemoved);
        attrs.put("vectorsRemoved", vectorsRemoved);
        attrs.put("wikiStaleIds", wikiStaleIds == null ? List.of() : wikiStaleIds);
        if (reason != null) {
            attrs.put("reason", reason);
        }
        return attrs;
    }

    private Map<String, Object> reindexAttributes(String documentId, int version,
                                                  int chunksRemoved, int vectorsRemoved,
                                                  int chunks, List<String> wikiStaleIds,
                                                  String status, String error) {
        Map<String, Object> attrs = new LinkedHashMap<>();
        attrs.put("documentId", documentId);
        attrs.put("version", version);
        attrs.put("chunksRemoved", chunksRemoved);
        attrs.put("vectorsRemoved", vectorsRemoved);
        attrs.put("chunks", chunks);
        attrs.put("wikiStaleIds", wikiStaleIds == null ? List.of() : wikiStaleIds);
        attrs.put("status", status);
        if (error != null) {
            attrs.put("error", error);
        }
        return attrs;
    }

    private boolean canManage(KnowledgeDocumentEntity document, Long userId) {
        return document.getOwnerUserId() == null || document.getOwnerUserId().equals(userId);
    }

    // ========== Normalization helpers ==========

    /** Normalize line endings, BOM, trailing spaces and excess blank lines; trim edges. */
    public static String normalizeContent(String raw) {
        if (raw == null) {
            return null;
        }
        String s = raw;
        if (!s.isEmpty() && s.charAt(0) == '\uFEFF') {
            s = s.substring(1);
        }
        s = s.replace("\r\n", "\n").replace('\r', '\n');
        StringBuilder sb = new StringBuilder(s.length());
        for (String line : s.split("\n", -1)) {
            sb.append(line.stripTrailing()).append('\n');
        }
        String normalized = sb.toString().replaceAll("\n{3,}", "\n\n").trim();
        return normalized;
    }

    public static String normalizeVisibility(String requested, String defaultVisibility) {
        String fallback = defaultVisibility != null && !defaultVisibility.isBlank()
                ? defaultVisibility.trim().toLowerCase(Locale.ROOT) : VISIBILITY_SHARED;
        if (!VISIBILITY_SHARED.equals(fallback) && !VISIBILITY_PRIVATE.equals(fallback)) {
            fallback = VISIBILITY_SHARED;
        }
        String visibility = requested == null || requested.isBlank()
                ? fallback : requested.trim().toLowerCase(Locale.ROOT);
        if (!VISIBILITY_SHARED.equals(visibility) && !VISIBILITY_PRIVATE.equals(visibility)) {
            throw new KnowledgeValidationException("visibility 仅支持 shared/private: " + requested);
        }
        return visibility;
    }

    public static String inferTitle(String content, String explicitTitle) {
        if (explicitTitle != null && !explicitTitle.isBlank()) {
            return truncate(explicitTitle.trim(), 255);
        }
        if (content != null) {
            for (String line : content.split("\n")) {
                String candidate = line.trim().replaceFirst("^#{1,6}\\s*", "").trim();
                if (!candidate.isEmpty()) {
                    return truncate(candidate, 100);
                }
            }
        }
        return "Untitled";
    }

    /**
     * Keep only whitelisted metadata keys with scalar, bounded values. Reserved/unknown
     * keys (type, userId, visibility, documentId, ...) are always dropped so clients
     * cannot forge permissions or vector metadata.
     */
    public static Map<String, Object> sanitizeMetadata(Map<String, Object> raw) {
        if (raw == null || raw.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> safe = new LinkedHashMap<>();
        for (String key : ALLOWED_METADATA_KEYS) {
            if (!raw.containsKey(key)) {
                continue;
            }
            Object value = normalizeMetadataValue(raw.get(key));
            if (value != null) {
                safe.put(key, value);
                if (safe.size() >= MAX_METADATA_KEYS) {
                    break;
                }
            }
        }
        return safe;
    }

    private static Object normalizeMetadataValue(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof String s) {
            String trimmed = s.trim();
            if (trimmed.isEmpty()) {
                return null;
            }
            return trimmed.length() <= MAX_METADATA_VALUE_CHARS
                    ? trimmed : trimmed.substring(0, MAX_METADATA_VALUE_CHARS);
        }
        if (value instanceof Number || value instanceof Boolean) {
            return value;
        }
        // Nested objects/arrays are not whitelisted; they are dropped.
        return null;
    }

    private String normalizeCollection(String collection) {
        if (collection == null || collection.isBlank()) {
            return null;
        }
        return truncate(collection.trim(), 128);
    }

    private static String normalizeSourceType(String sourceType) {
        if (sourceType == null || sourceType.isBlank()) {
            return "text";
        }
        return truncate(sourceType.trim().toLowerCase(Locale.ROOT), 24);
    }

    private String toJson(Map<String, Object> metadata) {
        if (metadata == null || metadata.isEmpty()) {
            return "{}";
        }
        try {
            return objectMapper.writeValueAsString(metadata);
        } catch (Exception e) {
            log.warn("[KNOWLEDGE-INGEST] failed to serialize chunk metadata: {}", e.getMessage());
            return "{}";
        }
    }

    public static String sha256(String text) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                hex.append(Character.forDigit((b >> 4) & 0xF, 16));
                hex.append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static String truncateToNull(String value, int max) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return truncate(value.trim(), max);
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max);
    }
}
