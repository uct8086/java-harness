package uct8086.ai.rag.wiki;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import uct8086.ai.common.model.TokenUsage;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.core.cost.CostTracker;
import uct8086.ai.metrics.ChatMetrics;
import uct8086.ai.observability.TraceRecorder;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import uct8086.ai.rag.knowledge.KnowledgeIngestService;
import uct8086.ai.rag.knowledge.KnowledgeService;
import uct8086.ai.rag.model.KnowledgeHit;
import uct8086.ai.rag.model.KnowledgeNotFoundException;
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
import uct8086.ai.rag.rerank.RagReranker;

/**
 * LLM Wiki compiler (phase B): selects bounded source chunks, asks the chat model for a
 * strict JSON wiki page grounded in those sources, validates every returned source chunk
 * id, persists/updates the page and triggers {@link KnowledgeWikiService} storage.
 *
 * <p>All failures (no sources, invalid/empty JSON, fabricated source ids, LLM
 * error/timeout) leave any existing page untouched and return a failed
 * {@link WikiBuildResult}. Usage is accounted under
 * {@code rag.wiki-build-cost-session} ({@code rag-wiki-build}) when available.
 */
@Service
public class WikiBuildService {

    private static final Logger log = LoggerFactory.getLogger(WikiBuildService.class);

    private static final int MAX_FIELD_CHARS = 255;
    private static final String REFRESH_LOCK_PREFIX = "harness:wiki:refresh:";

    private static final String SYSTEM_PROMPT = """
            你是知识库 Wiki 编译器。请仅根据给定的候选资料片段，编译一篇结构化的主题知识页。
            必须遵守：
            1. 只能使用给定候选片段中的事实，禁止编造候选资料之外的信息；资料不足时在 content 中明确说明。
            2. 正文 content 使用 Markdown，并在引用处用 [1][2] 标注来源编号，编号对应 sourceChunkIds 数组顺序
               的第 1、2 个来源（即 sourceChunkIds 第 0 项对应 [1]）。
            3. sourceChunkIds 必须非空、去重，且只能包含候选片段列表中出现过的 chunkId，禁止编造。
            4. title、content 必填且非空；topic、summary 可为空字符串。
            5. 只输出一个严格 JSON 对象，不要输出 JSON 以外的任何文字或 Markdown 代码块。
            输出格式：
            {"title":"页面标题","topic":"主题","summary":"摘要","content":"Markdown正文[1]","sourceChunkIds":["chunkId"]}
            """;

    private final KnowledgeRepository repository;
    private final KnowledgeService knowledgeService;
    private final KnowledgeWikiService wikiService;
    private final ChatModel chatModel;
    private final HarnessProperties properties;
    private final ObjectMapper objectMapper;
    private final CostTracker costTracker;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    @Autowired(required = false)
    private TraceRecorder traceRecorder;

    @Autowired(required = false)
    private ChatMetrics chatMetrics;

    @Autowired(required = false)
    private StringRedisTemplate redisTemplate;

    public WikiBuildService(KnowledgeRepository repository,
                            KnowledgeService knowledgeService,
                            KnowledgeWikiService wikiService,
                            @Qualifier("openAiChatModel") ChatModel chatModel,
                            HarnessProperties properties,
                            ObjectMapper objectMapper,
                            CostTracker costTracker) {
        this.repository = repository;
        this.knowledgeService = knowledgeService;
        this.wikiService = wikiService;
        this.chatModel = chatModel;
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.costTracker = costTracker;
    }

    @PreDestroy
    public void shutdown() {
        executor.close();
    }

    // ========== Build ==========

    public WikiBuildResult build(Long userId, WikiBuildRequest request, String actor) {
        long start = System.currentTimeMillis();
        try {
            WikiBuildResult result = doBuild(userId, request, actor, start);
            recordBuildTrace(result, request, actor, start,
                    result.success() ? "ok" : "error", result.error());
            if (chatMetrics != null) {
                chatMetrics.recordWikiBuild(result.success(), System.currentTimeMillis() - start);
            }
            return result;
        } catch (RuntimeException e) {
            recordBuildTrace(null, request, actor, start, "error", e.getMessage());
            if (chatMetrics != null) {
                chatMetrics.recordWikiBuild(false, System.currentTimeMillis() - start);
            }
            throw e;
        }
    }

