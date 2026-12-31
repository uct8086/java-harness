package uct8086.ai.memory.merge;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class MemoryLexicalSimilarityTest {

    @Test
    void detectsChineseNearSynonymPreferencesAboveThreshold() {
        double score = MemoryLexicalSimilarity.dice("用户偏好使用中文交流。", "用户使用中文沟通");
        assertThat(score).isGreaterThanOrEqualTo(0.25);
        assertThat(MemoryLexicalSimilarity.dice("用户偏好使用中文交流", "用户偏好中文交流"))
                .isGreaterThanOrEqualTo(0.25);
        assertThat(MemoryLexicalSimilarity.dice("用户偏好使用中文交流", "用户喜欢喝咖啡"))
                .isLessThan(0.25);
    }

    @Test
    void detectsOahProjectDuplicatesWithPunctuationAndCaseNormalization() {
        double score = MemoryLexicalSimilarity.dice(
                "OAH 项目：一个智能体协作平台", "oah项目 智能体协作平台");
        assertThat(score).isGreaterThanOrEqualTo(0.5);
        assertThat(MemoryLexicalSimilarity.dice("OAH Project: Alpha", "oah-project alpha"))
                .isEqualTo(1.0);
    }

    @Test
    void supportsEnglishTokensAndBoundaryInputs() {
        double score = MemoryLexicalSimilarity.dice("Prefers Java 21", "Prefer Java 21");
        assertThat(score).isGreaterThan(0.5);
        assertThat(MemoryLexicalSimilarity.dice("男", "男")).isEqualTo(1.0);
        assertThat(MemoryLexicalSimilarity.dice("男", "女")).isZero();
        assertThat(MemoryLexicalSimilarity.dice("", "anything")).isZero();
        assertThat(MemoryLexicalSimilarity.dice((String) null, (String) null)).isZero();
        assertThat(MemoryLexicalSimilarity.features("  ...  ")).isEmpty();
    }
}
