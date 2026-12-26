package uct8086.ai.core.context;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class TokenEstimatorTest {

    @Test
    void nullAndEmptyAreZero() {
        assertThat(TokenEstimator.estimate(null)).isZero();
        assertThat(TokenEstimator.estimate("")).isZero();
        assertThat(TokenEstimator.estimateMessages(null)).isZero();
        assertThat(TokenEstimator.estimateMessages(List.of())).isZero();
    }

    @Test
    void asciiUsesFourCharsPerToken() {
        assertThat(TokenEstimator.estimate("hello")).isEqualTo(2);       // ceil(5/4)
        assertThat(TokenEstimator.estimate("hello world")).isEqualTo(3); // ceil(11/4)
        assertThat(TokenEstimator.estimate("abcd")).isEqualTo(1);
    }

    @Test
    void cjkUsesOnePointFiveCharsPerToken() {
        assertThat(TokenEstimator.estimate("你好")).isEqualTo(2);       // ceil(2/1.5)
        assertThat(TokenEstimator.estimate("年假天数")).isEqualTo(3);   // ceil(4/1.5)
        assertThat(TokenEstimator.estimate("你好world")).isEqualTo(2 + 2);
    }

    @Test
    void mixedChineseNumberUnitIsDeterministic() {
        // 3 CJK chars (年假天) -> 2 tokens; 4 ASCII chars (12.5) -> 1 token.
        assertThat(TokenEstimator.estimate("年假12.5天")).isEqualTo(3);
        assertThat(TokenEstimator.estimate("年假12.5天"))
                .isEqualTo(TokenEstimator.estimate("年假12.5天"));
    }

    @Test
    void messageEstimateIncludesRoleOverhead() {
        int contentOnly = TokenEstimator.estimate("hello");
        int message = TokenEstimator.estimateMessage("user", "hello");
        assertThat(message)
                .isEqualTo(contentOnly + TokenEstimator.MESSAGE_OVERHEAD_TOKENS
                        + TokenEstimator.estimate("user"));
        assertThat(TokenEstimator.estimateMessages(List.of("hello", "world")))
                .isEqualTo(2 * TokenEstimator.MESSAGE_OVERHEAD_TOKENS
                        + TokenEstimator.estimate("hello")
                        + TokenEstimator.estimate("world"));
    }

    @Test
    void monotonicAndFullWidthCountsAsCjk() {
        assertThat(TokenEstimator.estimate("年假12.5天，2027年1月18号前有效"))
                .isGreaterThan(TokenEstimator.estimate("年假"));
        assertThat(TokenEstimator.isCjkLike('，')).isTrue();
        assertThat(TokenEstimator.isCjkLike('a')).isFalse();
    }
}