    private WikiBuildResult doBuild(Long userId, WikiBuildRequest request, String actor, long start) {
        if (userId == null) {
            throw new KnowledgeValidationException("userId 不能为空");
        }
        if (request == null) {
            throw new KnowledgeValidationException("构建请求不能为空");
        }
        HarnessProperties.Rag cfg = properties.getRag();
        KnowledgeWikiEntity existing = null;
        if (request.wikiId() != null && !request.wikiId().isBlank()) {
            existing = wikiService.findById(request.wikiId());
            if (existing == null || KnowledgeWikiService.STATUS_ARCHIVED.equalsIgnoreCase(existing.getStatus())) {
                throw new KnowledgeNotFoundException("Wiki 页不存在: " + request.wikiId());
            }
            if (existing.getOwnerUserId() != null && !existing.getOwnerUserId().equals(userId)) {
                throw new KnowledgeValidationException("无权操作该 Wiki 页: " + request.wikiId());
            }
        }
        String effectiveTopic = firstNonBlank(request.topic(),
                existing != null ? existing.getTopic() : null,
                request.title(),
                existing != null ? existing.getTitle() : null);
        String effectiveCollection = firstNonBlank(request.collection(),
                existing != null ? existing.getCollection() : null);
        String effectiveVisibility = firstNonBlank(request.visibility(),
                existing != null ? existing.getVisibility() : null);
        String titleHint = firstNonBlank(request.title(), existing != null ? existing.getTitle() : null);

        List<WikiBuildCandidate> candidates = selectCandidates(
                userId, request, existing, effectiveTopic, effectiveCollection, cfg);
        if (candidates.isEmpty()) {
            throw new KnowledgeValidationException("没有可用的知识源用于构建 Wiki（请检查 topic/collection/documentIds/chunkIds）");
        }

        String userPrompt = buildUserPrompt(effectiveTopic, titleHint, candidates);
        Prompt prompt = new Prompt(List.of(new SystemMessage(SYSTEM_PROMPT), new UserMessage(userPrompt)));
        long timeoutMs = cfg.getWikiBuildTimeoutMs() > 0 ? cfg.getWikiBuildTimeoutMs() : 30000L;
        ChatResponse response;
        Future<ChatResponse> future = executor.submit(() -> chatModel.call(prompt));
        try {
            response = future.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            log.warn("[RAG-WIKI-BUILD] LLM timeout after {}ms (topic='{}')", timeoutMs, effectiveTopic);
            return WikiBuildResult.failure("Wiki 构建失败: LLM 超时", List.of(), 0L, 0L, 0.0);
        } catch (Exception e) {
            future.cancel(true);
            log.warn("[RAG-WIKI-BUILD] LLM call failed (topic='{}'): {}", effectiveTopic, e.toString());
            return WikiBuildResult.failure("Wiki 构建失败: " + e.getMessage(), List.of(), 0L, 0L, 0.0);
        }

        UsageTotals totals = recordUsage(userId, response);
        String output = extractText(response);
        Optional<ParsedWiki> parsed = parseResponse(output, candidates);
        if (parsed.isEmpty()) {
            log.warn("[RAG-WIKI-BUILD] invalid/empty LLM output (topic='{}'), not persisting: '{}'",
                    effectiveTopic, truncate(output == null ? "" : output, 200));
            return WikiBuildResult.failure("Wiki 构建失败: LLM 输出非法或来源校验失败",
                    List.of(), totals.inputTokens(), totals.outputTokens(), totals.cost());
        }
        ParsedWiki wiki = parsed.get();
        List<String> sourceChunkIds = wiki.sourceChunkIds();
        Map<String, WikiBuildCandidate> byChunkId = new LinkedHashMap<>();
        for (WikiBuildCandidate candidate : candidates) {
            byChunkId.putIfAbsent(candidate.chunkId(), candidate);
        }
        List<WikiSourceRef> sourceRefs = new ArrayList<>();
        for (int i = 0; i < sourceChunkIds.size(); i++) {
            WikiBuildCandidate candidate = byChunkId.get(sourceChunkIds.get(i));
            if (candidate == null) {
                continue;
            }
            sourceRefs.add(WikiSourceRef.of(i + 1, candidate));
        }
        if (sourceRefs.isEmpty()) {
            return WikiBuildResult.failure("Wiki 构建失败: 无有效来源", List.of(),
                    totals.inputTokens(), totals.outputTokens(), totals.cost());
        }
        String finalTitle = truncate(wiki.title().trim(), MAX_FIELD_CHARS);
        String finalTopic = truncate(firstNonBlank(wiki.topic(), effectiveTopic, finalTitle), MAX_FIELD_CHARS);
        String finalSummary = wiki.summary() == null ? "" : wiki.summary().trim();
        String finalContent = wiki.content().trim();
        String finalVisibility = KnowledgeIngestService.normalizeVisibility(
                effectiveVisibility, cfg.getDefaultVisibility());
        String targetWikiId = existing != null ? existing.getId() : null;

        KnowledgeWikiDetail saved = wikiService.saveBuilt(userId, targetWikiId, finalVisibility,
                effectiveCollection, finalTitle, finalTopic, finalSummary, finalContent, sourceRefs);
        log.info("[RAG-WIKI-BUILD] userId={} actor={} wikiId={} version={} sources={} tokensIn={} tokensOut={} cost=¥{} elapsed={}ms title='{}'",
                userId, actor, saved.wikiId(), saved.version(), sourceRefs.size(),
                totals.inputTokens(), totals.outputTokens(), totals.cost(),
                System.currentTimeMillis() - start, finalTitle);
        return new WikiBuildResult(true, saved, null, KnowledgeWikiService.STATUS_ACTIVE,
                sourceChunkIds, totals.inputTokens(), totals.outputTokens(), totals.cost());
    }

