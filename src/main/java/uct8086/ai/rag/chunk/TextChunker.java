package uct8086.ai.rag.chunk;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import uct8086.ai.core.config.HarnessProperties;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure, deterministic recursive text chunker.
 *
 * <p>Pipeline:
 * <ol>
 *   <li>split the document into sections by Markdown ATX headings ({@code # .. ######}) and
 *       build a {@code section_path} such as {@code 概述 > 安装};</li>
 *   <li>recursively split each section by blank lines, paragraph/newline, sentence and
 *       clause separators (hard-cut only as a last resort) into spans no longer than
 *       {@code chunkSize};</li>
 *   <li>pack spans into chunks with {@code chunkOverlap} characters of trailing overlap;</li>
 *   <li>group consecutive child chunks of one section into Small-to-Big parent windows no
 *       larger than {@code parentChunkSize} (only child chunks are vectorized).</li>
 * </ol>
 */
@Component
public class TextChunker {

    /** Preferred split boundaries, from coarsest to finest. */
    private static final String[] SEPARATORS = {
            "\n\n", "\n", "。", "！", "？", ". ", "! ", "? ", "；", "; ", "，", ", ", " "
    };

    private static final Pattern HEADING = Pattern.compile("^(#{1,6})\\s+(.+?)\\s*#*\\s*$");
    private static final int MAX_TITLE_CHARS = 255;
    private static final int MAX_SECTION_PATH_CHARS = 512;

    private final int chunkSize;
    private final int chunkOverlap;
    private final int parentChunkSize;

    @Autowired
    public TextChunker(HarnessProperties properties) {
        this(properties.getRag().getChunkSize(),
                properties.getRag().getChunkOverlap(),
                properties.getRag().getParentChunkSize());
    }

    public TextChunker(int chunkSize, int chunkOverlap, int parentChunkSize) {
        this.chunkSize = Math.max(1, chunkSize);
        this.chunkOverlap = Math.max(0, Math.min(chunkOverlap, this.chunkSize - 1));
        this.parentChunkSize = Math.max(this.chunkSize, parentChunkSize);
    }

    public int chunkSize() {
        return chunkSize;
    }

    public int chunkOverlap() {
        return chunkOverlap;
    }

    public int parentChunkSize() {
        return parentChunkSize;
    }

    /**
     * One indexed child chunk. {@code parentIndex} points into
     * {@link ChunkResult#parentContents()} or is {@code -1} when the chunk has no parent.
     */
    public record Chunk(String content, String title, String sectionPath, int index,
                        int parentIndex, int charCount, int tokenEstimate) {
    }

    /**
     * Result of a split: indexed child chunks plus the parent window contents they refer to.
     */
    public record ChunkResult(List<Chunk> chunks, List<String> parentContents) {
        public ChunkResult {
            chunks = chunks == null ? List.of() : List.copyOf(chunks);
            parentContents = parentContents == null ? List.of() : List.copyOf(parentContents);
        }

        public static ChunkResult empty() {
            return new ChunkResult(List.of(), List.of());
        }
    }

    private record Heading(int level, String title) {
    }

    private record Section(String path, String text) {
    }

    private record Span(int start, int end) {
    }

    private record RawChunk(String content, int start, int end) {
    }

    /**
     * Split {@code content} into child chunks (with overlap and metadata) and optional
     * parent windows. Returns an empty result for null/blank content.
     */
    public ChunkResult split(String content, String title) {
        if (content == null) {
            return ChunkResult.empty();
        }
        String normalized = content.replace("\r\n", "\n").replace('\r', '\n').trim();
        if (normalized.isEmpty()) {
            return ChunkResult.empty();
        }

        List<Chunk> allChunks = new ArrayList<>();
        List<String> parentContents = new ArrayList<>();
        int childIndex = 0;

        for (Section section : parseSections(normalized)) {
            if (section.text().isBlank()) {
                continue;
            }
            List<RawChunk> rawChunks = packChunks(section.text(), splitSpans(section.text(), 0, section.text().length(), 0, new ArrayList<>()));
            if (rawChunks.isEmpty()) {
                continue;
            }
            int[] parentIndexByChunk = assignParents(section.text(), rawChunks, parentContents);
            String chunkTitle = resolveTitle(title, section.path());
            String sectionPath = section.path().isBlank() ? null : truncate(section.path(), MAX_SECTION_PATH_CHARS);

            for (int i = 0; i < rawChunks.size(); i++) {
                String chunkContent = rawChunks.get(i).content().trim();
                if (chunkContent.isEmpty()) {
                    continue;
                }
                allChunks.add(new Chunk(
                        chunkContent,
                        chunkTitle,
                        sectionPath,
                        childIndex++,
                        parentIndexByChunk[i],
                        chunkContent.length(),
                        Math.max(1, chunkContent.length() / 2)));
            }
        }
        return new ChunkResult(allChunks, parentContents);
    }

    // ========== Heading parsing ==========

    private List<Section> parseSections(String normalized) {
        List<Section> sections = new ArrayList<>();
        List<Heading> headings = new ArrayList<>();
        StringBuilder body = new StringBuilder();
        boolean seenHeading = false;

        for (String line : normalized.split("\n", -1)) {
            Matcher matcher = HEADING.matcher(line);
            if (matcher.matches()) {
                if (!body.toString().isBlank()) {
                    sections.add(new Section(buildPath(headings), body.toString()));
                }
                body.setLength(0);
                int level = matcher.group(1).length();
                String text = matcher.group(2).trim();
                while (!headings.isEmpty() && headings.get(headings.size() - 1).level() >= level) {
                    headings.remove(headings.size() - 1);
                }
                headings.add(new Heading(level, text));
                seenHeading = true;
            } else {
                if (body.length() > 0) {
                    body.append('\n');
                }
                body.append(line);
            }
        }
        if (!body.toString().isBlank()) {
            sections.add(new Section(buildPath(headings), body.toString()));
        }
        if (sections.isEmpty()) {
            // Only headings or no body left: fall back to chunking the whole text.
            return List.of(new Section("", normalized));
        }
        return sections;
    }

    private static String buildPath(List<Heading> headings) {
        if (headings.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < headings.size(); i++) {
            if (i > 0) {
                sb.append(" > ");
            }
            sb.append(headings.get(i).title());
        }
        return sb.toString();
    }

    private static String resolveTitle(String docTitle, String sectionPath) {
        if (docTitle != null && !docTitle.isBlank()) {
            return truncate(docTitle.trim(), MAX_TITLE_CHARS);
        }
        if (sectionPath != null && !sectionPath.isBlank()) {
            int sep = sectionPath.lastIndexOf(" > ");
            String last = sep >= 0 ? sectionPath.substring(sep + 3) : sectionPath;
            return truncate(last.trim(), MAX_TITLE_CHARS);
        }
        return null;
    }

    // ========== Recursive splitting ==========

    private List<Span> splitSpans(String text, int start, int end, int sepIndex, List<Span> out) {
        int s = start;
        int e = end;
        while (s < e && Character.isWhitespace(text.charAt(s))) {
            s++;
        }
        while (e > s && Character.isWhitespace(text.charAt(e - 1))) {
            e--;
        }
        if (s >= e) {
            return out;
        }
        if (e - s <= chunkSize) {
            out.add(new Span(s, e));
            return out;
        }
        if (sepIndex >= SEPARATORS.length) {
            for (int pos = s; pos < e; pos += chunkSize) {
                addTrimmedSpan(text, pos, Math.min(pos + chunkSize, e), out);
            }
            return out;
        }
        String separator = SEPARATORS[sepIndex];
        List<int[]> pieces = new ArrayList<>();
        int pieceStart = s;
        int idx;
        while ((idx = text.indexOf(separator, pieceStart)) >= 0 && idx < e) {
            int cut = idx + separator.length();
            if (cut > e) {
                break;
            }
            pieces.add(new int[]{pieceStart, cut});
            pieceStart = cut;
        }
        if (pieceStart < e) {
            pieces.add(new int[]{pieceStart, e});
        }
        if (pieces.size() <= 1) {
            return splitSpans(text, s, e, sepIndex + 1, out);
        }
        for (int[] piece : pieces) {
            splitSpans(text, piece[0], piece[1], sepIndex + 1, out);
        }
        return out;
    }

    private static void addTrimmedSpan(String text, int start, int end, List<Span> out) {
        int s = start;
        int e = end;
        while (s < e && Character.isWhitespace(text.charAt(s))) {
            s++;
        }
        while (e > s && Character.isWhitespace(text.charAt(e - 1))) {
            e--;
        }
        if (s < e) {
            out.add(new Span(s, e));
        }
    }

    private List<RawChunk> packChunks(String text, List<Span> spans) {
        List<RawChunk> chunks = new ArrayList<>();
        if (spans.isEmpty()) {
            return chunks;
        }
        int start = spans.get(0).start();
        int end = spans.get(0).end();
        for (int i = 1; i < spans.size(); i++) {
            Span span = spans.get(i);
            if (span.end() - start <= chunkSize) {
                end = Math.max(end, span.end());
                continue;
            }
            chunks.add(new RawChunk(text.substring(start, end), start, end));
            // Start the next chunk with up to chunkOverlap trailing characters, while
            // guaranteeing that this span still fits inside chunkSize.
            int minStartForSpan = span.end() - chunkSize;
            int nextStart = Math.max(end - chunkOverlap, minStartForSpan);
            if (nextStart >= span.end()) {
                nextStart = span.start();
            }
            // Do not start on whitespace; move forward but stay inside the span.
            int trimmed = nextStart;
            while (trimmed < span.start() && Character.isWhitespace(text.charAt(trimmed))) {
                trimmed++;
            }
            start = trimmed;
            end = span.end();
        }
        String last = text.substring(start, end);
        if (!last.isBlank()) {
            chunks.add(new RawChunk(last, start, end));
        }
        return chunks;
    }

    // ========== Parent windows ==========

    private int[] assignParents(String sectionText, List<RawChunk> rawChunks, List<String> parentContents) {
        int[] parentIndex = new int[rawChunks.size()];
        for (int i = 0; i < parentIndex.length; i++) {
            parentIndex[i] = -1;
        }
        if (rawChunks.size() < 2 || parentChunkSize <= chunkSize) {
            return parentIndex;
        }
        int i = 0;
        while (i < rawChunks.size()) {
            int groupStart = rawChunks.get(i).start();
            int j = i;
            while (j + 1 < rawChunks.size()
                    && rawChunks.get(j + 1).end() - groupStart <= parentChunkSize) {
                j++;
            }
            if (j > i) {
                int groupEnd = rawChunks.get(j).end();
                String parent = sectionText.substring(groupStart, groupEnd).trim();
                if (!parent.isEmpty()) {
                    int pIndex = parentContents.size();
                    parentContents.add(parent);
                    for (int k = i; k <= j; k++) {
                        parentIndex[k] = pIndex;
                    }
                }
            }
            i = j + 1;
        }
        return parentIndex;
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max);
    }
}
