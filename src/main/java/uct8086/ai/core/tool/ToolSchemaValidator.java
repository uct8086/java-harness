package uct8086.ai.core.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Lightweight JSON-Schema validator for tool input arguments (no extra dependency).
 *
 * <p>Supports the subset used by built-in tool schemas: {@code type}, {@code required},
 * {@code properties}, {@code additionalProperties}, {@code enum}, {@code minimum},
 * {@code maximum}, {@code minLength}, {@code maxLength}, {@code pattern},
 * {@code minItems}, {@code maxItems}, {@code items}, {@code anyOf}/{@code oneOf}.
 * Unknown schema keywords are ignored. A {@code null}/blank schema means permissive
 * (compatibility for MCP/custom tools without a declared schema).
 */
public final class ToolSchemaValidator {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** Validation outcome; {@code message} is safe to return to the model. */
    public record ValidationResult(boolean valid, String message) {
        public static ValidationResult ok() {
            return new ValidationResult(true, null);
        }

        public static ValidationResult fail(String message) {
            return new ValidationResult(false, message);
        }
    }

    /**
     * Validate {@code arguments} against a JSON schema string.
     */
    public ValidationResult validate(String schemaJson, Map<String, Object> arguments) {
        if (schemaJson == null || schemaJson.isBlank()) {
            return ValidationResult.ok();
        }
        JsonNode schema;
        try {
            schema = MAPPER.readTree(schemaJson);
        } catch (Exception e) {
            return ValidationResult.ok();
        }
        if (schema == null || schema.isNull() || !schema.isObject() || schema.isEmpty()) {
            return ValidationResult.ok();
        }
        Map<String, Object> args = arguments == null ? Map.of() : arguments;
        List<String> errors = new ArrayList<>();
        validateNode(schema, args, "$", errors);
        if (errors.isEmpty()) {
            return ValidationResult.ok();
        }
        return ValidationResult.fail(String.join("; ", errors));
    }

    private void validateNode(JsonNode schema, Object value, String path, List<String> errors) {
        if (schema == null || !schema.isObject() || errors.size() >= 8) {
            return;
        }
        JsonNode anyOf = schema.get("anyOf");
        if (anyOf == null) {
            anyOf = schema.get("oneOf");
        }
        if (anyOf != null && anyOf.isArray() && !anyOf.isEmpty()) {
            List<String> branchErrors = new ArrayList<>();
            boolean matched = false;
            for (JsonNode branch : anyOf) {
                List<String> branchResult = new ArrayList<>();
                validateNode(branch, value, path, branchResult);
                if (branchResult.isEmpty()) {
                    matched = true;
                    break;
                }
                branchErrors.add(String.join("; ", branchResult));
            }
            if (!matched) {
                errors.add("Arguments must satisfy one of the allowed forms ("
                        + String.join(" | ", branchErrors) + ")");
                return;
            }
        }

        JsonNode typeNode = schema.get("type");
        if (typeNode != null && typeNode.isTextual() && !matchesType(typeNode.asText(), value)) {
            errors.add(pathMessage(path) + " must be of type " + typeNode.asText());
            return;
        }

        JsonNode enumNode = schema.get("enum");
        if (enumNode != null && enumNode.isArray() && !enumNode.isEmpty()) {
            boolean matched = false;
            List<String> allowed = new ArrayList<>();
            for (JsonNode option : enumNode) {
                allowed.add(option.asText());
                if (enumMatches(option, value)) {
                    matched = true;
                }
            }
            if (!matched) {
                errors.add(pathMessage(path) + " must be one of " + allowed);
            }
        }

        if (value instanceof Map<?, ?> map) {
            validateObject(schema, map, path, errors);
        } else if (value instanceof CharSequence cs) {
            validateString(schema, cs.toString(), path, errors);
        } else if (value instanceof Number number) {
            validateNumber(schema, number, path, errors);
        } else if (value instanceof List<?> list) {
            validateArray(schema, list, path, errors);
        }
    }