    /** Rebuild an existing wiki page from its sourceRefs or request overrides. */
    public WikiBuildResult rebuild(Long userId, String wikiId, WikiBuildRequest override) {
        if (userId == null) {
            throw new KnowledgeValidationException("userId 不能为空");
        }
        if (wikiId == null || wikiId.isBlank()) {
            throw new KnowledgeValidationException("wikiId 不能为空");
        }
        KnowledgeWikiEntity existing = wikiService.findById(wikiId);
        if (existing == null || KnowledgeWikiService.STATUS_ARCHIVED.equalsIgnoreCase(existing.getStatus())) {
            throw new KnowledgeNotFoundException("Wiki 页不存在: " + wikiId);
        }
        if (existing.getOwnerUserId() != null && !existing.getOwnerUserId().equals(userId)) {
            throw new KnowledgeValidationException("无权操作该 Wiki 页: " + wikiId);
        }
        List<WikiSourceRef> existingRefs = wikiService.parseSourceRefs(existing.getSourceRefsJson());
        List<String> existingChunkIds = existingRefs.stream()
                .map(WikiSourceRef::chunkId)
                .filter(id -> id != null && !id.isBlank())
                .distinct().toList();
        List<String> existingDocumentIds = existingRefs.stream()
                .map(WikiSourceRef::documentId)
                .filter(id -> id != null && !id.isBlank())
                .distinct().toList();
        WikiBuildRequest req = override == null ? new WikiBuildRequest(null, null, null, null, null, null, null) : override;
        List<String> overrideChunkIds = req.chunkIds() == null ? List.of()
                : req.chunkIds().stream().filter(id -> id != null && !id.isBlank()).distinct().toList();
        List<String> overrideDocumentIds = req.documentIds() == null ? List.of()
                : req.documentIds().stream().filter(id -> id != null && !id.isBlank()).distinct().toList();
        List<String> chunkIds;
        List<String> documentIds;
        if (!overrideChunkIds.isEmpty()) {
            chunkIds = overrideChunkIds;
            documentIds = overrideDocumentIds;
        } else if (!overrideDocumentIds.isEmpty()) {
            chunkIds = List.of();
            documentIds = overrideDocumentIds;
        } else {
            chunkIds = existingChunkIds;
            documentIds = existingChunkIds.isEmpty() ? existingDocumentIds : List.of();
        }
        WikiBuildRequest combined = new WikiBuildRequest(
                wikiId,
                firstNonBlank(req.topic(), existing.getTopic(), existing.getTitle()),
                firstNonBlank(req.title(), existing.getTitle()),
                firstNonBlank(req.collection(), existing.getCollection()),
                documentIds,
                chunkIds,
                firstNonBlank(req.visibility(), existing.getVisibility()));
        return build(userId, combined, "rebuild");
    }

