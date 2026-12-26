package uct8086.ai.core.context;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ContextRedactorTest {

    @Test
    void redactsPiiAndSecretsWithoutTouchingBusinessNumbers() {
        String raw = "邮箱 alice@example.com 手机 13800138000 身份证 110105199003071234 "
                + "银行卡 6222021234567890123 密码 password=abc123456 "
                + "Authorization: Bearer xyz.token.value api_key=sk-1234567890abcdef "
                + "微信 wx_abc123 QQ号: 12345678。"
                + "业务：年假12.5天，2027年1月18号前有效，餐补80元，比例50%。";

        ContextRedactor.RedactionResult result = ContextRedactor.redact(raw);

        assertThat(result.changed()).isTrue();
        assertThat(result.total()).isGreaterThanOrEqualTo(8);
        assertThat(result.redactedText())
                .doesNotContain("alice@example.com")
                .doesNotContain("13800138000")
                .doesNotContain("110105199003071234")
                .doesNotContain("6222021234567890123")
                .doesNotContain("abc123456")
                .doesNotContain("sk-1234567890abcdef")
                .doesNotContain("wx_abc123")
                .doesNotContain("12345678");
        assertThat(result.redactedText())
                .contains("[EMAIL]")
                .contains("[PHONE]")
                .contains("[ID_CARD]")
                .contains("[BANK_CARD]")
                .contains("[SECRET]")
                .contains("[WECHAT]")
                .contains("[QQ]")
                // business facts/numbers must survive
                .contains("年假12.5天")
                .contains("2027年1月18号")
                .contains("餐补80元")
                .contains("50%");
    }

    @Test
    void redactionIsIdempotentAndNullSafe() {
        ContextRedactor.RedactionResult first =
                ContextRedactor.redact("联系 bob@example.com，token=secret123");
        ContextRedactor.RedactionResult second = ContextRedactor.redact(first.redactedText());
        assertThat(second.total()).isZero();
        assertThat(second.changed()).isFalse();
        assertThat(second.redactedText()).isEqualTo(first.redactedText());

        ContextRedactor.RedactionResult empty = ContextRedactor.redact(null);
        assertThat(empty.redactedText()).isEmpty();
        assertThat(empty.total()).isZero();
        assertThat(ContextRedactor.redactNullable(null)).isNull();
    }

    @Test
    void ordinaryDatesAndIdsDoNotTriggerBankCardOrPhone() {
        String text = "日期 2027-01-18，版本 v2.3.1，消息 #123，年假 12.5 天。";
        ContextRedactor.RedactionResult result = ContextRedactor.redact(text);
        assertThat(result.redactedText()).isEqualTo(text);
        assertThat(result.total()).isZero();
    }
}
