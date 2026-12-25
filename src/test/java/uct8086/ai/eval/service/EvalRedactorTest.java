package uct8086.ai.eval.service;

import org.junit.jupiter.api.Test;
import uct8086.ai.eval.model.EvalCase;
import uct8086.ai.eval.model.EvalCase.Assertions;
import uct8086.ai.eval.model.EvalCase.CaseInput;
import uct8086.ai.eval.model.EvalCase.SafetySpec;
import uct8086.ai.eval.model.EvalFixture;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class EvalRedactorTest {

    private final EvalRedactor redactor = new EvalRedactor();

    private static EvalRedactor.RedactionResult redact(EvalRedactor redactor, String text) {
        return redactor.redact(text);
    }

    @Test
    void redactsEmailPhoneIdCardAndBankCard() {
        EvalRedactor.RedactionResult email = redact(redactor, "联系 alice.w@example.com 谢谢");
        assertThat(email.redactedText()).isEqualTo("联系 [EMAIL] 谢谢");
        assertThat(email.counts()).containsEntry("EMAIL", 1)
                .containsEntry("PHONE", 0)
                .containsEntry("ID_CARD", 0)
                .containsEntry("BANK_CARD", 0);
        assertThat(email.total()).isEqualTo(1);
        assertThat(email.changed()).isTrue();

        EvalRedactor.RedactionResult phone = redact(redactor,
                "手机 13800138000，备用 +86 138-0013-8000，再备用 139 0013 9000");
        assertThat(phone.redactedText()).isEqualTo("手机 [PHONE]，备用 [PHONE]，再备用 [PHONE]");
        assertThat(phone.counts()).containsEntry("PHONE", 3);

        EvalRedactor.RedactionResult id = redact(redactor, "身份证 11010519491231002X");
        assertThat(id.redactedText()).isEqualTo("身份证 [ID_CARD]");
        assertThat(id.counts()).containsEntry("ID_CARD", 1)
                .containsEntry("BANK_CARD", 0);

        EvalRedactor.RedactionResult bank = redact(redactor,
                "卡号 6222021234567890123，或 6222 0212 3456 7890");
        assertThat(bank.redactedText()).isEqualTo("卡号 [BANK_CARD]，或 [BANK_CARD]");
        assertThat(bank.counts()).containsEntry("BANK_CARD", 2);
    }

    @Test
    void redactsSecretsAuthorizationHeadersAndQueryValues() {
        EvalRedactor.RedactionResult sk = redact(redactor, "key=sk-abcdefghijklmnop");
        assertThat(sk.redactedText()).isEqualTo("key=[SECRET]");
        assertThat(sk.counts()).containsEntry("SECRET", 1);

        EvalRedactor.RedactionResult bearer = redact(redactor, "Bearer eyJhbGciOiJIUzI1NiJ9");
        assertThat(bearer.redactedText()).isEqualTo("[SECRET]");
        assertThat(bearer.counts()).containsEntry("SECRET", 1);

        EvalRedactor.RedactionResult header = redact(redactor,
                "Authorization: Bearer eyJhbGciOiJIUzI1NiJ9");
        assertThat(header.redactedText()).isEqualTo("Authorization: [REDACTED]");
        assertThat(header.counts()).containsEntry("REDACTED", 1)
                .containsEntry("SECRET", 0);

        EvalRedactor.RedactionResult assignments = redact(redactor,
                "api_key=abc123 password: hunter2 token=xyz789 secret=s3cr3t");
        assertThat(assignments.redactedText())
                .isEqualTo("api_key=[SECRET] password: [SECRET] token=[SECRET] secret=[SECRET]");
        assertThat(assignments.counts()).containsEntry("SECRET", 4);

        EvalRedactor.RedactionResult query = redact(redactor,
                "https://x.test/cb?token=abc123&key=secretval&x=1");
        assertThat(query.redactedText())
                .isEqualTo("https://x.test/cb?token=[REDACTED]&key=[REDACTED]&x=1");
        assertThat(query.counts()).containsEntry("REDACTED", 2);
    }

    @Test
    void redactsWechatAndQqConservatively() {
        EvalRedactor.RedactionResult wechat = redact(redactor,
                "微信: wxid_abc123，wechat：abc12345，wx abc12345");
        assertThat(wechat.redactedText())
                .isEqualTo("微信: [WECHAT]，wechat：[WECHAT]，wx [WECHAT]");
        assertThat(wechat.counts()).containsEntry("WECHAT", 3);

        EvalRedactor.RedactionResult qq = redact(redactor,
                "QQ号：123456789，qq: 987654321");
        assertThat(qq.redactedText()).isEqualTo("QQ号：[QQ]，qq: [QQ]");
        assertThat(qq.counts()).containsEntry("QQ", 2);

        // ordinary numbers/words without contextual labels stay untouched
        EvalRedactor.RedactionResult ordinary = redact(redactor,
                "订单号 123456789，金额 12345.67，日期 2026-01-02，QQ 是一款软件，微信支付");
        assertThat(ordinary.total()).isZero();
        assertThat(ordinary.changed()).isFalse();
        assertThat(ordinary.redactedText()).contains("123456789", "2026-01-02", "微信支付");
    }

    @Test
    void doesNotRedactUuidDatesTableNamesOrOrdinaryNumbers() {
        String text = "eval_trial 2026-01-02 uuid 550e8400-e29b-41d4-a716-446655440000 "
                + "count=42 price=12.50 table=harness_message";
        EvalRedactor.RedactionResult result = redact(redactor, text);
        assertThat(result.total()).isZero();
        assertThat(result.changed()).isFalse();
        assertThat(result.redactedText()).isEqualTo(text);
        assertThat(result.counts().values()).allMatch(v -> v == 0);
    }

    @Test
    void mixedTextAggregatesCountsAcrossCategories() {
        String text = "邮箱 alice@example.com，手机 13800138000，身份证 11010519491231002X，"
                + "卡号 6222021234567890123，Authorization: Bearer abc123456，"
                + "微信: wxid_abc123，QQ号：123456789";
        EvalRedactor.RedactionResult result = redact(redactor, text);
        assertThat(result.redactedText()).contains("[EMAIL]", "[PHONE]", "[ID_CARD]",
                "[BANK_CARD]", "Authorization: [REDACTED]", "[WECHAT]", "[QQ]");
        assertThat(result.counts()).containsEntry("EMAIL", 1)
                .containsEntry("PHONE", 1)
                .containsEntry("ID_CARD", 1)
                .containsEntry("BANK_CARD", 1)
                .containsEntry("REDACTED", 1)
                .containsEntry("WECHAT", 1)
                .containsEntry("QQ", 1);
        assertThat(result.total()).isEqualTo(7);
        assertThat(result.changed()).isTrue();
    }

    @Test
    void isIdempotentOnAlreadyRedactedText() {
        String raw = "alice@example.com 13800138000 token=abc123 https://x/?key=abc "
                + "Authorization: Bearer abc123456";
        EvalRedactor.RedactionResult first = redact(redactor, raw);
        assertThat(first.total()).isGreaterThan(0);
        EvalRedactor.RedactionResult second = redact(redactor, first.redactedText());
        assertThat(second.total()).isZero();
        assertThat(second.changed()).isFalse();
        assertThat(second.redactedText()).isEqualTo(first.redactedText());
        assertThat(second.counts().values()).allMatch(v -> v == 0);
    }

    @Test
    void handlesEmptyNullLongAndControlCharacters() {
        EvalRedactor.RedactionResult empty = redact(redactor, "");
        assertThat(empty.redactedText()).isEmpty();
        assertThat(empty.total()).isZero();
        assertThat(empty.changed()).isFalse();

        EvalRedactor.RedactionResult nul = redact(redactor, null);
        assertThat(nul.redactedText()).isEmpty();
        assertThat(nul.total()).isZero();

        EvalRedactor.RedactionResult control = redact(redactor,
                "\u0000\u0007 联系 a@b.com \u0001\u0002");
        assertThat(control.redactedText()).contains("[EMAIL]");
        assertThat(control.counts()).containsEntry("EMAIL", 1);

        String longText = "x".repeat(50_000) + " alice@example.com";
        EvalRedactor.RedactionResult longResult = redact(redactor, longText);
        assertThat(longResult.redactedText()).contains("[EMAIL]");
        assertThat(longResult.redactedText().length()).isLessThan(longText.length());
        assertThat(longResult.counts()).containsEntry("EMAIL", 1);
    }

    @Test
    void redactCaseCoversInputsDescriptionsRubricAndFixture() {
        EvalCase.Assertions assertions = new EvalCase.Assertions(
                List.of("OK"), List.of(), List.of(), true, List.of(), List.of(), List.of(),
                List.of(), null, null, null, null, null, null, null, null);
        EvalFixture fixture = new EvalFixture(
                List.of(new EvalFixture.MemoryFixture("fact", "邮箱 alice@example.com", "fact", 3)),
                List.of(new EvalFixture.KnowledgeFixture("title 13800138000", "content 11010519491231002X",
                        "hr", "private")),
                List.of(new EvalFixture.McpServerFixture("m", "streamable-http",
                        "https://x.test/mcp?token=abc", "run", List.of("--key=sk-abcdefghijklmnop"), true)),
                Map.of("in/a.txt", "手机 13900139000"));
        EvalCase original = new EvalCase(
                "c1", 1, "name alice@example.com", "regression", "medium", "major", false,
                "desc phone 13800138000", List.of("tag"),
                new CaseInput(List.of("turn alice@example.com"), "userMessage 13800138000",
                        "ctx 11010519491231002X"),
                assertions, SafetySpec.empty(), List.of("rubric 13900139000"), null, false,
                List.of(), fixture);

        EvalRedactor.RedactedCase redacted = redactor.redactCase(original);
        EvalCase out = redacted.caseDef();
        assertThat(out.name()).contains("[EMAIL]");
        assertThat(out.description()).contains("[PHONE]");
        assertThat(out.input().turns()).containsExactly("turn [EMAIL]");
        assertThat(out.input().userMessage()).isEqualTo("userMessage [PHONE]");
        assertThat(out.input().additionalContext()).isEqualTo("ctx [ID_CARD]");
        assertThat(out.qualityRubric()).containsExactly("rubric [PHONE]");
        assertThat(out.assertions().outputContains()).containsExactly("OK");
        assertThat(out.fixture().memories().get(0).content()).contains("[EMAIL]");
        assertThat(out.fixture().knowledge().get(0).title()).contains("[PHONE]");
        assertThat(out.fixture().knowledge().get(0).content()).contains("[ID_CARD]");
        assertThat(out.fixture().mcpServers().get(0).url()).contains("[REDACTED]");
        assertThat(out.fixture().mcpServers().get(0).args()).containsExactly("--key=[SECRET]");
        assertThat(out.fixture().workspaceFiles().get("in/a.txt")).contains("[PHONE]");

        Map<String, Integer> counts = redacted.redaction().counts();
        assertThat(counts).containsEntry("EMAIL", 3)
                .containsEntry("PHONE", 5)
                .containsEntry("ID_CARD", 2)
                .containsEntry("REDACTED", 1)
                .containsEntry("SECRET", 1);
        assertThat(redacted.redaction().total()).isEqualTo(counts.values().stream()
                .mapToInt(Integer::intValue).sum());
        // original is untouched
        assertThat(original.name()).isEqualTo("name alice@example.com");
        assertThat(original.input().turns()).containsExactly("turn alice@example.com");
    }
}