    // ========== Source selection ==========

    private List<WikiBuildCandidate> selectCandidates(Long userId, WikiBuildRequest request,
                                                      KnowledgeWikiEntity existing, String topic,
                                                      String collection, HarnessProperties.Rag cfg) {
        int maxChunks = cfg.getWikiBuildMaxChunks() > 0 ? cfg.getWikiBuildMaxChunks() : 40;
        int maxChars = cfg.getWikiBuildMaxChars() > 0 ? cfg.getWikiBuildMaxChars() : 16000;
        List<WikiBuildCandidate> raw = new ArrayList<>();
        List<String> requestedChunkIds = request.chunkIds();
        List<String> requestedDocIds = request.documentIds();

        // Rebuild/update without explicit source overrides: reuse existing source refs.
        if ((requestedChunkIds == null || requestedChunkIds.isEmpty())
                && (requestedDocIds == null || requestedDocIds.isEmpty())
                && existing != null) {
            List<WikiSourceRef> refs = wikiService.parseSourceRefs(existing.getSourceRefsJson());
            List<String> refChunkIds = refs.stream()
                    .map(WikiSourceRef::chunkId)
                    .filter(id -> id != null && !id.isBlank())
                    .distinct().toList();
            if (!refChunkIds.isEmpty()) {
                requestedChunkIds = refChunkIds;
            } else {
                List<String> refDocIds = refs.stream()
                        .map(WikiSourceRef::documentId)
                        .filter(id -> id != null && !id.isBlank())
                        .distinct().toList();
                if (!refDocIds.isEmpty()) {
                    requestedDocIds = refDocIds;
                }
            }
        }

        if (requestedChunkIds != null && !requestedChunkIds.isEmpty()) {
            raw = loadByChunkIds(userId, requestedChunkIds, collection);
        } else if (requestedDocIds != null && !requestedDocIds.isEmpty()) {
            raw = loadByDocumentIds(userId, requestedDocIds, collection, maxChunks);
        } else {
            raw = loadByTopic(userId, topic, collection, maxChunks, cfg);
        }
        return boundCandidates(raw, maxChunks, maxChars);
    }

    private List<WikiBuildCandidate> loadByChunkIds(Long userId, List<String> chunkIds, String collection) {
        List<String> ids = chunkIds.stream().filter(id -> id != null && !id.isBlank()).distinct().toList();
        if (ids.isEmpty()) {
            return List.of();
        }
        List<KnowledgeChunkEntity> chunks = repository.findVisibleChunksByIds(userId, ids, collection, null);
        if (chunks == null || chunks.isEmpty()) {
            return List.of();
        }
        Map<String, KnowledgeChunkEntity> byId = new LinkedHashMap<>();
        for (KnowledgeChunkEntity chunk : chunks) {
            if (chunk != null && chunk.getId() != null) {
                byId.putIfAbsent(chunk.getId(), chunk);
            }
        }
        List<KnowledgeChunkEntity> ordered = new ArrayList<>();
        for (String id : ids) {
            KnowledgeChunkEntity chunk = byId.get(id);
            if (chunk != null && (chunk.getLevel() == null || "child".equalsIgnoreCase(chunk.getLevel()))) {
                ordered.add(chunk);
            }
        }
        return toCandidates(userId, ordered);
    }

