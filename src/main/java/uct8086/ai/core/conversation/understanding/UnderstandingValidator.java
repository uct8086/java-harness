package uct8086.ai.core.conversation.understanding;

import com.fasterxml.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import uct8086.ai.core.config.HarnessProperties;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Strict validator for the structured LLM understanding JSON.
 *
 * <p>All model output is treated as untrusted data: top-level schema violations
 * (missing/oversized resolvedQuery, oversized topic/intent, invalid slots container,
 * out-of-range confidence, malformed pendingClarify) return {@link ValidationOutcome#invalid}
 * so the service can fail open (PASSTHROUGH). Individual malformed slots, slots with
 * invalid names and reserved authorization/identity slots are dropped instead of being
 * applied; numeric/boolean slot values are converted to strings.
 */
@Component
public class UnderstandingValidator {

    private static final Logger log = LoggerFactory.getLogger(UnderstandingValidator.class);

    public static final int MAX_RESOLVED_CHARS = 512;
    public static final int MAX_TOPIC_CHARS = 64;
    public static final int MAX_INTENT_CHARS = 64;
    public static final int MAX_SLOTS = 24;
    public static final int MAX_SLOT_VALUE_CHARS = 200;
    public static final int MAX_PENDING_QUESTION_CHARS = 200;
    public static final int MAX_PENDING_REASON_CHARS = 64;
    public static final String DEFAULT_CLARIFY_REASON = "missing_context";

    static final Pattern SLOT_NAME_PATTERN = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,31}");

    /** Reserved authorization/identity/permission slot names (normalized: lowercase, no separators). */
    private static final Set<String> FORBIDDEN_SLOT_NAMES = Set.of(
            "userid", "role", "roles", "permission", "permissions", "tenant", "tenantid",
            "employeeid", "isadmin", "admin", "authority", "authorities", "token",
            "accesstoken", "refreshtoken", "apikey", "authorization", "auth", "password",
            "credential", "credentials", "secret", "privilege", "privileges", "sessionid",
            "accountid", "orgid", "userrole", "adminrole", "user", "username",
            "identity", "useridentity");

    private static final List<String> FORBIDDEN_SLOT_TOKENS = List.of(
            "userid", "role", "permission", "tenant", "employeeid", "isadmin", "token",
            "apikey", "authorization", "password", "authority", "privilege", "admin",
            "secret", "credential");

    private final HarnessProperties properties;

    public UnderstandingValidator(HarnessProperties properties) {
        this.properties = properties;
    }

    /** Validate using {@code uct8086.ai.conversation.max-resolved-chars} (default 512). */
    public ValidationOutcome validate(JsonNode root) {
        int configured = properties != null && properties.getConversation() != null
                ? properties.getConversation().getMaxResolvedChars() : MAX_RESOLVED_CHARS;
        return validate(root, configured > 0 ? configured : MAX_RESOLVED_CHARS);
    }

    public ValidationOutcome validate(JsonNode root, int maxResolvedChars) {
        try {
            return parse(root, maxResolvedChars > 0 ? maxResolvedChars : MAX_RESOLVED_CHARS);
        } catch (InvalidUnderstanding e) {
            return ValidationOutcome.invalid(e.reason);
        }
    }

    private ValidationOutcome parse(JsonNode root, int maxResolvedChars) throws InvalidUnderstanding {
        if (root == null || !root.isObject()) {
            throw new InvalidUnderstanding("invalid_json");
        }
        JsonNode resolvedNode = root.get("resolvedQuery");
        if (resolvedNode == null || !resolvedNode.isTextual()) {
            throw new InvalidUnderstanding("missing_resolved_query");
        }
        String resolvedQuery = resolvedNode.asText().trim();
        if (resolvedQuery.isEmpty()) {
            throw new InvalidUnderstanding("empty_resolved_query");
        }
        if (resolvedQuery.length() > maxResolvedChars) {
            throw new InvalidUnderstanding("resolved_query_too_long");
        }

        JsonNode confidenceNode = root.get("confidence");
        if (confidenceNode == null || !confidenceNode.isNumber()) {
            throw new InvalidUnderstanding("invalid_confidence");
        }
        double confidence = confidenceNode.asDouble();
        if (Double.isNaN(confidence) || Double.isInfinite(confidence)
                || confidence < 0.0 || confidence > 1.0) {
            throw new InvalidUnderstanding("invalid_confidence");
        }

        String topic = readOptionalLabel(root.get("topic"), MAX_TOPIC_CHARS, "invalid_topic");
        String intent = readOptionalLabel(root.get("intent"), MAX_INTENT_CHARS, "invalid_intent");
        Map<String, String> slots = parseSlots(root.get("slots"));
        LlmUnderstanding.PendingClarifyPatch pending = parsePendingClarify(root.get("pendingClarify"));

        return ValidationOutcome.valid(new LlmUnderstanding(
                resolvedQuery, topic, intent, slots, pending, confidence));
    }

    private static String readOptionalLabel(JsonNode node, int maxChars, String errorReason)
            throws InvalidUnderstanding {
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isTextual()) {
            throw new InvalidUnderstanding(errorReason);
        }
        String value = node.asText().trim();
        if (value.isEmpty()) {
            return null;
        }
        if (value.length() > maxChars) {
            throw new InvalidUnderstanding(errorReason);
        }
        return value;
    }

    private static Map<String, String> parseSlots(JsonNode slotsNode) throws InvalidUnderstanding {
        Map<String, String> slots = new LinkedHashMap<>();
        if (slotsNode == null || slotsNode.isNull()) {
            return slots;
        }
        if (!slotsNode.isObject()) {
            throw new InvalidUnderstanding("invalid_slots");
        }
        Iterator<Map.Entry<String, JsonNode>> fields = slotsNode.fields();
        while (fields.hasNext() && slots.size() < MAX_SLOTS) {
            Map.Entry<String, JsonNode> entry = fields.next();
            String name = entry.getKey();
            if (name == null || !SLOT_NAME_PATTERN.matcher(name).matches()) {
                log.debug("[CONVERSATION-VALIDATE] dropping slot with invalid name '{}'", name);
                continue;
            }
            if (isForbiddenSlot(name)) {
                log.debug("[CONVERSATION-VALIDATE] dropping reserved/authorization slot '{}'", name);
                continue;
            }
            JsonNode valueNode = entry.getValue();
            if (valueNode == null || valueNode.isNull()) {
                continue;
            }
            if (!valueNode.isTextual() && !valueNode.isNumber() && !valueNode.isBoolean()) {
                continue;
            }
            String value = valueNode.asText().trim();
            if (value.isEmpty() || value.length() > MAX_SLOT_VALUE_CHARS) {
                log.debug("[CONVERSATION-VALIDATE] dropping slot '{}' with invalid value length", name);
                continue;
            }
            slots.put(name, value);
        }
        return slots;
    }

    private static LlmUnderstanding.PendingClarifyPatch parsePendingClarify(JsonNode node)
            throws InvalidUnderstanding {
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isObject()) {
            throw new InvalidUnderstanding("invalid_pending_clarify");
        }
        JsonNode questionNode = node.get("question");
        if (questionNode == null || !questionNode.isTextual()) {
            throw new InvalidUnderstanding("invalid_pending_clarify");
        }
        String question = questionNode.asText().trim();
        if (question.isEmpty() || question.length() > MAX_PENDING_QUESTION_CHARS) {
            throw new InvalidUnderstanding("invalid_pending_clarify");
        }
        String reason = DEFAULT_CLARIFY_REASON;
        JsonNode reasonNode = node.get("reason");
        if (reasonNode != null && !reasonNode.isNull()) {
            if (!reasonNode.isTextual()) {
                throw new InvalidUnderstanding("invalid_pending_clarify");
            }
            String candidate = reasonNode.asText().trim();
            if (!candidate.isEmpty()) {
                if (candidate.length() > MAX_PENDING_REASON_CHARS) {
                    throw new InvalidUnderstanding("invalid_pending_clarify");
                }
                reason = candidate;
            }
        }
        return new LlmUnderstanding.PendingClarifyPatch(question, reason);
    }

    /** Whether a slot name is a reserved permission/identity/authorization key. */
    public static boolean isForbiddenSlot(String name) {
        if (name == null) {
            return true;
        }
        String normalized = name.toLowerCase(Locale.ROOT).replace("_", "").replace("-", "");
        if (FORBIDDEN_SLOT_NAMES.contains(normalized)) {
            return true;
        }
        for (String token : FORBIDDEN_SLOT_TOKENS) {
            if (normalized.contains(token)) {
                return true;
            }
        }
        return false;
    }

    /** Validation outcome: either a validated understanding or a machine-readable reason. */
    public record ValidationOutcome(boolean valid, LlmUnderstanding understanding, String reason) {

        public static ValidationOutcome valid(LlmUnderstanding understanding) {
            return new ValidationOutcome(true, understanding, null);
        }

        public static ValidationOutcome invalid(String reason) {
            return new ValidationOutcome(false, null,
                    reason == null || reason.isBlank() ? "invalid_understanding" : reason);
        }
    }

    private static final class InvalidUnderstanding extends Exception {
        private final String reason;

        private InvalidUnderstanding(String reason) {
            super(reason);
            this.reason = reason;
        }
    }
}
