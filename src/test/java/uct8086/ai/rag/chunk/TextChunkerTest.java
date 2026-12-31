package uct8086.ai.rag.chunk;

import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class TextChunkerTest {

    @Test
    void returnsEmptyForNullAndBlankContent() {
        TextChunker chunker = new TextChunker(80, 20, 200);

        assertThat(chunker.split(null, "t").chunks()).isEmpty();
        assertThat(chunker.split("", "t").chunks()).isEmpty();
        assertThat(chunker.split("   \n\t  ", "t").chunks()).isEmpty();
        assertThat(chunker.split("   ", "t").parentContents()).isEmpty();
    }

    @Test
    void splitsLongTextIntoBoundedChunksWithOverlap() {
        TextChunker chunker = new TextChunker(24, 8, 200);
        String content = "第一句话内容比较长一些。第二句话内容也比较长。第三句话内容继续补充。第四句话内容收尾结束。";

        TextChunker.ChunkResult result = chunker.split(content, "标题");
        List<TextChunker.Chunk> chunks = result.chunks();

        assertThat(chunks).hasSizeGreaterThan(1);
        for (int i = 0; i < chunks.size(); i++) {
            TextChunker.Chunk chunk = chunks.get(i);
            assertThat(chunk.content().length()).isLessThanOrEqualTo(24);
            assertThat(chunk.content()).isNotBlank();
            assertThat(chunk.index()).isEqualTo(i);
            assertThat(chunk.title()).isEqualTo("标题");
            assertThat(chunk.charCount()).isEqualTo(chunk.content().length());
            assertThat(chunk.tokenEstimate()).isGreaterThanOrEqualTo(1);
        }
        // Adjacent chunks must overlap (at least some trailing characters repeat).
        for (int i = 0; i < chunks.size() - 1; i++) {
            String prev = chunks.get(i).content();
            String next = chunks.get(i + 1).content();
            int maxOverlap = Math.min(8, Math.min(prev.length(), next.length()));
            boolean overlaps = false;
            for (int len = maxOverlap; len >= 1; len--) {
                if (next.startsWith(prev.substring(prev.length() - len))) {
                    overlaps = true;
                    break;
                }
            }
            assertThat(overlaps).as("chunk %d -> %d should overlap", i, i + 1).isTrue();
        }
    }

    @Test
    void headingSectionsProduceSectionPathsAndTitleMetadata() {
        TextChunker chunker = new TextChunker(100, 10, 200);
        String content = """
                # 概述
                这是概述内容。

                ## 安装
                安装步骤说明。

                # 使用
                使用说明内容。
                """;

        TextChunker.ChunkResult result = chunker.split(content, "产品手册");
        List<TextChunker.Chunk> chunks = result.chunks();

        assertThat(chunks).hasSize(3);
        assertThat(chunks).extracting(TextChunker.Chunk::sectionPath)
                .containsExactly("概述", "概述 > 安装", "使用");
        assertThat(chunks).extracting(TextChunker.Chunk::content)
                .containsExactly("这是概述内容。", "安装步骤说明。", "使用说明内容。");
        assertThat(chunks).allSatisfy(c -> assertThat(c.title()).isEqualTo("产品手册"));
        assertThat(result.parentContents()).isEmpty();
    }

    @Test
    void parentWindowsGroupConsecutiveChildChunks() {
        TextChunker chunker = new TextChunker(24, 6, 90);
        String sentence = "这是一段用于测试父块聚合的完整句子。";
        String content = String.join("", Collections.nCopies(12, sentence));

        TextChunker.ChunkResult result = chunker.split(content, "长文");

        assertThat(result.chunks().size()).isGreaterThan(3);
        assertThat(result.parentContents()).isNotEmpty();
        assertThat(result.parentContents()).allSatisfy(parent -> {
            assertThat(parent).isNotBlank();
            assertThat(parent.length()).isLessThanOrEqualTo(90);
        });
        boolean hasParent = false;
        for (TextChunker.Chunk chunk : result.chunks()) {
            assertThat(chunk.content().length()).isLessThanOrEqualTo(24);
            if (chunk.parentIndex() >= 0) {
                hasParent = true;
                assertThat(chunk.parentIndex()).isLessThan(result.parentContents().size());
                String parent = result.parentContents().get(chunk.parentIndex());
                assertThat(parent).contains(chunk.content());
            }
        }
        assertThat(hasParent).isTrue();
    }

    @Test
    void titleFallsBackToLastHeadingWhenDocumentTitleMissing() {
        TextChunker chunker = new TextChunker(100, 10, 200);

        TextChunker.ChunkResult result = chunker.split("# 章节标题\n正文内容", null);

        assertThat(result.chunks()).hasSize(1);
        assertThat(result.chunks().get(0).title()).isEqualTo("章节标题");
        assertThat(result.chunks().get(0).sectionPath()).isEqualTo("章节标题");
    }

    @Test
    void headingsOnlyContentFallsBackToWholeTextChunk() {
        TextChunker chunker = new TextChunker(100, 10, 200);

        TextChunker.ChunkResult result = chunker.split("# 只有标题", "文档标题");

        assertThat(result.chunks()).hasSize(1);
        assertThat(result.chunks().get(0).content()).isEqualTo("# 只有标题");
        assertThat(result.chunks().get(0).title()).isEqualTo("文档标题");
    }

    @Test
    void normalizesCrlfAndClampsInvalidConfig() {
        TextChunker chunker = new TextChunker(0, 999, -5);
        assertThat(chunker.chunkSize()).isEqualTo(1);
        assertThat(chunker.chunkOverlap()).isZero();
        assertThat(chunker.parentChunkSize()).isEqualTo(1);

        TextChunker normal = new TextChunker(50, 10, 200);
        TextChunker.ChunkResult result = normal.split("第一段\r\n\r\n第二段\r\n", "t");
        assertThat(result.chunks()).isNotEmpty();
        assertThat(result.chunks().get(0).content()).doesNotContain("\r");
    }
}