    private List<WikiBuildCandidate> loadByDocumentIds(Long userId, List<String> documentIds,
                                                       String collection, int maxChunks) {
        List<String> ids = documentIds.stream().filter(id -> id != null && !id.isBlank()).distinct().toList();
        if (ids.isEmpty()) {
            return List.of();
        }
        List<KnowledgeDocumentEntity> docs = repository.findVisibleDocumentsByIds(userId, ids);
        if (docs == null || docs.isEmpty()) {
            return List.of();
        }
        Map<String, KnowledgeDocumentEntity> docById = new LinkedHashMap<>();
        for (KnowledgeDocumentEntity doc : docs) {
            if (doc != null && doc.getId() != null) {
                docById.putIfAbsent(doc.getId(), doc);
            }
        }
        List<KnowledgeChunkEntity> chunks = new ArrayList<>();
        for (String id : ids) {
            KnowledgeDocumentEntity doc = docById.get(id);
            if (doc == null) {
                continue;
            }
            if (collection != null && !collection.isBlank()
                    && (doc.getCollection() == null || !collection.equals(doc.getCollection()))) {
                continue;
            }
            List<KnowledgeChunkEntity> children = repository.findChildChunksByDocumentId(id);
            if (children != null) {
                chunks.addAll(children);
            }
            if (chunks.size() >= maxChunks) {
                break;
            }
        }
        return toCandidates(userId, chunks);
    }

    private List<WikiBuildCandidate> loadByTopic(Long userId, String topic, String collection,
                                                 int maxChunks, HarnessProperties.Rag cfg) {
        List<WikiBuildCandidate> result = new ArrayList<>();
        if (topic != null && !topic.isBlank() && knowledgeService != null) {
            try {
                KnowledgeSearchOptions options = new KnowledgeSearchOptions(
                        Math.min(maxChunks, cfg.getMaxTopK() > 0 ? cfg.getMaxTopK() : 20),
                        collection, null, null, false, false);
                KnowledgeSearchResult searchResult = knowledgeService.search(userId, topic, options);
                if (searchResult != null && searchResult.hits() != null) {
                    for (KnowledgeHit hit : searchResult.hits()) {
                        if (hit == null || hit.chunkId() == null || hit.chunkId().isBlank()) {
                            continue;
                        }
                        result.add(new WikiBuildCandidate(hit.chunkId(), hit.documentId(),
                                hit.title(), hit.sectionPath(), hit.content(), hit.contentHash(),
                                hit.collection()));
                    }
                }
            } catch (Exception e) {
                log.warn("[RAG-WIKI-BUILD] topic recall failed, falling back to collection docs: {}",
                        e.getMessage());
            }
        }
        // No topic hits and a collection is specified: take the newest visible active docs in it.
        if (result.isEmpty() && collection != null && !collection.isBlank()) {
            List<KnowledgeDocumentEntity> docs = repository.listVisibleDocuments(
                    userId, collection, 0, Math.max(1, Math.min(maxChunks, 10)));
            if (docs != null) {
                for (KnowledgeDocumentEntity doc : docs) {
                    if (doc == null || doc.getId() == null) {
                        continue;
                    }
                    List<KnowledgeChunkEntity> children = repository.findChildChunksByDocumentId(doc.getId());
                    if (children == null) {
                        continue;
                    }
                    for (KnowledgeChunkEntity child : children) {
                        if (child == null || child.getId() == null || child.getContent() == null
                                || child.getContent().isBlank()) {
                            continue;
                        }
                        result.add(new WikiBuildCandidate(child.getId(), doc.getId(),
                                child.getTitle() != null ? child.getTitle() : doc.getTitle(),
                                child.getSectionPath(), child.getContent(), child.getContentHash(),
                                doc.getCollection()));
                        if (result.size() >= maxChunks) {
                            break;
                        }
                    }
                    if (result.size() >= maxChunks) {
                        break;
                    }
                }
            }
        }
        return result;
    }

