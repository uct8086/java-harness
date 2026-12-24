package uct8086.ai.core.conversation.understanding;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies domain-agnostic normalization: NFKC, full/half-width punctuation,
 * whitespace collapsing and leading/trailing punctuation removal.
 */
class QueryNormalizerTest {

    @Test
    void stripsTrailingFullWidthQuestionMarkExclamationAndSurroundingSpaces() {
        assertThat(QueryNormalizer.normalize("  星巴克年假有几天？  ")).isEqualTo("星巴克年假有几天");
        assertThat(QueryNormalizer.normalize("爱心假呢！")).isEqualTo("爱心假呢");
        assertThat(QueryNormalizer.normalize("怎么申请?")).isEqualTo("怎么申请");
        assertThat(QueryNormalizer.normalize("报销标准呢～")).isEqualTo("报销标准呢");
    }

    @Test
    void normalizesNfkcFullWidthLettersDigitsAndSpaces() {
        assertThat(QueryNormalizer.normalize("ＡＢＣ　１２３")).isEqualTo("ABC 123");
    }

    @Test
    void normalizesFullWidthAndHalfWidthPunctuation() {
        assertThat(QueryNormalizer.normalize("a，b。c；d：e～f、g？！"))
                .isEqualTo("a,b.c;d:e~f,g");
    }

    @Test
    void stripsLeadingAndTrailingPunctuationButKeepsBody() {
        assertThat(QueryNormalizer.normalize("？？星巴克 Annual Leave 有几天？！"))
                .isEqualTo("星巴克 Annual Leave 有几天");
    }

    @Test
    void collapsesWhitespaceAndHandlesBlankPunctuationOnlyAndNull() {
        assertThat(QueryNormalizer.normalize("a   b\tc\nd")).isEqualTo("a b c d");
        assertThat(QueryNormalizer.normalize(null)).isEmpty();
        assertThat(QueryNormalizer.normalize("   ")).isEmpty();
        assertThat(QueryNormalizer.normalize("？？？！")).isEmpty();
    }
}
