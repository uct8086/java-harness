package uct8086.ai.core.conversation.understanding;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import uct8086.ai.core.config.HarnessProperties;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies strict validation of the structured LLM understanding JSON: required
 * fields, length limits, slot name/value rules, reserved authorization slots,
 * confidence bounds and pendingClarify shape.
 */
class UnderstandingValidatorTest {

    private final ObjectMapper mapper = JsonMapper.builder().findAndAddModules().build();
    private UnderstandingValidator validator;

    @BeforeEach
    void setUp() {
        validator = new UnderstandingValidator(new HarnessProperties());
    }

    private UnderstandingValidator.ValidationOutcome validate(String json) throws Exception {
        JsonNode root = mapper.readTree(json);
        return validator.validate(root);
    }

    @Test
    void acceptsValidPayloadAndConvertsScalarSlotValues() throws Exception {
        UnderstandingValidator.ValidationOutcome outcome = validate("""
                {
                  "resolvedQuery": " 星巴克爱心假有几天？ ",
                  "topic": " leave ",
                  "intent": " query_days ",
                  "slots": {"subject": "星巴克", "asked": "爱心假", "days": 3, "probation": false},
                  "pendingClarify": null,
                  "confidence": 0.93
                }
                """);

        assertThat(outcome.valid()).isTrue();
        LlmUnderstanding u = outcome.understanding();
        assertThat(u.resolvedQuery()).isEqualTo("星巴克爱心假有几天？");
        assertThat(u.topic()).isEqualTo("leave");
        assertThat(u.intent()).isEqualTo("query_days");
        assertThat(u.confidence()).isEqualTo(0.93);
        assertThat(u.pendingClarify()).isNull();
        assertThat(u.slots())
                .containsEntry("subject", "星巴克")
                .containsEntry("asked", "爱心假")
                .containsEntry("days", "3")
                .containsEntry("probation", "false");
    }

    @Test
    void rejectsMissingEmptyOrTooLongResolvedQuery() throws Exception {
        assertThat(validate("{\"topic\":\"leave\",\"confidence\":0.9}").reason())
                .isEqualTo("missing_resolved_query");
        assertThat(validate("{\"resolvedQuery\":\"   \",\"confidence\":0.9}").reason())
                .isEqualTo("empty_resolved_query");
        assertThat(validate("{\"resolvedQuery\":\"问\",\"confidence\":0.9}").valid()).isTrue();
        String tooLong = "问".repeat(UnderstandingValidator.MAX_RESOLVED_CHARS + 1);
        assertThat(validate("{\"resolvedQuery\":\"" + tooLong + "\",\"confidence\":0.9}").reason())
                .isEqualTo("resolved_query_too_long");
    }

    @Test
    void rejectsOversizedTopicOrIntent() throws Exception {
        String longLabel = "x".repeat(65);
        assertThat(validate("{\"resolvedQuery\":\"q\",\"topic\":\"" + longLabel
                + "\",\"confidence\":0.9}").reason()).isEqualTo("invalid_topic");
        assertThat(validate("{\"resolvedQuery\":\"q\",\"intent\":\"" + longLabel
                + "\",\"confidence\":0.9}").reason()).isEqualTo("invalid_intent");
    }

    @Test
    void dropsInvalidSlotNamesOversizedValuesAndNonScalarValues() throws Exception {
        String tooLongValue = "v".repeat(UnderstandingValidator.MAX_SLOT_VALUE_CHARS + 1);
        UnderstandingValidator.ValidationOutcome outcome = validate("""
                {
                  "resolvedQuery": "q",
                  "confidence": 0.8,
                  "slots": {
                    "good_key": "v",
                    "1bad": "x",
                    "bad-key": "x",
                    "a__too_long_name__that_exceeds_32_chars__": "x",
                    "toolongvalue": "%s",
                    "emptyvalue": "   ",
                    "nested": {"a": "b"},
                    "array": ["x"],
                    "nullval": null,
                    "num": 42,
                    "flag": true
                  }
                }
                """.formatted(tooLongValue));

        assertThat(outcome.valid()).isTrue();
        assertThat(outcome.understanding().slots())
                .containsOnlyKeys("good_key", "num", "flag")
                .containsEntry("good_key", "v")
                .containsEntry("num", "42")
                .containsEntry("flag", "true");
    }