    private List<WikiBuildCandidate> toCandidates(Long userId, List<KnowledgeChunkEntity> chunks) {
        if (chunks == null || chunks.isEmpty()) {
            return List.of();
        }
        Set<String> docIds = new LinkedHashSet<>();
        for (KnowledgeChunkEntity chunk : chunks) {
            if (chunk != null && chunk.getDocumentId() != null) {
                docIds.add(chunk.getDocumentId());
            }
        }
        Map<String, KnowledgeDocumentEntity> docsById = new LinkedHashMap<>();
        if (!docIds.isEmpty()) {
            List<KnowledgeDocumentEntity> docs = repository.findVisibleDocumentsByIds(userId, docIds);
            if (docs != null) {
                for (KnowledgeDocumentEntity doc : docs) {
                    if (doc != null && doc.getId() != null) {
                        docsById.putIfAbsent(doc.getId(), doc);
                    }
                }
            }
        }
        List<WikiBuildCandidate> result = new ArrayList<>();
        for (KnowledgeChunkEntity chunk : chunks) {
            if (chunk == null || chunk.getId() == null || chunk.getId().isBlank()
                    || chunk.getContent() == null || chunk.getContent().isBlank()) {
                continue;
            }
            KnowledgeDocumentEntity doc = docsById.get(chunk.getDocumentId());
            if (doc == null) {
                continue; // permission/active check: document must be visible
            }
            result.add(new WikiBuildCandidate(
                    chunk.getId(),
                    chunk.getDocumentId(),
                    chunk.getTitle() != null && !chunk.getTitle().isBlank() ? chunk.getTitle() : doc.getTitle(),
                    chunk.getSectionPath(),
                    chunk.getContent(),
                    chunk.getContentHash(),
                    doc.getCollection()));
        }
        return result;
    }

