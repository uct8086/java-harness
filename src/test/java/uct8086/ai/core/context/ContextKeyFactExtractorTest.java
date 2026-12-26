package uct8086.ai.core.context;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ContextKeyFactExtractorTest {

    @Test
    void extractsNumbersDatesPermissionsIdsPathsAndDeduplicates() {
        String text = "规则：年假12.5天，2027年1月18号前有效；婚假需提前3天申请；"
                + "审批权限仅限部门经理，禁止代打卡。订单号 ORD-2024-001，"
                + "详情见 src/app/config.yaml，消息 #12。";
        List<ContextKeyFact> facts = ContextKeyFactExtractor.extract(
                List.of(text), List.of(), null, List.of(), 40);

        assertThat(facts).extracting(ContextKeyFact::type)
                .contains(ContextKeyFactExtractor.DATE,
                        ContextKeyFactExtractor.NUMBER,
                        ContextKeyFactExtractor.PERMISSION,
                        ContextKeyFactExtractor.ID,
                        ContextKeyFactExtractor.PATH);
        assertThat(facts).extracting(ContextKeyFact::value)
                .anyMatch(v -> v.contains("12.5天"))
                .anyMatch(v -> v.contains("3天"))
                .anyMatch(v -> v.contains("2027年1月18号"))
                .anyMatch(v -> v.contains("部门经理"))
                .anyMatch(v -> v.contains("ORD-2024-001"))
                .anyMatch(v -> v.contains("src/app/config.yaml"));
        ContextKeyFact date = facts.stream()
                .filter(f -> f.type().equals(ContextKeyFactExtractor.DATE)
                        && f.value().contains("2027"))
                .findFirst().orElseThrow();
        assertThat(date.canonical()).isEqualTo("2027-01-18");
    }

    @Test
    void validatesCanonicalDateFormatEquivalenceAndWhitespace() {
        List<ContextKeyFact> expected = ContextKeyFactExtractor.extract(
                List.of("年假12.5天，有效期至2027年1月18号。审批权限仅限部门经理。"),
                List.of(), null, List.of(), 40);

        ContextKeyFactExtractor.ValidationResult ok = ContextKeyFactExtractor.validate(
                expected,
                "Goal: 年假\nPinned critical facts:\n- 12.5 天\n- 2027-01-18\n- 部门经理\n"
                        + "Permissions:\n- 审批权限仅限部门经理",
                "{}", List.of("12.5 天", "2027-01-18", "部门经理"), 1.0);
        assertThat(ok.passed()).isTrue();
        assertThat(ok.retentionRate()).isEqualTo(1.0);
        assertThat(ok.missing()).isEmpty();
    }

    @Test
    void missingCriticalFactFailsEvenWhenRatioAllowsOtherMisses() {
        List<ContextKeyFact> expected = ContextKeyFactExtractor.extract(
                List.of("年假12.5天，订单号 ORD-2024-001。"), List.of(), null, List.of(), 40);
        assertThat(expected).hasSizeGreaterThanOrEqualTo(2);
        // Summary retains only the non-critical ID (missing NUMBER => critical failure).
        ContextKeyFactExtractor.ValidationResult result = ContextKeyFactExtractor.validate(
                expected, "订单号 ORD-2024-001", "{}", List.of("ORD-2024-001"), 0.5);
        assertThat(result.passed()).isFalse();
        assertThat(result.missing()).anyMatch(ContextKeyFact::critical);
    }

    @Test
    void ratioAllowsMissingNonCriticalWhenNoCriticalMissing() {
        List<ContextKeyFact> expected = ContextKeyFactExtractor.extract(
                List.of("年假12.5天，订单号 ORD-2024-001。"), List.of(), null, List.of(), 40);
        ContextKeyFactExtractor.ValidationResult result = ContextKeyFactExtractor.validate(
                expected, "年假12.5天", "{}", List.of("12.5天"), 0.5);
        assertThat(result.passed()).isTrue();
        assertThat(result.missing()).isNotEmpty();
    }

    @Test
    void slotsAndPreviousPinnedFactsAreIncludedRespectingCap() {
        List<ContextKeyFact> facts = ContextKeyFactExtractor.extract(
                List.of("用户偏好中文回答，年假12.5天。"),
                List.of("旧关键事实：2026年12月31日前执行"),
                "上一轮摘要提到：报销口径80元，权限仅限财务经理。",
                List.of("星巴克"),
                6);

        assertThat(facts).hasSizeLessThanOrEqualTo(6);
        assertThat(facts).anyMatch(f -> f.type().equals(ContextKeyFactExtractor.SLOT)
                && f.value().equals("星巴克"));
        assertThat(facts).anyMatch(f -> f.value().contains("2026年12月31日"));
        assertThat(facts).anyMatch(f -> f.value().contains("80元"));
        assertThat(facts).anyMatch(f -> f.value().contains("财务经理"));
    }

    @Test
    void plainProseWithoutFactsYieldsNothing() {
        assertThat(ContextKeyFactExtractor.extract(
                List.of("今天天气不错，我们继续聊聊吧。"), List.of(), null, List.of(), 40))
                .isEmpty();
    }
}