    @Test
    void dropsReservedAuthorizationAndIdentitySlots() throws Exception {
        UnderstandingValidator.ValidationOutcome outcome = validate("""
                {
                  "resolvedQuery": "q",
                  "confidence": 0.9,
                  "slots": {
                    "subject": "星巴克",
                    "userId": "7",
                    "user_id": "7",
                    "role": "ADMIN",
                    "permissions": "all",
                    "tenant": "t1",
                    "employee_id": "e1",
                    "isAdmin": "true",
                    "token": "abc",
                    "apiKey": "k",
                    "authorization": "Bearer x",
                    "auth_token": "y",
                    "password": "p"
                  }
                }
                """);

        assertThat(outcome.valid()).isTrue();
        assertThat(outcome.understanding().slots()).containsOnlyKeys("subject");
        assertThat(UnderstandingValidator.isForbiddenSlot("api_key")).isTrue();
        assertThat(UnderstandingValidator.isForbiddenSlot("authorization_header")).isTrue();
    }

    @Test
    void capsSlotCountAtTwentyFour() throws Exception {
        Map<String, String> slots = new LinkedHashMap<>();
        for (int i = 0; i < 30; i++) {
            slots.put("s" + i, "v" + i);
        }
        String json = mapper.writeValueAsString(Map.of(
                "resolvedQuery", "q",
                "confidence", 0.9,
                "slots", slots));

        UnderstandingValidator.ValidationOutcome outcome = validate(json);

        assertThat(outcome.valid()).isTrue();
        assertThat(outcome.understanding().slots()).hasSize(UnderstandingValidator.MAX_SLOTS);
        assertThat(outcome.understanding().slots()).containsEntry("s0", "v0")
                .containsEntry("s23", "v23");
    }

    @Test
    void rejectsMissingNonNumericOrOutOfRangeConfidence() throws Exception {
        assertThat(validate("{\"resolvedQuery\":\"q\"}").reason())
                .isEqualTo("invalid_confidence");
        assertThat(validate("{\"resolvedQuery\":\"q\",\"confidence\":\"0.9\"}").reason())
                .isEqualTo("invalid_confidence");
        assertThat(validate("{\"resolvedQuery\":\"q\",\"confidence\":-0.1}").reason())
                .isEqualTo("invalid_confidence");
        assertThat(validate("{\"resolvedQuery\":\"q\",\"confidence\":1.2}").reason())
                .isEqualTo("invalid_confidence");
        assertThat(validate("{\"resolvedQuery\":\"q\",\"confidence\":0}").valid()).isTrue();
        assertThat(validate("{\"resolvedQuery\":\"q\",\"confidence\":1}").valid()).isTrue();
    }

    @Test
    void validatesPendingClarifyShapeAndLengths() throws Exception {
        assertThat(validate("""
                {"resolvedQuery":"q","confidence":0.9,
                 "pendingClarify":{"question":"你指的是什么？","reason":"missing_reference"}}
                """).understanding().pendingClarify())
                .isEqualTo(new LlmUnderstanding.PendingClarifyPatch("你指的是什么？", "missing_reference"));

        assertThat(validate("""
                {"resolvedQuery":"q","confidence":0.9,"pendingClarify":{"question":"你指的是什么？"}}
                """).understanding().pendingClarify().reason())
                .isEqualTo(UnderstandingValidator.DEFAULT_CLARIFY_REASON);

        assertThat(validate("{\"resolvedQuery\":\"q\",\"confidence\":0.9,\"pendingClarify\":null}")
                .understanding().pendingClarify()).isNull();

        String longQuestion = "问".repeat(201);
        String longReason = "r".repeat(65);
        assertThat(validate("{\"resolvedQuery\":\"q\",\"confidence\":0.9,\"pendingClarify\":\"它呢\"}")
                .reason()).isEqualTo("invalid_pending_clarify");
        assertThat(validate("{\"resolvedQuery\":\"q\",\"confidence\":0.9,"
                + "\"pendingClarify\":{\"question\":\"" + longQuestion + "\",\"reason\":\"r\"}}")
                .reason()).isEqualTo("invalid_pending_clarify");
        assertThat(validate("{\"resolvedQuery\":\"q\",\"confidence\":0.9,"
                + "\"pendingClarify\":{\"question\":\"q\",\"reason\":\"" + longReason + "\"}}")
                .reason()).isEqualTo("invalid_pending_clarify");
        assertThat(validate("{\"resolvedQuery\":\"q\",\"confidence\":0.9,"
                + "\"pendingClarify\":{\"question\":\"   \",\"reason\":\"r\"}}")
                .reason()).isEqualTo("invalid_pending_clarify");
        assertThat(validate("{\"resolvedQuery\":\"q\",\"confidence\":0.9,"
                + "\"pendingClarify\":{\"question\":123,\"reason\":\"r\"}}")
                .reason()).isEqualTo("invalid_pending_clarify");
    }

    @Test
    void rejectsNonObjectRootOrInvalidSlotsContainer() throws Exception {
        assertThat(validator.validate(mapper.readTree("[]")).valid()).isFalse();
        assertThat(validate("{\"resolvedQuery\":\"q\",\"confidence\":0.9,\"slots\":[]}").reason())
                .isEqualTo("invalid_slots");
    }
}