    private static List<WikiBuildCandidate> boundCandidates(List<WikiBuildCandidate> raw,
                                                            int maxChunks, int maxChars) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        List<WikiBuildCandidate> bounded = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        int usedChars = 0;
        for (WikiBuildCandidate candidate : raw) {
            if (candidate == null || candidate.chunkId() == null || candidate.chunkId().isBlank()
                    || candidate.content() == null || candidate.content().isBlank()) {
                continue;
            }
            if (bounded.size() >= maxChunks || usedChars >= maxChars) {
                break;
            }
            if (!seen.add(candidate.chunkId())) {
                continue;
            }
            int remaining = maxChars - usedChars;
            if (remaining <= 0) {
                break;
            }
            String content = candidate.content();
            if (content.length() > remaining) {
                content = content.substring(0, remaining);
            }
            usedChars += content.length();
            bounded.add(new WikiBuildCandidate(candidate.chunkId(), candidate.documentId(),
                    candidate.title(), candidate.sectionPath(), content,
                    candidate.contentHash(), candidate.collection()));
        }
        return bounded;
    }

    // ========== Prompt / parsing ==========

    private String buildUserPrompt(String topic, String titleHint, List<WikiBuildCandidate> candidates) {
        StringBuilder sb = new StringBuilder();
        sb.append("主题：").append(topic == null ? "" : topic).append('\n');
        if (titleHint != null && !titleHint.isBlank()) {
            sb.append("期望标题（可参考）：").append(titleHint).append('\n');
        }
        sb.append("候选资料片段（只能在 sourceChunkIds 中使用以下 chunkId）：\n");
        for (int i = 0; i < candidates.size(); i++) {
            WikiBuildCandidate c = candidates.get(i);
            sb.append('[').append(i + 1).append("] chunkId=").append(c.chunkId())
                    .append(" documentId=").append(c.documentId())
                    .append(" title=").append(c.title() == null ? "" : c.title());
            if (c.sectionPath() != null && !c.sectionPath().isBlank()) {
                sb.append(" section=").append(c.sectionPath());
            }
            if (c.collection() != null && !c.collection().isBlank()) {
                sb.append(" collection=").append(c.collection());
            }
            sb.append('\n').append(c.content()).append('\n');
        }
        return sb.toString();
    }

    record ParsedWiki(String title, String topic, String summary, String content,
                      List<String> sourceChunkIds) {
    }

    Optional<ParsedWiki> parseResponse(String raw, List<WikiBuildCandidate> candidates) {
        if (raw == null || raw.isBlank()) {
            return Optional.empty();
        }
        Set<String> candidateIds = new HashSet<>();
        for (WikiBuildCandidate candidate : candidates) {
            if (candidate != null && candidate.chunkId() != null) {
                candidateIds.add(candidate.chunkId());
            }
        }
        try {
            String json = RagReranker.stripJsonWrapper(raw);
            JsonNode root = objectMapper.readTree(json);
            if (root == null || !root.isObject()) {
                return Optional.empty();
            }
            String title = textField(root, "title");
            String content = textField(root, "content");
            if (title == null || title.isBlank() || content == null || content.isBlank()) {
                log.warn("[RAG-WIKI-BUILD] LLM output missing non-empty title/content");
                return Optional.empty();
            }
            JsonNode idsNode = root.get("sourceChunkIds");
            if (idsNode == null || !idsNode.isArray() || idsNode.isEmpty()) {
                log.warn("[RAG-WIKI-BUILD] LLM output missing/empty sourceChunkIds");
                return Optional.empty();
            }
            List<String> ids = new ArrayList<>();
            Set<String> seen = new LinkedHashSet<>();
            for (JsonNode item : idsNode) {
                if (!item.isTextual()) {
                    return Optional.empty();
                }
                String id = item.asText().trim();
                if (id.isEmpty() || !candidateIds.contains(id)) {
                    log.warn("[RAG-WIKI-BUILD] discarding wiki build: fabricated sourceChunkId '{}'", id);
                    return Optional.empty();
                }
                if (seen.add(id)) {
                    ids.add(id);
                }
            }
            if (ids.isEmpty()) {
                return Optional.empty();
            }
            String topic = textField(root, "topic");
            String summary = textField(root, "summary");
            return Optional.of(new ParsedWiki(title.trim(), topic == null ? "" : topic.trim(),
                    summary == null ? "" : summary.trim(), content.trim(), List.copyOf(ids)));
        } catch (Exception e) {
            log.warn("[RAG-WIKI-BUILD] failed to parse LLM JSON: {}", e.getMessage());
            return Optional.empty();
        }
    }

    private static String textField(JsonNode root, String field) {
        JsonNode node = root.get(field);
        return node != null && node.isTextual() ? node.asText() : null;
    }

    // ========== Usage / tracing ==========

    private record UsageTotals(long inputTokens, long outputTokens, double cost) {
    }

    private UsageTotals recordUsage(Long userId, ChatResponse response) {
        try {
            if (response == null || response.getMetadata() == null) {
                return new UsageTotals(0L, 0L, 0.0);
            }
            Usage usage = response.getMetadata().getUsage();
            if (usage == null) {
                return new UsageTotals(0L, 0L, 0.0);
            }
            long input = usage.getPromptTokens() == null ? 0L : usage.getPromptTokens();
            long output = usage.getCompletionTokens() == null ? 0L : usage.getCompletionTokens();
            if (input == 0L && output == 0L) {
                return new UsageTotals(0L, 0L, 0.0);
            }
            TokenUsage tokenUsage = TokenUsage.of(input, output);
            String costSession = properties.getRag().getWikiBuildCostSession();
            if (costSession == null || costSession.isBlank()) {
                costSession = "rag-wiki-build";
            }
            log.info("[RAG-WIKI-BUILD] usage userId={} session={} in={} out={} cost=¥{}",
                    userId, costSession, input, output, tokenUsage.cost());
            if (costTracker != null && userId != null) {
                try {
                    costTracker.record(userId, costSession, tokenUsage);
                } catch (Exception e) {
                    log.warn("[RAG-WIKI-BUILD] failed to record cost usage: {}", e.getMessage());
                }
            }
            return new UsageTotals(input, output, tokenUsage.cost());
        } catch (Exception e) {
            log.warn("[RAG-WIKI-BUILD] failed to read LLM usage: {}", e.getMessage());
            return new UsageTotals(0L, 0L, 0.0);
        }
    }

    private void recordBuildTrace(WikiBuildResult result, WikiBuildRequest request, String actor,
                                  long start, String status, String error) {
        long duration = Math.max(0, System.currentTimeMillis() - start);
        if (traceRecorder != null) {
            Map<String, Object> attrs = new LinkedHashMap<>();
            KnowledgeWikiDetail wiki = result != null ? result.wiki() : null;
            attrs.put("wikiId", wiki != null ? wiki.wikiId()
                    : (request != null ? request.wikiId() : null));
            attrs.put("topic", wiki != null ? wiki.topic()
                    : (request != null ? firstNonBlank(request.topic(), request.title()) : null));
            attrs.put("collection", wiki != null ? wiki.collection()
                    : (request != null ? request.collection() : null));
            attrs.put("actor", actor);
            attrs.put("sourceChunkIds", result != null ? result.sourceChunkIds() : List.of());
            attrs.put("version", wiki != null ? wiki.version() : null);
            attrs.put("inputTokens", result != null ? result.inputTokens() : 0L);
            attrs.put("outputTokens", result != null ? result.outputTokens() : 0L);
            attrs.put("cost", result != null ? result.cost() : 0.0);
            attrs.put("durationMs", duration);
            attrs.put("status", status);
            if (error != null) {
                attrs.put("error", error);
            }
            traceRecorder.record("wiki_build", "build", status, duration, attrs);
        }
    }

    // ========== Optional scheduled stale refresh ==========

    /**
     * Cron-driven limited rebuild of stale wiki pages. No-op unless
     * {@code uct8086.ai.rag.wiki-auto-refresh-enabled=true}.
     */
    @Scheduled(cron = "${uct8086.ai.rag.wiki-refresh-cron:0 0 4 * * *}")
    public void scheduledRefresh() {
        HarnessProperties.Rag cfg = properties.getRag();
        if (!cfg.isWikiAutoRefreshEnabled()) {
            return;
        }
        try {
            int max = cfg.getWikiRefreshMaxPages() > 0 ? cfg.getWikiRefreshMaxPages() : 5;
            int rebuilt = refreshStaleWikis(max);
            log.info("[RAG-WIKI-BUILD] scheduled stale refresh done: rebuilt={} max={}", rebuilt, max);
        } catch (Exception e) {
            log.warn("[RAG-WIKI-BUILD] scheduled stale refresh failed: {}", e.getMessage());
        }
    }

    /** Rebuild up to {@code maxPages} stale wiki pages (best-effort, Redis lock optional). */
    public int refreshStaleWikis(int maxPages) {
        List<KnowledgeWikiEntity> stale = wikiService.findStaleWikis(maxPages);
        if (stale == null || stale.isEmpty()) {
            return 0;
        }
        int rebuilt = 0;
        for (KnowledgeWikiEntity wiki : stale) {
            if (wiki == null || wiki.getId() == null) {
                continue;
            }
            String lockKey = REFRESH_LOCK_PREFIX + wiki.getId();
            boolean locked = false;
            boolean lockAcquired = true;
            if (redisTemplate != null) {
                try {
                    Boolean ok = redisTemplate.opsForValue().setIfAbsent(lockKey, "1", Duration.ofMinutes(10));
                    lockAcquired = !Boolean.FALSE.equals(ok);
                    locked = lockAcquired;
                } catch (Exception e) {
                    log.debug("[RAG-WIKI-BUILD] refresh lock unavailable, proceeding: {}", e.getMessage());
                }
            }
            if (!lockAcquired) {
                continue;
            }
            try {
                Long owner = wiki.getOwnerUserId() == null ? 0L : wiki.getOwnerUserId();
                WikiBuildResult result = rebuild(owner, wiki.getId(), null);
                if (result != null && result.success()) {
                    rebuilt++;
                }
            } catch (Exception e) {
                log.warn("[RAG-WIKI-BUILD] stale refresh failed wikiId={}: {}", wiki.getId(), e.getMessage());
            } finally {
                if (locked && redisTemplate != null) {
                    try {
                        redisTemplate.delete(lockKey);
                    } catch (Exception ignored) {
                    }
                }
            }
        }
        return rebuilt;
    }

    // ========== Helpers ==========

    private static String extractText(ChatResponse response) {
        if (response == null || response.getResult() == null
                || response.getResult().getOutput() == null) {
            return null;
        }
        return response.getResult().getOutput().getText();
    }

    private static String firstNonBlank(String... values) {
        if (values != null) {
            for (String value : values) {
                if (value != null && !value.isBlank()) {
                    return value.trim();
                }
            }
        }
        return null;
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return "";
        }
        String trimmed = value.trim();
        return trimmed.length() <= max ? trimmed : trimmed.substring(0, max) + "…";
    }
}