    private void validateObject(JsonNode schema, Map<?, ?> map, String path, List<String> errors) {
        JsonNode required = schema.get("required");
        if (required != null && required.isArray()) {
            for (JsonNode req : required) {
                String key = req.asText();
                if (!map.containsKey(key)) {
                    errors.add("Missing required argument: " + childPath(path, key));
                }
            }
        }
        JsonNode properties = schema.get("properties");
        JsonNode additional = schema.get("additionalProperties");
        boolean allowAdditional = additional == null || !additional.isBoolean() || additional.asBoolean();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            String key = String.valueOf(entry.getKey());
            JsonNode propertySchema = properties != null && properties.isObject()
                    ? properties.get(key) : null;
            if (propertySchema == null) {
                if (!allowAdditional) {
                    errors.add("Unknown argument: " + childPath(path, key));
                }
                continue;
            }
            validateNode(propertySchema, entry.getValue(), childPath(path, key), errors);
        }
    }

    private void validateString(JsonNode schema, String value, String path, List<String> errors) {
        JsonNode minLength = schema.get("minLength");
        if (minLength != null && minLength.isNumber() && value.length() < minLength.asInt()) {
            errors.add(pathMessage(path) + " length must be >= " + minLength.asInt());
        }
        JsonNode maxLength = schema.get("maxLength");
        if (maxLength != null && maxLength.isNumber() && value.length() > maxLength.asInt()) {
            errors.add(pathMessage(path) + " length must be <= " + maxLength.asInt());
        }
        JsonNode pattern = schema.get("pattern");
        if (pattern != null && pattern.isTextual()) {
            try {
                if (!Pattern.compile(pattern.asText()).matcher(value).find()) {
                    errors.add(pathMessage(path) + " does not match the required pattern");
                }
            } catch (PatternSyntaxException ignored) {
                // Invalid schema pattern: do not reject user input because of it.
            }
        }
    }

    private void validateNumber(JsonNode schema, Number value, String path, List<String> errors) {
        double actual = value.doubleValue();
        JsonNode minimum = schema.get("minimum");
        if (minimum != null && minimum.isNumber() && actual < minimum.asDouble()) {
            errors.add(pathMessage(path) + " must be >= " + formatNumber(minimum));
        }
        JsonNode maximum = schema.get("maximum");
        if (maximum != null && maximum.isNumber() && actual > maximum.asDouble()) {
            errors.add(pathMessage(path) + " must be <= " + formatNumber(maximum));
        }
        JsonNode exclusiveMinimum = schema.get("exclusiveMinimum");
        if (exclusiveMinimum != null && exclusiveMinimum.isNumber()
                && actual <= exclusiveMinimum.asDouble()) {
            errors.add(pathMessage(path) + " must be > " + formatNumber(exclusiveMinimum));
        }
        JsonNode exclusiveMaximum = schema.get("exclusiveMaximum");
        if (exclusiveMaximum != null && exclusiveMaximum.isNumber()
                && actual >= exclusiveMaximum.asDouble()) {
            errors.add(pathMessage(path) + " must be < " + formatNumber(exclusiveMaximum));
        }
    }

    private void validateArray(JsonNode schema, List<?> list, String path, List<String> errors) {
        JsonNode minItems = schema.get("minItems");
        if (minItems != null && minItems.isNumber() && list.size() < minItems.asInt()) {
            errors.add(pathMessage(path) + " must contain at least " + minItems.asInt() + " items");
        }
        JsonNode maxItems = schema.get("maxItems");
        if (maxItems != null && maxItems.isNumber() && list.size() > maxItems.asInt()) {
            errors.add(pathMessage(path) + " must contain at most " + maxItems.asInt() + " items");
        }
        JsonNode items = schema.get("items");
        if (items != null && items.isObject()) {
            for (int i = 0; i < list.size(); i++) {
                validateNode(items, list.get(i), path + "[" + i + "]", errors);
            }
        }
    }

    private static boolean matchesType(String type, Object value) {
        return switch (type) {
            case "object" -> value instanceof Map<?, ?>;
            case "array" -> value instanceof List<?> || value instanceof Object[];
            case "string" -> value instanceof CharSequence;
            case "boolean" -> value instanceof Boolean;
            case "integer" -> isIntegral(value);
            case "number" -> value instanceof Number;
            case "null" -> value == null;
            default -> true;
        };
    }

    private static boolean isIntegral(Object value) {
        if (!(value instanceof Number number)) {
            return false;
        }
        if (number instanceof Integer || number instanceof Long || number instanceof Short
                || number instanceof Byte || number instanceof java.math.BigInteger) {
            return true;
        }
        double d = number.doubleValue();
        return !Double.isNaN(d) && !Double.isInfinite(d) && d == Math.rint(d);
    }

    private static boolean enumMatches(JsonNode option, Object value) {
        if (option == null || option.isNull()) {
            return value == null;
        }
        if (value instanceof Number number && option.isNumber()) {
            return Double.compare(number.doubleValue(), option.asDouble()) == 0;
        }
        if (value instanceof Boolean bool && option.isBoolean()) {
            return bool == option.asBoolean();
        }
        if (value == null) {
            return false;
        }
        return option.asText().equals(String.valueOf(value));
    }

    private static String pathMessage(String path) {
        if (path == null || path.isBlank() || "$".equals(path)) {
            return "Arguments";
        }
        if (path.startsWith("$.")) {
            return "Argument '" + path.substring(2) + "'";
        }
        return "Argument '" + path + "'";
    }

    private static String childPath(String parent, String key) {
        if (parent == null || parent.isBlank() || "$".equals(parent)) {
            return key;
        }
        return parent + "." + key;
    }

    private static String formatNumber(JsonNode node) {
        if (node.isIntegralNumber()) {
            return String.valueOf(node.asLong());
        }
        return String.valueOf(node.asDouble());
    }
}
